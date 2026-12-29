package com.example.demo;

import java.lang.management.ManagementFactory;

/** Looks at the JVM from the outside of the library, the way a sceptical reviewer would. */
final class JdkState {

    private JdkState() {
    }

    /** The library's hook class only exists in the bootstrap class loader once the JDK clock has been patched. */
    static boolean clockIsPatched() {
        try {
            Class.forName("io.github.ngquangdat.timetravel.boot.ClockHook", false, null);
            return true;
        } catch (ClassNotFoundException e) {
            return false;
        }
    }

    /** True when the JVM was started with -javaagent:aspectjweaver.jar. */
    static boolean weavingAgentIsAttached() {
        return ManagementFactory.getRuntimeMXBean().getInputArguments().stream()
                .anyMatch(argument -> argument.startsWith("-javaagent:") && argument.contains("aspectjweaver"));
    }
}
