package io.github.ngquangdat.timetravel.jdk;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;

/**
 * Decides, in self-attach mode, whether a call that reached the patched JDK clock should travel in time.
 *
 * <p>The patch sits inside the JDK, so <em>every</em> piece of code in the JVM passes through it: business
 * code, but also TLS certificate checks, loggers, web servers and connection pools. Those must keep the
 * real clock. The decision is taken from the stack of the call:
 * <ol>
 *   <li>the JDK frames between the clock and its caller must not be one of the JDK's own internal uses of
 *       the clock ({@link #JDK_INTERNAL_USES});</li>
 *   <li>the first frame outside the JDK is "the caller". It must match {@code include-packages} when that
 *       list is set; otherwise it must not match {@link #DEFAULT_EXCLUDED_CALLERS};</li>
 *   <li>the caller must not match {@code exclude-packages}.</li>
 * </ol>
 */
public final class CallScope {

    private static final String HOOK_CLASS = "io.github.ngquangdat.timetravel.boot.ClockHook";
    private static final String LIBRARY_PACKAGE = "io.github.ngquangdat.timetravel";

    /** JDK code that reads the clock for its own purposes; a fake time here breaks things or is just noise. */
    static final List<String> JDK_INTERNAL_USES = Collections.unmodifiableList(Arrays.asList(
            // TLS and certificate validity, signatures, Kerberos
            "sun.security", "java.security", "javax.net", "javax.security", "javax.crypto",
            // HTTP clients, cookies, caches
            "java.net", "sun.net", "jdk.internal.net",
            // calendars created internally by formatters, not a question about the current time
            "java.text",
            "java.util.logging", "sun.util.logging",
            "javax.management", "sun.management", "com.sun.jmx", "java.rmi", "sun.rmi",
            "java.util.zip", "java.util.jar", "javax.naming", "com.sun.jndi", "javax.xml", "com.sun.org.apache"));

    /** Infrastructure libraries that talk to the outside world or measure time; they keep the real clock. */
    static final List<String> DEFAULT_EXCLUDED_CALLERS = Collections.unmodifiableList(Arrays.asList(
            // logging: log timestamps stay real so logs can be correlated
            "org.slf4j", "ch.qos.logback", "org.apache.logging", "org.apache.commons.logging", "org.jboss.logging",
            // web servers and network stacks
            "org.apache.catalina", "org.apache.coyote", "org.apache.tomcat", "org.eclipse.jetty", "io.undertow",
            "io.netty", "reactor.netty",
            // connection pools and JDBC drivers
            "com.zaxxer.hikari", "org.postgresql", "oracle", "com.mysql", "org.mariadb", "com.microsoft.sqlserver",
            "org.h2",
            // tokens and sessions issued or checked against the real world
            "org.springframework.security", "com.nimbusds", "io.jsonwebtoken", "com.auth0", "org.keycloak",
            // HTTP clients (cookie and cache expiry) and cloud SDKs (signed request timestamps)
            "org.apache.http", "org.apache.hc", "okhttp3", "software.amazon", "com.amazonaws", "com.google.auth",
            "com.google.api", "com.google.cloud", "com.azure",
            // messaging and caches
            "org.apache.kafka", "io.lettuce", "redis.clients", "com.rabbitmq",
            // framework plumbing, metrics, agents, test frameworks
            "org.springframework.boot", "io.micrometer", "org.aspectj", "net.bytebuddy", "org.junit",
            "org.apache.maven"));

    private final List<String> includePackages;
    private final List<String> excludePackages;

    public CallScope(List<String> includePackages, List<String> excludePackages) {
        this.includePackages = normalize(includePackages);
        this.excludePackages = normalize(excludePackages);
    }

    /** Everything except the built-in exclusions. */
    public static CallScope defaults() {
        return new CallScope(null, null);
    }

    /** What asked for the time and from where; both go into the call trace. */
    public static final class CallSite {

        private final String api;
        private final String caller;

        CallSite(String api, String caller) {
            this.api = api;
            this.caller = caller;
        }

        /** For example {@code LocalDate.now()} or {@code new Date()}. */
        public String api() {
            return api;
        }

        /** For example {@code com.acme.OrderService.close:42}. */
        public String caller() {
            return caller;
        }
    }

    /**
     * @param stack a stack trace taken below {@code ClockHook}, innermost frame first
     * @return the call site when the call should get the fake time, {@code null} to keep the real time
     */
    public CallSite resolve(StackTraceElement[] stack) {
        int i = 0;
        while (i < stack.length && !HOOK_CLASS.equals(stack[i].getClassName())) {
            i++;
        }
        while (i < stack.length && HOOK_CLASS.equals(stack[i].getClassName())) {
            i++;
        }
        String api = null;
        for (; i < stack.length; i++) {
            String type = stack[i].getClassName();
            if (!isJdk(type)) {
                break;
            }
            if (matchesAny(type, JDK_INTERNAL_USES)) {
                return null;
            }
            if (isTimeApi(type)) {
                api = describe(stack[i]); // the outermost one wins: what the caller actually wrote
            }
        }
        if (i == stack.length) {
            return null; // a thread running JDK code only
        }
        StackTraceElement caller = stack[i];
        String type = caller.getClassName();
        if (matches(type, LIBRARY_PACKAGE)) {
            return null; // the library reading the real clock
        }
        if (includePackages.isEmpty() ? matchesAny(type, DEFAULT_EXCLUDED_CALLERS)
                : !matchesAny(type, includePackages)) {
            return null;
        }
        if (matchesAny(type, excludePackages)) {
            return null;
        }
        return new CallSite(api != null ? api : "java.time", describeCaller(stack, i));
    }

    /**
     * For a rewritten {@code System.currentTimeMillis()} call site, which was already chosen by package when
     * its class was loaded: the method containing the call, as {@code Class.method:line}.
     *
     * @return {@code null} when the call belongs to AspectJ, which answers woven call sites itself
     */
    public static String currentTimeMillisCaller(StackTraceElement[] stack) {
        int i = 0;
        while (i < stack.length && !HOOK_CLASS.equals(stack[i].getClassName())) {
            i++;
        }
        while (i < stack.length && HOOK_CLASS.equals(stack[i].getClassName())) {
            i++;
        }
        if (i == stack.length || isWeavingPlumbing(stack[i])) {
            return null;
        }
        return describeCaller(stack, i);
    }

    /** Whether a class (dotted name) is in one of the packages; entries are normalised like the scope lists. */
    static boolean inPackages(String type, List<String> normalizedPackages) {
        return matchesAny(type, normalizedPackages);
    }

    private static boolean isJdk(String type) {
        return type.startsWith("java.") || type.startsWith("jdk.") || type.startsWith("sun.")
                || type.startsWith("com.sun.") || type.startsWith("javax.net.") || type.startsWith("javax.security.")
                || type.startsWith("javax.crypto.") || type.startsWith("javax.management.")
                || type.startsWith("javax.naming.") || type.startsWith("javax.xml.");
    }

    private static boolean isTimeApi(String type) {
        return type.startsWith("java.time.") || type.equals("java.util.Date") || type.equals("java.util.Calendar")
                || type.equals("java.util.GregorianCalendar");
    }

    /** {@code java.time.Clock$SystemClock.instant} becomes {@code Clock.instant()}. */
    private static String describe(StackTraceElement frame) {
        String type = frame.getClassName();
        String simpleName = type.substring(type.lastIndexOf('.') + 1);
        int nested = simpleName.indexOf('$');
        if (nested > 0) {
            simpleName = simpleName.substring(0, nested);
        }
        return "<init>".equals(frame.getMethodName())
                ? "new " + simpleName + "()"
                : simpleName + "." + frame.getMethodName() + "()";
    }

    private static String describeCaller(StackTraceElement[] stack, int index) {
        StackTraceElement frame = stack[index];
        // A call site woven by AspectJ runs inside generated helpers (now_aroundBody0, Foo$AjcClosure1) and
        // through the aspect. Report the method the developer wrote; the helper knows the line of the call.
        int line = frame.getLineNumber();
        while (index < stack.length && isWeavingPlumbing(stack[index])) {
            index++;
        }
        if (index < stack.length) {
            frame = stack[index];
        }
        if (line <= 0) {
            line = frame.getLineNumber();
        }
        return frame.getClassName() + "." + frame.getMethodName() + (line > 0 ? ":" + line : "");
    }

    private static boolean isWeavingPlumbing(StackTraceElement frame) {
        String type = frame.getClassName();
        return frame.getMethodName().contains("_aroundBody") || type.contains("$AjcClosure")
                || type.startsWith("org.aspectj.") || matches(type, LIBRARY_PACKAGE);
    }

    private static boolean matchesAny(String type, List<String> packages) {
        for (String candidate : packages) {
            if (matches(type, candidate)) {
                return true;
            }
        }
        return false;
    }

    /** {@code name} is a package or a class: it matches itself, its sub-packages and its nested classes. */
    private static boolean matches(String type, String name) {
        if (!type.startsWith(name)) {
            return false;
        }
        if (type.length() == name.length()) {
            return true;
        }
        char next = type.charAt(name.length());
        return next == '.' || next == '$';
    }

    /** Accepts {@code com.acme}, {@code com.acme.}, {@code com.acme.*} and the AspectJ style {@code com.acme..*}. */
    static List<String> normalize(List<String> packages) {
        List<String> normalized = new ArrayList<>();
        if (packages != null) {
            for (String entry : packages) {
                String name = entry == null ? "" : entry.trim();
                while (name.endsWith("*") || name.endsWith(".")) {
                    name = name.substring(0, name.length() - 1);
                }
                if (!name.isEmpty()) {
                    normalized.add(name);
                }
            }
        }
        return normalized;
    }
}
