package com.headout.ghostrun.agent.cfg

import org.objectweb.asm.Opcodes
import org.objectweb.asm.tree.AbstractInsnNode
import org.objectweb.asm.tree.ClassNode
import org.objectweb.asm.tree.MethodInsnNode
import org.objectweb.asm.tree.MethodNode

/**
 * Suppresses bytecode artifacts that do not represent developer-authored control flow.
 *
 * This deliberately works at method granularity: a data/model class can still have real methods, and
 * those methods are captured. Only generated value access/copy/enum infrastructure is filtered out.
 */
object MethodCaptureFilter {

    fun shouldSuppress(classNode: ClassNode, method: MethodNode): Boolean {
        if (method.name == "<init>" || method.name == "<clinit>") return true
        if (isEnumInfrastructure(classNode, method)) return true

        val dataClassLike = isKotlinDataClassLike(classNode)
        if (dataClassLike && isKotlinDataClassGeneratedMethod(method)) return true

        return isPlainFieldAccessor(method)
    }

    private fun isEnumInfrastructure(classNode: ClassNode, method: MethodNode): Boolean {
        if (classNode.access and Opcodes.ACC_ENUM == 0) return false
        return method.name == "values" ||
            method.name == "valueOf" ||
            method.name == "getEntries" ||
            method.name == "\$values"
    }

    private fun isKotlinDataClassLike(classNode: ClassNode): Boolean {
        val methods = classNode.methods.map { it.name }.toSet()
        return "copy" in methods && methods.any { it.matches(Regex("component\\d+")) }
    }

    private fun isKotlinDataClassGeneratedMethod(method: MethodNode): Boolean =
        method.name == "copy" ||
            method.name == "toString" ||
            method.name == "hashCode" ||
            method.name == "equals" ||
            method.name.matches(Regex("component\\d+"))

    private fun isPlainFieldAccessor(method: MethodNode): Boolean {
        if (!looksLikeAccessorName(method.name)) return false
        val real = realInstructions(method)
        return isPlainGetter(real) || isPlainSetter(real) || isKotlinNullCheckedPlainSetter(real)
    }

    private fun looksLikeAccessorName(name: String): Boolean =
        (name.startsWith("get") && name.length > 3) ||
            (name.startsWith("is") && name.length > 2) ||
            (name.startsWith("set") && name.length > 3)

    private fun isPlainGetter(real: List<AbstractInsnNode>): Boolean =
        real.size == 3 &&
            real[0].opcode == Opcodes.ALOAD &&
            real[1].opcode == Opcodes.GETFIELD &&
            isReturn(real[2].opcode)

    private fun isPlainSetter(real: List<AbstractInsnNode>): Boolean =
        real.size == 4 &&
            real[0].opcode == Opcodes.ALOAD &&
            isLoad(real[1].opcode) &&
            real[2].opcode == Opcodes.PUTFIELD &&
            real[3].opcode == Opcodes.RETURN

    private fun isKotlinNullCheckedPlainSetter(real: List<AbstractInsnNode>): Boolean {
        if (real.size != 7) return false
        val nullCheck = real[2] as? MethodInsnNode ?: return false
        return real[0].opcode == Opcodes.ALOAD &&
            real[1].opcode == Opcodes.LDC &&
            nullCheck.opcode == Opcodes.INVOKESTATIC &&
            nullCheck.owner == "kotlin/jvm/internal/Intrinsics" &&
            nullCheck.name == "checkNotNullParameter" &&
            real[3].opcode == Opcodes.ALOAD &&
            isLoad(real[4].opcode) &&
            real[5].opcode == Opcodes.PUTFIELD &&
            real[6].opcode == Opcodes.RETURN
    }

    private fun realInstructions(method: MethodNode): List<AbstractInsnNode> =
        method.instructions.toArray().filter { it.opcode >= 0 && !isNoopCast(it) }

    private fun isNoopCast(insn: AbstractInsnNode): Boolean =
        insn.opcode == Opcodes.CHECKCAST

    private fun isReturn(opcode: Int): Boolean =
        opcode in setOf(Opcodes.IRETURN, Opcodes.LRETURN, Opcodes.FRETURN, Opcodes.DRETURN, Opcodes.ARETURN, Opcodes.RETURN)

    private fun isLoad(opcode: Int): Boolean =
        opcode in setOf(Opcodes.ILOAD, Opcodes.LLOAD, Opcodes.FLOAD, Opcodes.DLOAD, Opcodes.ALOAD)
}
