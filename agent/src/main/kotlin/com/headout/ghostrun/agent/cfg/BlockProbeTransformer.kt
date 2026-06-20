package com.headout.ghostrun.agent.cfg

import org.objectweb.asm.ClassReader
import org.objectweb.asm.ClassWriter
import org.objectweb.asm.Opcodes
import org.objectweb.asm.tree.AbstractInsnNode
import org.objectweb.asm.tree.ClassNode
import org.objectweb.asm.tree.InsnList
import org.objectweb.asm.tree.InsnNode
import org.objectweb.asm.tree.IntInsnNode
import org.objectweb.asm.tree.LdcInsnNode
import org.objectweb.asm.tree.MethodInsnNode
import org.objectweb.asm.tree.MethodNode
import java.lang.instrument.ClassFileTransformer
import java.security.ProtectionDomain

/**
 * Standalone-ASM [ClassFileTransformer] that runs OUR [MethodAnalyzer] over every method of an
 * allowlisted class and, for each analyzable method, inserts a SAFE block-entry probe:
 *
 * ```
 * INVOKESTATIC com/headout/ghostrun/agent/Recorder.block(Ljava/lang/String;I)V   // (methodKey, blockIndex)
 * ```
 *
 * at each basic-block leader. The constant `methodKey` (LDC) and constant `blockIndex` are pushed and
 * immediately consumed by the call, so the probe is a *net-zero operand-stack* insertion — verify-safe
 * even at a block leader, and frames are recomputed below.
 *
 * We use the **standalone** ASM (`org.objectweb.asm`, not ByteBuddy's shaded copy) deliberately: this is
 * our own analysis contract, and it is registered as a plain `ClassFileTransformer` alongside (not inside)
 * the ByteBuddy method-advice transform. Both passes add net-zero-stack instrumentation so they compose.
 *
 * ## Frame recomputation
 * Re-emit through a [ClassWriter] with [ClassWriter.COMPUTE_FRAMES] so stack-map frames are recomputed.
 * COMPUTE_FRAMES may need to resolve common super types; [FrameClassWriter] does that against the target's
 * own classloader and falls back to `java/lang/Object` rather than ever throwing.
 *
 * ## Safety
 * EVERY step is guarded: a method that fails analysis or probe insertion is left unmodified; a class that
 * fails wholesale returns null (the JVM then keeps the original bytes). The agent must NEVER cause a
 * `VerifyError`. The SAME [MethodAnalyzer.MethodAnalysis] is registered in [AnalysisRegistry], so runtime
 * block indices line up 1:1 with the persisted CFG.
 */
class BlockProbeTransformer(
    private val matches: (String) -> Boolean,
) : ClassFileTransformer {

    override fun transform(
        loader: ClassLoader?,
        className: String?,
        classBeingRedefined: Class<*>?,
        protectionDomain: ProtectionDomain?,
        classfileBuffer: ByteArray?,
    ): ByteArray? {
        if (className == null || classfileBuffer == null) return null
        val binaryName = className.replace('/', '.')
        if (!matches(binaryName)) return null
        if (System.getProperty("ghostrun.debug") == "true") {
            System.err.println("[ghostrun] block-probe transform ENTER $binaryName")
        }
        return try {
            instrument(classfileBuffer, loader)
        } catch (t: Throwable) {
            if (System.getProperty("ghostrun.debug") == "true") {
                System.err.println("[ghostrun] block-probe failed for $binaryName: $t")
                t.printStackTrace()
            }
            // any failure -> keep original bytes
            null
        }
    }

    private fun instrument(bytes: ByteArray, loader: ClassLoader?): ByteArray? {
        val reader = ClassReader(bytes)
        val node = ClassNode(Opcodes.ASM9)
        reader.accept(node, ClassReader.EXPAND_FRAMES)

        var anyProbed = false
        for (method in node.methods) {
            val probed = probeMethodSafely(node, method)
            if (System.getProperty("ghostrun.debug") == "true") {
                System.err.println("[ghostrun]   method ${node.name}.${method.name}${method.desc} probed=$probed")
            }
            if (probed) anyProbed = true
        }
        if (!anyProbed) return null // nothing changed -> avoid a needless rewrite

        val writer = FrameClassWriter(loader, ClassWriter.COMPUTE_FRAMES)
        node.accept(writer)
        return writer.toByteArray()
    }

    private fun probeMethodSafely(classNode: ClassNode, method: MethodNode): Boolean {
        if (method.instructions.size() == 0) return false
        if (method.access and (Opcodes.ACC_ABSTRACT or Opcodes.ACC_NATIVE) != 0) return false
        if (isCoroutineStateMachineMethod(method)) return false
        if (MethodCaptureFilter.shouldSuppress(classNode, method)) {
            AnalysisRegistry.suppress(MethodAnalyzer.methodKey(classNode.name, method.name, method.desc))
            return false
        }
        // Idempotency: if this method already carries our probe (e.g. a second install stacked another
        // transformer, or another agent pass ran), DO NOT re-analyze or re-probe. Re-analyzing the
        // already-instrumented bytecode would register a bogus block structure that no longer matches
        // the original CFG, and re-probing would double-count coverage. Skip-and-keep.
        if (alreadyProbed(method)) return false
        return try {
            val analysis = MethodAnalyzer.analyze(classNode, method) ?: return false
            AnalysisRegistry.register(analysis)
            insertProbes(method, analysis)
        } catch (t: Throwable) {
            false // leave this single method unprobed; never break it
        }
    }

    private fun isCoroutineStateMachineMethod(method: MethodNode): Boolean =
        method.name == "invokeSuspend" || method.name == "create" || method.name.contains("\$lambda\$")

    private fun alreadyProbed(method: MethodNode): Boolean {
        var insn = method.instructions.first
        while (insn != null) {
            if (insn is MethodInsnNode &&
                insn.opcode == Opcodes.INVOKESTATIC &&
                insn.owner == "com/headout/ghostrun/agent/Recorder" &&
                insn.name == "block"
            ) {
                return true
            }
            insn = insn.next
        }
        return false
    }

    private fun insertProbes(method: MethodNode, analysis: MethodAnalyzer.MethodAnalysis): Boolean {
        val leaders = MethodAnalyzer.leaderInstructions(method) ?: return false
        if (leaders.isEmpty()) return false
        val insns = method.instructions
        for ((blockIndex, leader) in leaders) {
            val probe = InsnList()
            probe.add(LdcInsnNode(analysis.methodKey))
            probe.add(intConst(blockIndex))
            probe.add(
                MethodInsnNode(
                    Opcodes.INVOKESTATIC,
                    "com/headout/ghostrun/agent/Recorder",
                    "block",
                    "(Ljava/lang/String;I)V",
                    false,
                ),
            )
            // CRITICAL: a block leader is typically a LabelNode that is also a JUMP TARGET. We must insert
            // the probe so it sits AT the jump target — i.e. AFTER any leading label/line/frame pseudo-nodes
            // but BEFORE the first real opcode of the block. Inserting BEFORE the label would let jumps INTO
            // the block bypass the probe (control lands on the label, after our code). We therefore advance
            // past pseudo-nodes (labels/line numbers/frames have opcode == -1) and insert before the first
            // real instruction. A FrameNode must stay first after its label, so we also skip it.
            var anchor: AbstractInsnNode = leader
            while (anchor.opcode < 0 && anchor.next != null) {
                anchor = anchor.next
            }
            insns.insertBefore(anchor, probe)
        }
        return true
    }

    private fun intConst(value: Int): AbstractInsnNode = when {
        value in -1..5 -> InsnNode(Opcodes.ICONST_0 + value)
        value in Byte.MIN_VALUE..Byte.MAX_VALUE -> IntInsnNode(Opcodes.BIPUSH, value)
        value in Short.MIN_VALUE..Short.MAX_VALUE -> IntInsnNode(Opcodes.SIPUSH, value)
        else -> LdcInsnNode(value)
    }

    /**
     * [ClassWriter] whose [getCommonSuperClass] resolves types via the target class's loader (so
     * COMPUTE_FRAMES works for app types) and degrades to `java/lang/Object` instead of throwing —
     * a thrown ClassNotFound here would abort the transform and could break the target.
     */
    private class FrameClassWriter(
        private val loader: ClassLoader?,
        flags: Int,
    ) : ClassWriter(flags) {
        override fun getClassLoader(): ClassLoader? = loader ?: ClassLoader.getSystemClassLoader()

        override fun getCommonSuperClass(type1: String, type2: String): String {
            return try {
                val cl = getClassLoader()
                val c1 = Class.forName(type1.replace('/', '.'), false, cl)
                val c2 = Class.forName(type2.replace('/', '.'), false, cl)
                when {
                    c1.isAssignableFrom(c2) -> type1
                    c2.isAssignableFrom(c1) -> type2
                    c1.isInterface || c2.isInterface -> "java/lang/Object"
                    else -> {
                        var c = c1
                        do {
                            c = c.superclass ?: return "java/lang/Object"
                        } while (!c.isAssignableFrom(c2))
                        c.name.replace('.', '/')
                    }
                }
            } catch (t: Throwable) {
                "java/lang/Object"
            }
        }
    }
}
