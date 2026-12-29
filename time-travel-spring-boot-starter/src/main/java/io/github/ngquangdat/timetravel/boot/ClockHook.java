package io.github.ngquangdat.timetravel.boot;

import java.time.Instant;
import java.util.function.IntFunction;

/**
 * The bridge between patched JDK classes and this library.
 *
 * <p>In self-attach mode a few JDK methods ({@code java.time.Clock}, {@code java.util.Date}, ...) and the
 * application's own calls to {@code System.currentTimeMillis()} get one extra instruction that passes the
 * real time through one of the {@code adjust} methods below. JDK classes
 * are loaded by the bootstrap class loader and cannot see application classes, so a copy of this class is
 * put on the bootstrap class path at runtime, and the library plugs itself in through {@link #supplier}.
 *
 * <p>Rules for this class: it may only use types from {@code java.base}, it must never throw, and library
 * code must only ever touch the bootstrap copy (through reflection with a {@code null} class loader).
 */
public final class ClockHook {

    /** The time was asked through {@code java.time}. */
    public static final int JAVA_TIME = 0;
    /** The time was asked through {@code new Date()} or a {@code Calendar}. */
    public static final int LEGACY = 1;
    /** The time was asked through {@code System.currentTimeMillis()} at a rewritten call site. */
    public static final int CURRENT_TIME_MILLIS = 2;

    /**
     * Given one of the constants above, returns the fake instant for the current call, or {@code null} to
     * keep the real time.
     */
    public static volatile IntFunction<Instant> supplier;

    /** Set once the JDK classes of this JVM have been patched, whichever class loader did it. */
    public static volatile boolean patched;

    private ClockHook() {
    }

    public static Instant adjustInstant(Instant real) {
        Instant fake = ask(JAVA_TIME);
        return fake != null ? fake : real;
    }

    public static long adjustMillis(long real) {
        Instant fake = ask(JAVA_TIME);
        return fake != null ? fake.toEpochMilli() : real;
    }

    public static long adjustLegacyMillis(long real) {
        Instant fake = ask(LEGACY);
        return fake != null ? fake.toEpochMilli() : real;
    }

    /** Inserted right after {@code System.currentTimeMillis()} in application classes. */
    public static long adjustCurrentTimeMillis(long real) {
        Instant fake = ask(CURRENT_TIME_MILLIS);
        return fake != null ? fake.toEpochMilli() : real;
    }

    private static Instant ask(int kind) {
        IntFunction<Instant> current = supplier;
        if (current == null) {
            return null;
        }
        try {
            return current.apply(kind);
        } catch (Throwable e) {
            return null;
        }
    }
}
