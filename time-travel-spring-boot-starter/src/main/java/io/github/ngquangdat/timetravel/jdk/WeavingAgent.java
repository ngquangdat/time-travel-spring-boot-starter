package io.github.ngquangdat.timetravel.jdk;

import java.lang.instrument.Instrumentation;
import java.lang.management.ManagementFactory;

/** Detects whether the JVM was started with {@code -javaagent:aspectjweaver.jar}. */
public final class WeavingAgent {

    private WeavingAgent() {
    }

    public static boolean isAttached() {
        return instrumentationOrNull() != null;
    }

    /** The agent's {@link Instrumentation}, or {@code null} when the JVM runs without the AspectJ agent. */
    public static Instrumentation instrumentationOrNull() {
        // Asking the agent class initialises the whole weaver, which is slow and, on a JDK newer than the
        // AspectJ version knows, prints a stack trace. So only ask when the JVM has an agent at all.
        if (!startedWithAnAgent()) {
            return null;
        }
        try {
            return (Instrumentation) Class.forName("org.aspectj.weaver.loadtime.Agent")
                    .getMethod("getInstrumentation").invoke(null);
        } catch (Throwable e) {
            return null; // AspectJ throws when its agent was not the one that was started
        }
    }

    private static boolean startedWithAnAgent() {
        try {
            for (String argument : ManagementFactory.getRuntimeMXBean().getInputArguments()) {
                if (argument.startsWith("-javaagent:")) {
                    return true;
                }
            }
            return false;
        } catch (Throwable e) {
            return true; // no java.management module: cannot tell, so ask the agent class
        }
    }
}
