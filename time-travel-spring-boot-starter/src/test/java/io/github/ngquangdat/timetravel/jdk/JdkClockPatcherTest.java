package io.github.ngquangdat.timetravel.jdk;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import com.example.legacy.LegacyCode;

import io.github.ngquangdat.timetravel.OverrideSource;
import io.github.ngquangdat.timetravel.TimeTravel;

/**
 * Self-attach mode end to end, without Spring and without a database: this JVM was started without any
 * -javaagent option, and {@link LegacyCode} is ordinary, unwoven code.
 */
class JdkClockPatcherTest {

    private static final Instant FAKE = Instant.parse("2099-02-01T00:00:00Z");
    private static final Instant REAL_LIMIT = Instant.parse("2090-01-01T00:00:00Z");

    /** Answers every call with {@link #FAKE} and remembers who asked. */
    private static final class RecordingSource implements OverrideSource {

        private final List<String> calls = Collections.synchronizedList(new ArrayList<String>());

        @Override
        public Instant currentFakeInstant(String api, String caller) {
            calls.add(api + " <- " + caller);
            return FAKE;
        }
    }

    private final RecordingSource source = new RecordingSource();

    private void start(boolean interceptLegacyApi, CallScope scope) {
        TimeTravel.install(source, interceptLegacyApi);
        assertThat(JdkClockPatcher.install(TimeTravel.JDK_CLOCK_SUPPLIER))
                .as("APIs the patch does not reach on Java " + System.getProperty("java.version")).isEmpty();
        TimeTravel.useJdkClock(scope);
    }

    @AfterEach
    void stop() {
        TimeTravel.uninstall();
        JdkClockPatcher.uninstall();
        JdkClockPatcher.rewriteCurrentTimeMillisCalls(null, null);
    }

    @Test
    void unwovenCodeGetsTheFakeTimeFromEveryPatchedApi() {
        start(true, CallScope.defaults());

        assertThat(LegacyCode.today()).isEqualTo(LocalDate.of(2099, 2, 1));
        assertThat(LegacyCode.instant()).isEqualTo(FAKE);
        assertThat(LegacyCode.fromInjectedClock()).isEqualTo(LocalDateTime.ofInstant(FAKE, ZoneOffset.UTC));
        assertThat(LegacyCode.clockMillis()).isEqualTo(FAKE.toEpochMilli());
        assertThat(LegacyCode.date().toInstant()).isEqualTo(FAKE);
        assertThat(LegacyCode.calendar().getTimeInMillis()).isEqualTo(FAKE.toEpochMilli());
        assertThat(LegacyCode.gregorianCalendar().getTimeInMillis()).isEqualTo(FAKE.toEpochMilli());

        assertThat(source.calls).hasSize(7);
        assertThat(source.calls.get(0)).startsWith("LocalDate.now() <- com.example.legacy.LegacyCode.today:");
        assertThat(source.calls.get(1)).startsWith("Instant.now() <- com.example.legacy.LegacyCode.instant:");
        assertThat(source.calls.get(2)).startsWith("LocalDateTime.now() <- com.example.legacy.LegacyCode.fromInjectedClock:");
        assertThat(source.calls.get(3)).startsWith("Clock.millis() <- com.example.legacy.LegacyCode.clockMillis:");
        assertThat(source.calls.get(4)).startsWith("new Date() <- com.example.legacy.LegacyCode.date:");
        assertThat(source.calls.get(5)).startsWith("Calendar.getInstance() <- com.example.legacy.LegacyCode.calendar:");
        assertThat(source.calls.get(6)).startsWith("new GregorianCalendar() <- ");
    }

    @Test
    void systemCurrentTimeMillisKeepsTheRealTimeUnlessTheClassIsSelected() {
        start(true, CallScope.defaults());

        assertThat(LegacyCode.currentTimeMillis()).isLessThan(REAL_LIMIT.toEpochMilli());
        assertThat(source.calls).isEmpty();
    }

    @Test
    void systemCurrentTimeMillisTravelsInTheSelectedPackages() {
        start(true, CallScope.defaults());
        LegacyCode.currentTimeMillis(); // already loaded and used: must be rewritten in place

        assertThat(JdkClockPatcher.rewriteCurrentTimeMillisCalls(Arrays.asList("com.example.legacy"), null))
                .as("classes that could not be rewritten").isEmpty();

        assertThat(LegacyCode.currentTimeMillis()).isEqualTo(FAKE.toEpochMilli());
        assertThat(LegacyCode.Nested.currentTimeMillis()).as("a class loaded afterwards")
                .isEqualTo(FAKE.toEpochMilli());
        assertThat(LegacyCode.elapsedMillis()).as("frozen: no time passes").isZero();
        assertThat(source.calls.get(0))
                .startsWith("System.currentTimeMillis() <- com.example.legacy.LegacyCode.currentTimeMillis:");
        assertThat(System.currentTimeMillis()).as("this test is not in a selected package")
                .isLessThan(REAL_LIMIT.toEpochMilli());

        // Switching the selection off restores the original classes.
        JdkClockPatcher.rewriteCurrentTimeMillisCalls(null, null);
        assertThat(LegacyCode.currentTimeMillis()).isLessThan(REAL_LIMIT.toEpochMilli());
    }

    @Test
    void excludedPackagesAndTheLegacySwitchKeepTheRealCurrentTimeMillis() {
        start(true, CallScope.defaults());
        JdkClockPatcher.rewriteCurrentTimeMillisCalls(Arrays.asList("com.example"),
                Arrays.asList("com.example.legacy.LegacyCode$Nested"));
        assertThat(LegacyCode.currentTimeMillis()).isEqualTo(FAKE.toEpochMilli());
        assertThat(LegacyCode.Nested.currentTimeMillis()).isLessThan(REAL_LIMIT.toEpochMilli());

        TimeTravel.install(source, false);
        assertThat(LegacyCode.currentTimeMillis()).isLessThan(REAL_LIMIT.toEpochMilli());
    }

    @Test
    void realTimeComesBackWhenTheLibraryIsUnplugged() {
        start(true, CallScope.defaults());
        assertThat(LegacyCode.instant()).isEqualTo(FAKE);

        stop();

        assertThat(LegacyCode.instant()).isBefore(REAL_LIMIT);
        assertThat(LegacyCode.date().toInstant()).isBefore(REAL_LIMIT);
        assertThat(LegacyCode.calendar().toInstant()).isBefore(REAL_LIMIT);
    }

    @Test
    void theLegacyApiSwitchLeavesDateAndCalendarAlone() {
        start(false, CallScope.defaults());

        assertThat(LegacyCode.instant()).isEqualTo(FAKE);
        assertThat(LegacyCode.date().toInstant()).isBefore(REAL_LIMIT);
        assertThat(LegacyCode.calendar().toInstant()).isBefore(REAL_LIMIT);
    }

    @Test
    void excludedPackagesKeepTheRealTime() {
        start(true, new CallScope(null, Arrays.asList("com.example.legacy")));

        assertThat(LegacyCode.instant()).isBefore(REAL_LIMIT);
        assertThat(LegacyCode.date().toInstant()).isBefore(REAL_LIMIT);
        assertThat(source.calls).isEmpty();
    }

    @Test
    void includedPackagesAreTheOnlyOnesThatTravel() {
        start(true, new CallScope(Arrays.asList("org.somewhere.else"), null));
        assertThat(LegacyCode.instant()).isBefore(REAL_LIMIT);

        TimeTravel.useJdkClock(new CallScope(Arrays.asList("com.example..*"), null));
        assertThat(LegacyCode.instant()).isEqualTo(FAKE);
        assertThat(LegacyCode.Nested.instant()).isEqualTo(FAKE);
    }

    @Test
    void theLibraryAndJdkInternalsKeepTheRealClock() {
        start(true, CallScope.defaults());

        assertThat(Instant.now()).as("read from the library's own package").isBefore(REAL_LIMIT);
        assertThat(LegacyCode.formatEpoch()).as("SimpleDateFormat creates a calendar internally").isEqualTo("1970");
        assertThat(source.calls).isEmpty();
    }
}
