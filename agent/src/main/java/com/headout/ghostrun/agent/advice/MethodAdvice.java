package com.headout.ghostrun.agent.advice;

import com.headout.ghostrun.agent.Recorder;
import net.bytebuddy.asm.Advice;
import net.bytebuddy.implementation.bytecode.assign.Assigner;

/**
 * ByteBuddy advice inlined into every instrumented method.
 *
 * <p>IMPORTANT: the bodies of {@link #onEnter}/{@link #onExit} are copied into the target method's
 * bytecode, so they may only touch types visible to the target. We immediately delegate to
 * {@link Recorder} (a normal class on the agent/system classloader) and keep everything inside try/catch
 * so a capture failure can never corrupt the host method.
 *
 * <p>Written in Java (not Kotlin) because ByteBuddy must read AND write the {@code @Advice.Local}
 * parameter — Kotlin compiles method parameters as {@code final}, which blocks the reassignment.
 *
 * <p>Source file / line are an MVP limitation: ByteBuddy origin gives us the signature but not a reliable
 * line, so we derive a {@code <simpleName>.kt} source-file name and emit line 0. Real line/branch info
 * arrives with the CFG-capture round.
 */
public final class MethodAdvice {

    private MethodAdvice() {}

    @Advice.OnMethodEnter(suppress = Throwable.class)
    public static void onEnter(
            @Advice.Origin("#t") String declaringType,
            @Advice.Origin("#t.#m#s") String signature,
            @Advice.Origin("#m") String methodName,
            @Advice.Origin("#d") String descriptor,
            @Advice.AllArguments(typing = Assigner.Typing.DYNAMIC) Object[] args,
            @Advice.Local("ghostrunToken") Object token) {
        try {
            String sourceFile = simpleSourceFile(declaringType);
            // methodKey MUST match MethodAnalyzer.methodKey(classNode.name, name, desc): internal (slashed)
            // class name + '#' + method name + JVM descriptor, so the cached analysis is found at flush.
            String methodKey = declaringType.replace('.', '/') + "#" + methodName + descriptor;
            token = Recorder.INSTANCE.onEnter(signature, sourceFile, 0, args, null, methodKey);
        } catch (Throwable t) {
            logAdviceFailure("enter", signature, t);
            // swallow — never break the target method
        }
    }

    @Advice.OnMethodExit(onThrowable = Throwable.class, suppress = Throwable.class)
    public static void onExit(
            @Advice.Return(readOnly = true, typing = Assigner.Typing.DYNAMIC) Object returnValue,
            @Advice.Thrown Throwable thrown,
            @Advice.Local("ghostrunToken") Object token) {
        try {
            Recorder.Token t = token instanceof Recorder.Token ? (Recorder.Token) token : null;
            Recorder.INSTANCE.onExit(t, returnValue, thrown);
        } catch (Throwable t) {
            logAdviceFailure("exit", null, t);
            // swallow
        }
    }

    /** Derive "Foo.kt" from a binary type name "com.x.Foo$Bar" — best-effort, MVP. */
    public static String simpleSourceFile(String declaringType) {
        int lastDot = declaringType.lastIndexOf('.');
        String afterDot = lastDot >= 0 ? declaringType.substring(lastDot + 1) : declaringType;
        int dollar = afterDot.indexOf('$');
        String outer = dollar >= 0 ? afterDot.substring(0, dollar) : afterDot;
        return outer.isEmpty() ? "Unknown.kt" : outer + ".kt";
    }

    private static void logAdviceFailure(String stage, String signature, Throwable t) {
        boolean debug = "true".equals(System.getProperty("ghostrun.debug"));
        boolean important = signature != null && signature.contains("PaymentService");
        if (!debug && !important) return;
        System.err.println(
                "[ghostrun] advice " + stage + " failed for " + signature + ": "
                        + t.getClass().getName() + ": " + t.getMessage());
        if (debug) t.printStackTrace();
    }

}
