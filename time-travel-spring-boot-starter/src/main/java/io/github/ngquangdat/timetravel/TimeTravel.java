package io.github.ngquangdat.timetravel;

import java.time.Instant;
import java.util.function.IntFunction;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import io.github.ngquangdat.timetravel.boot.ClockHook;
import io.github.ngquangdat.timetravel.jdk.CallScope;

/**
 * Single static entry point that the patched JDK clock, the aspect and the SQL rewriters use to ask "what
 * time is it?".
 *
 * <p>Until an {@link OverrideSource} is {@link #install installed} (i.e. while
 * {@code time-travel.enabled=false}) every method returns the real time and never touches the database.
 */
public final class TimeTravel {

    private static final Logger log = LoggerFactory.getLogger(TimeTravel.class);
    private static final long WARN_INTERVAL_NANOS = TimeUnit.SECONDS.toNanos(60);
    private static final String LIBRARY_PACKAGE = TimeTravel.class.getPackage().getName() + ".";

    /** Re-entrancy guard: if reading the override table itself asks for the time, answer with the real time. */
    private static final ThreadLocal<Boolean> IN_LOOKUP = new ThreadLocal<>();
    private static final AtomicLong lastWarnNanos = new AtomicLong();

    private static volatile OverrideSource source;
    private static volatile boolean legacyApiIntercepted = true;
    /** Not null while the JDK's own clock is patched (self-attach mode). */
    private static volatile CallScope jdkClockScope;

    /** What the patched JDK clock calls; see {@link #jdkClockInstantOrNull(int)}. */
    public static final IntFunction<Instant> JDK_CLOCK_SUPPLIER = new IntFunction<Instant>() {
        @Override
        public Instant apply(int kind) {
            return jdkClockInstantOrNull(kind);
        }
    };

    private TimeTravel() {
    }

    public static void install(OverrideSource overrideSource, boolean interceptLegacyApi) {
        legacyApiIntercepted = interceptLegacyApi;
        source = overrideSource;
    }

    public static void uninstall() {
        source = null;
        jdkClockScope = null;
    }

    /** Uninstalls only if {@code expected} is still the active source (a newer context may have replaced it). */
    public static void uninstall(OverrideSource expected) {
        if (source == expected) {
            uninstall();
        }
    }

    /**
     * Tells the library that the JDK's own clock is patched: java.time, {@code new Date()} and calendars are
     * then answered through {@link #jdkClockInstantOrNull(int)} and the aspect leaves those calls alone.
     */
    public static void useJdkClock(CallScope scope) {
        jdkClockScope = scope;
    }

    public static boolean isJdkClockPatched() {
        return jdkClockScope != null;
    }

    public static boolean isInstalled() {
        return source != null;
    }

    /** Whether {@code System.currentTimeMillis()}, {@code new Date()} and {@code Calendar} are overridden too. */
    public static boolean isLegacyApiIntercepted() {
        return legacyApiIntercepted;
    }

    /**
     * The current fake instant, read from the database on every call (no caching by design).
     *
     * @param api    what asked for the time, e.g. {@code LocalDate.now()}; recorded in the call trace
     * @param caller where it was asked from; may be {@code null}
     * @return {@code null} when no override is active or the override table cannot be read
     */
    public static Instant fakeInstantOrNull(String api, String caller) {
        OverrideSource current = source;
        if (current == null || IN_LOOKUP.get() != null) {
            return null;
        }
        IN_LOOKUP.set(Boolean.TRUE);
        try {
            return current.currentFakeInstant(api, caller);
        } catch (RuntimeException e) {
            warnRateLimited(e);
            return null;
        } finally {
            IN_LOOKUP.remove();
        }
    }

    /**
     * Called (through {@code ClockHook}) from inside the JDK by every thread that reads a system clock, and
     * from the application's rewritten {@code System.currentTimeMillis()} call sites.
     *
     * @param kind {@link ClockHook#JAVA_TIME}, {@link ClockHook#LEGACY} or {@link ClockHook#CURRENT_TIME_MILLIS}
     * @return {@code null} to keep the real time: no override, a caller outside the configured scope, or a
     *         read made by the library itself
     */
    public static Instant jdkClockInstantOrNull(int kind) {
        OverrideSource current = source;
        CallScope scope = jdkClockScope;
        if (current == null || scope == null || IN_LOOKUP.get() != null) {
            return null;
        }
        if (kind != ClockHook.JAVA_TIME && !legacyApiIntercepted) {
            return null;
        }
        // Set before anything else: whatever runs below (class loading, logging, JDBC) may read the clock.
        IN_LOOKUP.set(Boolean.TRUE);
        try {
            StackTraceElement[] stack = new Throwable().getStackTrace();
            if (kind == ClockHook.CURRENT_TIME_MILLIS) {
                String caller = CallScope.currentTimeMillisCaller(stack);
                return caller == null ? null : current.currentFakeInstant("System.currentTimeMillis()", caller);
            }
            CallScope.CallSite site = scope.resolve(stack);
            return site == null ? null : current.currentFakeInstant(site.api(), site.caller());
        } catch (RuntimeException e) {
            warnRateLimited(e);
            return null;
        } finally {
            IN_LOOKUP.remove();
        }
    }

    /** The fake instant when an override is active, the real instant otherwise. */
    public static Instant now(String api, String caller) {
        Instant fake = fakeInstantOrNull(api, caller);
        return fake != null ? fake : Instant.now();
    }

    /**
     * The first stack frame outside the JDK and this library, as {@code Class.method:line}. Used where the
     * aspect cannot supply the call site, e.g. a {@link TimeTravelClock} read from inside {@code java.time}.
     */
    public static String callerFromStack() {
        for (StackTraceElement frame : new Throwable().getStackTrace()) {
            String type = frame.getClassName();
            // Woven call sites run through AspectJ-generated helpers (now_aroundBody0, Foo$AjcClosure1);
            // skip them to report the method the developer actually wrote.
            boolean generatedByAspectJ = frame.getMethodName().contains("_aroundBody")
                    || type.contains("$AjcClosure") || type.startsWith("org.aspectj.");
            if (!generatedByAspectJ && !type.startsWith(LIBRARY_PACKAGE) && !type.startsWith("java.")
                    && !type.startsWith("jdk.") && !type.startsWith("sun.")) {
                return type + "." + frame.getMethodName()
                        + (frame.getLineNumber() > 0 ? ":" + frame.getLineNumber() : "");
            }
        }
        return null;
    }

    private static void warnRateLimited(RuntimeException e) {
        long now = System.nanoTime();
        long last = lastWarnNanos.get();
        if ((last == 0 || now - last > WARN_INTERVAL_NANOS) && lastWarnNanos.compareAndSet(last, now)) {
            log.warn("[time-travel] Cannot read time_travel_override, falling back to the real time: {}", e.toString());
        }
    }
}
