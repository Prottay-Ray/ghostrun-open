package com.headout.ghostrun.agent

import com.headout.ghostrun.agent.advice.JdbcAdvice
import com.headout.ghostrun.agent.advice.MethodAdvice
import com.headout.ghostrun.agent.cfg.BlockProbeTransformer
import net.bytebuddy.ByteBuddy
import net.bytebuddy.agent.builder.AgentBuilder
import net.bytebuddy.agent.builder.ResettableClassFileTransformer
import net.bytebuddy.description.method.MethodDescription
import net.bytebuddy.description.type.TypeDescription
import net.bytebuddy.dynamic.scaffold.TypeValidation
import net.bytebuddy.matcher.ElementMatchers.hasSuperType
import net.bytebuddy.matcher.ElementMatchers.isAbstract
import net.bytebuddy.matcher.ElementMatchers.isConstructor
import net.bytebuddy.matcher.ElementMatchers.isMethod
import net.bytebuddy.matcher.ElementMatchers.isSynthetic
import net.bytebuddy.matcher.ElementMatchers.nameContains
import net.bytebuddy.matcher.ElementMatchers.nameStartsWith
import net.bytebuddy.matcher.ElementMatchers.named
import net.bytebuddy.matcher.ElementMatchers.not
import net.bytebuddy.matcher.ElementMatchers.none
import java.lang.instrument.Instrumentation

/**
 * GhostRun capture agent entry point.
 *
 * Attaches to any JVM service via `-javaagent:ghostrun-agent.jar=<config>`. Reads an [AgentConfig] from
 * the agent args, wires the [Recorder] to a [MongoSink] (or [NoopSink] when no Mongo URI is configured),
 * then installs two ByteBuddy transformers:
 *  1. method capture on every concrete method of the allowlisted packages,
 *  2. generic JDBC I/O capture on any `java.sql.Statement` implementation.
 *
 * Both `premain` (launch-time attach) and `agentmain` (runtime attach) are supported with retransformation
 * so already-loaded classes are instrumented too.
 */
object GhostRunAgent {

    @JvmStatic
    fun premain(agentArgs: String?, inst: Instrumentation) = install(agentArgs, inst)

    @JvmStatic
    fun agentmain(agentArgs: String?, inst: Instrumentation) = install(agentArgs, inst)

    /**
     * Public so the runtime-attach test can drive the exact same install path with its own
     * [Instrumentation] (from ByteBuddyAgent) and a [CapturingSink] instead of Mongo.
     */
    @JvmStatic
    fun install(config: AgentConfig, sink: TraceSink, inst: Instrumentation): ResettableClassFileTransformer {
        Recorder.configure(config, sink)

        val agentPackages = nameStartsWith<TypeDescription>("com.headout.ghostrun.agent")
        val excluded = config.excludedPrefixes.fold(isSynthetic<TypeDescription>()) { acc, prefix ->
            acc.or(nameStartsWith(prefix))
        }

        // Types in the allowlist (and not excluded / not our own agent) get method-level capture.
        // An empty allowlist matches nothing (safe default).
        val inAllowlist = config.packages
            .map { nameStartsWith<TypeDescription>(it) }
            .fold(none<TypeDescription>()) { acc, m -> acc.or(m) }
        val targetTypes = inAllowlist.and(not(agentPackages)).and(not(excluded))

        // Advice is registered by class NAME via ForAdvice so ByteBuddy loads the inlined-advice bytecode
        // from this agent's classloader (`include`), keeping the target's classloader untouched.
        val agentLoader = GhostRunAgent::class.java.classLoader
        val methodMatcher = isMethod<MethodDescription>()
            .and(not(isAbstract()))
            .and(not(isConstructor()))
            .and(not(isSynthetic()))
            .and(not(named("invokeSuspend")))
            .and(not(named("create")))
            .and(not(nameContains("\$lambda\$")))
        val executeMatcher = isMethod<MethodDescription>().and(nameStartsWith("execute"))

        val methodTransformer = AgentBuilder.Transformer.ForAdvice()
            .include(agentLoader)
            .advice(methodMatcher, MethodAdvice::class.java.name)
        val jdbcTransformer = AgentBuilder.Transformer.ForAdvice()
            .include(agentLoader)
            .advice(executeMatcher, JdbcAdvice::class.java.name)


        var base = AgentBuilder.Default()
            .with(ByteBuddy().with(TypeValidation.DISABLED))
        // Operability: `-Dghostrun.debug=true` logs every transform/ignore/error to stderr.
        if (System.getProperty("ghostrun.debug") == "true") {
            base = base.with(AgentBuilder.Listener.StreamWriting.toSystemError().withTransformationsOnly())
        } else {
            base = base.with(AgentBuilder.Listener.StreamWriting.toSystemError().withErrorsOnly())
        }
        val builder = base
            .with(AgentBuilder.RedefinitionStrategy.RETRANSFORMATION)
            .with(AgentBuilder.InitializationStrategy.NoOp.INSTANCE)
            .with(AgentBuilder.TypeStrategy.Default.REDEFINE)
            .ignore(agentPackages.or(excluded))
            // 1) Generic method capture across the configured packages.
            .type(targetTypes)
            .transform(methodTransformer)
            // 2) Generic JDBC I/O capture on any java.sql.Statement implementation.
            .type(hasSuperType(named<TypeDescription>("java.sql.Statement")))
            .transform(jdbcTransformer)

        // Block-probe + CFG pass: a SEPARATE plain ClassFileTransformer running OUR standalone-ASM
        // MethodAnalyzer (so it never touches ByteBuddy's shaded ASM). It (a) registers each method's
        // MethodAnalysis for the Recorder and (b) inserts verify-safe block-entry probes on the same
        // allowlisted classes. Registered with canRetransform=true so already-loaded targets are covered.
        val blockProbe = BlockProbeTransformer { typeName -> config.matchesPackage(typeName) }
        inst.addTransformer(blockProbe, true)

        val installed = builder.installOn(inst)

        // Retransform any allowlisted classes already loaded so the block probe applies to them too.
        if (inst.isRetransformClassesSupported) {
            try {
                val already = inst.allLoadedClasses
                    .filter { it.name != null && config.matchesPackage(it.name) && inst.isModifiableClass(it) }
                if (already.isNotEmpty()) inst.retransformClasses(*already.toTypedArray())
            } catch (t: Throwable) {
                System.err.println("[ghostrun] block-probe retransform of loaded classes failed: ${t.message}")
            }
        }

        return installed
    }

    private fun install(agentArgs: String?, inst: Instrumentation) {
        val config = AgentConfig.parse(agentArgs)
        val sink: TraceSink = config.mongoUri?.let { MongoSink(it) } ?: NoopSink

        if (config.packages.isEmpty()) {
            System.err.println(
                "[ghostrun] no 'packages' configured — agent attached but instrumenting nothing. " +
                    "Pass e.g. =packages=com.headout;mdcKey=requestId",
            )
        }
        System.err.println(
            "[ghostrun] agent active: packages=${config.packages} mdcKey=${config.mdcKey} " +
                "repo=${config.repo} sink=${if (sink is MongoSink) "mongo" else "noop"}",
        )

        install(config, sink, inst)
    }
}
