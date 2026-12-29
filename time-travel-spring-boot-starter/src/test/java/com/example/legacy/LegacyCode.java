package com.example.legacy;

import java.text.SimpleDateFormat;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.Calendar;
import java.util.Date;
import java.util.GregorianCalendar;

/**
 * Stands for application code: it lives outside the library's package (the library never overrides its own
 * clock reads) and asks for the time the way existing code bases do.
 */
public final class LegacyCode {

    private static final Clock INJECTED = Clock.systemUTC();

    private LegacyCode() {
    }

    public static LocalDate today() {
        return LocalDate.now(ZoneOffset.UTC);
    }

    public static Instant instant() {
        return Instant.now();
    }

    public static LocalDateTime fromInjectedClock() {
        return LocalDateTime.now(INJECTED);
    }

    public static long clockMillis() {
        return INJECTED.millis();
    }

    public static Date date() {
        return new Date();
    }

    public static Calendar calendar() {
        return Calendar.getInstance();
    }

    public static Calendar gregorianCalendar() {
        return new GregorianCalendar();
    }

    public static long currentTimeMillis() {
        return System.currentTimeMillis();
    }

    public static long elapsedMillis() {
        long start = System.currentTimeMillis();
        long sum = 0;
        for (int i = 0; i < 1000; i++) {
            sum += i;
        }
        return System.currentTimeMillis() - start + (sum > 0 ? 0 : 1);
    }

    /** Creates a calendar internally, which is not a question about the current time. */
    public static String formatEpoch() {
        return new SimpleDateFormat("yyyy").format(new Date(0L));
    }

    public static final class Nested {

        private Nested() {
        }

        public static Instant instant() {
            return Instant.now();
        }

        public static long currentTimeMillis() {
            return System.currentTimeMillis();
        }
    }
}
