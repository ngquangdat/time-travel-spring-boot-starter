package com.example.demo;

import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.YearMonth;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.util.Calendar;
import java.util.Date;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

/** Every way of asking for the current time that typically appears in an existing code base. */
@Service
public class TimeService {

    private final Clock clock;
    private final JdbcTemplate jdbcTemplate;

    public TimeService(Clock clock, JdbcTemplate jdbcTemplate) {
        this.clock = clock;
        this.jdbcTemplate = jdbcTemplate;
    }

    public LocalDate today() {
        return LocalDate.now();
    }

    public LocalDateTime localDateTime() {
        return LocalDateTime.now();
    }

    public Instant instant() {
        return Instant.now();
    }

    public ZonedDateTime zonedUtc() {
        return ZonedDateTime.now(ZoneId.of("UTC"));
    }

    public YearMonth yearMonth() {
        return YearMonth.now();
    }

    public LocalDateTime fromInjectedClock() {
        return LocalDateTime.now(clock);
    }

    public Date legacyDate() {
        return new Date();
    }

    public long legacyMillis() {
        return System.currentTimeMillis();
    }

    public Calendar legacyCalendar() {
        return Calendar.getInstance();
    }

    /** JdbcTemplate access. */
    public OffsetDateTime databaseNow() {
        return jdbcTemplate.queryForObject("select now()", OffsetDateTime.class);
    }

    public Long countExpiredJdbc() {
        return jdbcTemplate.queryForObject(
                "select count(*) from contract where expiry_date < current_date and code <> ?", Long.class, "-");
    }

    /** Waits for a deadline the way legacy code does; relies on the clock moving forward. */
    public long loopUntil(LocalDateTime deadline) throws InterruptedException {
        long iterations = 0;
        while (LocalDateTime.now().isBefore(deadline)) {
            iterations++;
            Thread.sleep(100);
        }
        return iterations;
    }
}
