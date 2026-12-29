package io.github.ngquangdat.timetravel;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;

/**
 * Replacement for {@code Clock.systemDefaultZone()} / {@code Clock.systemUTC()}: every reading goes
 * through {@link TimeTravel}, so it follows the override table.
 */
public final class TimeTravelClock extends Clock {

    private final ZoneId zone;

    public TimeTravelClock(ZoneId zone) {
        this.zone = zone;
    }

    @Override
    public ZoneId getZone() {
        return zone;
    }

    @Override
    public Clock withZone(ZoneId newZone) {
        return newZone.equals(zone) ? this : new TimeTravelClock(newZone);
    }

    @Override
    public Instant instant() {
        if (!TimeTravel.isInstalled()) {
            return Instant.now();
        }
        return TimeTravel.now("Clock.instant()", TimeTravel.callerFromStack());
    }

    @Override
    public boolean equals(Object obj) {
        return obj instanceof TimeTravelClock && ((TimeTravelClock) obj).zone.equals(zone);
    }

    @Override
    public int hashCode() {
        return zone.hashCode() + 31;
    }

    @Override
    public String toString() {
        return "TimeTravelClock[" + zone + "]";
    }
}
