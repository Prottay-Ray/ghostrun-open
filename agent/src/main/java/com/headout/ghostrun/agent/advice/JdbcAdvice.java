package com.headout.ghostrun.agent.advice;

import com.headout.ghostrun.agent.Recorder;
import com.headout.ghostrun.trace.IoKind;
import net.bytebuddy.asm.Advice;
import net.bytebuddy.implementation.bytecode.assign.Assigner;

/**
 * Generic JDBC I/O interceptor: inlined into {@code execute*} methods of any {@code java.sql.Statement} /
 * {@code java.sql.PreparedStatement} implementation. Captures a best-effort {@link IoKind#DB} snapshot.
 *
 * <p>Best-effort by design: SQL text isn't reliably reachable from a {@code PreparedStatement} (it's
 * driver-internal), so the label falls back to the JDBC method name when no SQL arg is present. The first
 * String argument (true for {@code Statement.execute(String sql)}) is used as the label when available.
 * Like {@code MethodAdvice}, everything is wrapped so a JDBC driver is never disturbed.
 *
 * <p>Written in Java for the same {@code @Advice.Local} reassignment reason as {@code MethodAdvice}.
 */
public final class JdbcAdvice {

    private JdbcAdvice() {}

    @Advice.OnMethodEnter(suppress = Throwable.class)
    public static void onEnter(
            @Advice.Origin("#m") String methodName,
            @Advice.AllArguments(typing = Assigner.Typing.DYNAMIC) Object[] args,
            @Advice.Local("ghostrunSqlLabel") Object label) {
        String resolved = methodName;
        try {
            if (args != null) {
                for (Object a : args) {
                    if (a instanceof String) {
                        resolved = (String) a;
                        break;
                    }
                }
            }
        } catch (Throwable t) {
            // ignore
        }
        label = resolved;
    }

    @Advice.OnMethodExit(onThrowable = Throwable.class, suppress = Throwable.class)
    public static void onExit(
            @Advice.Origin("#m") String methodName,
            @Advice.Return(readOnly = true, typing = Assigner.Typing.DYNAMIC) Object returnValue,
            @Advice.Thrown Throwable thrown,
            @Advice.Local("ghostrunSqlLabel") Object label) {
        try {
            String text = label instanceof String ? (String) label : methodName;
            Object response = thrown != null
                    ? "error: " + thrown.getClass().getSimpleName()
                    : describeResult(returnValue);
            Recorder.INSTANCE.onIo(IoKind.DB, text, text, response);
        } catch (Throwable t) {
            // swallow
        }
    }

    /** Render a JDBC result without forcing a full ResultSet read (cheap + side-effect free). */
    public static Object describeResult(Object result) {
        if (result == null) {
            return null;
        }
        if (result instanceof Boolean) {
            return "hasResultSet=" + result;
        }
        if (result instanceof Integer) {
            return "updateCount=" + result;
        }
        if (result instanceof int[]) {
            return "batch=" + ((int[]) result).length;
        }
        return result.getClass().getSimpleName();
    }
}
