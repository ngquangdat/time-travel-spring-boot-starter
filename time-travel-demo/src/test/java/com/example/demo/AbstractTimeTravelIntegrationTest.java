package com.example.demo;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.within;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;

import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.YearMonth;
import java.time.ZoneId;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Map;

import javax.sql.DataSource;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;

import io.github.ngquangdat.timetravel.sql.TimeTravelDataSource;

/**
 * End-to-end on a real PostgreSQL: the application code under src/main is unmodified legacy-style code, and
 * the override is driven only by SQL on the table. The subclasses run the same scenarios with each way of
 * intercepting Java code; the abstract methods describe where the ways differ.
 */
abstract class AbstractTimeTravelIntegrationTest extends PostgresTestSupport {

    /** Clock reads made inside libraries (here Hibernate's @CreationTimestamp) only follow a patched JDK clock. */
    abstract boolean thirdPartyLibrariesTravel();

    /** How the call trace names a read through an injected Clock bean. */
    abstract String injectedClockApi();

    /** Far in the future so the assertions hold whatever the real date is. */
    private static final LocalDateTime TARGET = LocalDateTime.of(2099, 2, 1, 0, 0);
    private static final Instant TARGET_INSTANT = TARGET.atZone(ZoneId.systemDefault()).toInstant();
    static final int REAL_YEAR_LIMIT = 2090;

    @Autowired
    TimeService timeService;
    @Autowired
    private ContractRepository repository;
    @Autowired
    private ContractMapper mapper;
    @Autowired
    private JdbcTemplate jdbcTemplate;
    @Autowired
    private DataSource dataSource;

    @BeforeEach
    void resetOverrideAndData() {
        admin("update time_travel_override set enabled = false, travel_mode = 'FROZEN', target_time = null,"
                + " freeze_max_seconds = 300, offset_seconds = 0, note = null");
        repository.deleteAll();
        repository.save(new Contract("A-1", LocalDate.of(2099, 1, 15)));
        repository.save(new Contract("B-1", LocalDate.of(2099, 3, 1)));
        admin("truncate time_travel_history");
    }

    private static void freezeAt(String targetTime, int freezeMaxSeconds) {
        admin("update time_travel_override set enabled = true, travel_mode = 'FROZEN', target_time = '"
                + targetTime + "', freeze_max_seconds = " + freezeMaxSeconds);
    }

    @Test
    void dataSourceIsWrappedWithoutAnyApplicationCode() {
        assertThat(dataSource).isInstanceOf(TimeTravelDataSource.class);
    }

    @Test
    void realTimeWhileTheOverrideRowIsDisabled() {
        assertThat(timeService.today().getYear()).isLessThan(REAL_YEAR_LIMIT);
        assertThat(timeService.databaseNow().getYear()).isLessThan(REAL_YEAR_LIMIT);
        assertThat(repository.countExpiredJpql()).isZero();
        assertThat(mapper.countExpired()).isZero();
        assertThat(timeService.countExpiredJdbc()).isZero();
        assertThat(adminValue("select count(*) from time_travel_history", Long.class)).isZero();
    }

    @Test
    void frozenModeReturnsTheTargetFromEveryJavaApi() throws Exception {
        freezeAt("2099-02-01 00:00:00", 600);

        assertThat(timeService.today()).isEqualTo(LocalDate.of(2099, 2, 1));
        assertThat(timeService.localDateTime()).isEqualTo(TARGET);
        Thread.sleep(300);
        assertThat(timeService.localDateTime()).as("still frozen").isEqualTo(TARGET);

        assertThat(timeService.instant()).isEqualTo(TARGET_INSTANT);
        assertThat(timeService.zonedUtc().toInstant()).isEqualTo(TARGET_INSTANT);
        assertThat(timeService.zonedUtc().getZone()).isEqualTo(ZoneId.of("UTC"));
        assertThat(timeService.yearMonth()).isEqualTo(YearMonth.of(2099, 2));
        assertThat(timeService.fromInjectedClock()).isEqualTo(TARGET);
        assertThat(timeService.legacyDate().toInstant()).isEqualTo(TARGET_INSTANT);
        assertThat(timeService.legacyMillis()).isEqualTo(TARGET_INSTANT.toEpochMilli());
        assertThat(timeService.legacyCalendar().getTimeInMillis()).isEqualTo(TARGET_INSTANT.toEpochMilli());

        Contract contract = new Contract("C-1", LocalDate.of(2099, 1, 20));
        assertThat(contract.getCreatedAt()).isEqualTo(TARGET);
        assertThat(contract.isExpired()).isTrue();
    }

    @Test
    void timestampsGeneratedByHibernateFollowTheWayOfIntercepting() {
        freezeAt("2099-02-01 00:00:00", 600);

        Contract saved = repository.save(new Contract("D-1", LocalDate.of(2099, 5, 1)));

        assertThat(saved.getCreatedAt()).as("set by application code").isEqualTo(TARGET);
        if (thirdPartyLibrariesTravel()) {
            assertThat(saved.getInsertedAt()).as("@CreationTimestamp").isEqualTo(TARGET);
        } else {
            assertThat(saved.getInsertedAt().getYear()).as("@CreationTimestamp").isLessThan(REAL_YEAR_LIMIT);
        }
    }

    @Test
    void frozenModeReachesTheDatabaseThroughJpaMyBatisAndJdbcTemplate() {
        freezeAt("2099-02-01 00:00:00", 600);

        assertThat(repository.countExpiredJpql()).as("JPQL current_date").isEqualTo(1);
        assertThat(repository.countExpiredNative()).as("native now()").isEqualTo(1);
        assertThat(mapper.countExpired()).as("MyBatis current_date").isEqualTo(1);
        assertThat(mapper.countExpiredWithPrefix("A")).as("MyBatis with a bind parameter").isEqualTo(1);
        assertThat(mapper.databaseLocalTimestamp()).isEqualTo(TARGET);
        assertThat(mapper.databaseCurrentDate()).isEqualTo(LocalDate.of(2099, 2, 1));
        assertThat(timeService.databaseNow().toInstant()).isEqualTo(TARGET_INSTANT);
        assertThat(timeService.countExpiredJdbc()).as("JdbcTemplate current_date").isEqualTo(1);
    }

    @Test
    void frozenClockResumesAfterFreezeMaxSecondsSoDeadlineLoopsFinish() {
        freezeAt("2099-02-01 00:00:00", 2);
        assertThat(timeService.localDateTime()).isEqualTo(TARGET);

        // Would spin forever with a clock that never moves.
        long iterations = assertTimeoutPreemptively(Duration.ofSeconds(20),
                () -> timeService.loopUntil(TARGET.plusSeconds(1)));

        assertThat(iterations).isGreaterThan(10);
        assertThat(timeService.localDateTime()).isBetween(TARGET.plusSeconds(1), TARGET.plusSeconds(15));
    }

    @Test
    void offsetModeShiftsTheRealClockForwardAndBackward() throws Exception {
        admin("update time_travel_override set enabled = true, travel_mode = 'OFFSET', offset_seconds = 864000");
        LocalDateTime real = adminValue("select localtimestamp", LocalDateTime.class);
        LocalDateTime first = timeService.localDateTime();
        assertThat(first).isCloseTo(real.plusDays(10), within(5, ChronoUnit.SECONDS));
        assertThat(mapper.databaseLocalTimestamp()).isCloseTo(real.plusDays(10), within(5, ChronoUnit.SECONDS));

        Thread.sleep(1100);
        assertThat(timeService.localDateTime()).as("the shifted clock keeps running")
                .isAfterOrEqualTo(first.plusSeconds(1));

        admin("update time_travel_override set offset_seconds = -3600");
        real = adminValue("select localtimestamp", LocalDateTime.class);
        assertThat(timeService.localDateTime()).isCloseTo(real.minusHours(1), within(5, ChronoUnit.SECONDS));
        assertThat(timeService.databaseNow().toInstant())
                .isCloseTo(real.minusHours(1).atZone(ZoneId.systemDefault()).toInstant(),
                        within(5, ChronoUnit.SECONDS));
    }

    @Test
    void changesToTheRowApplyOnTheVeryNextCall() {
        freezeAt("2099-02-01 00:00:00", 600);
        assertThat(timeService.today()).isEqualTo(LocalDate.of(2099, 2, 1));
        assertThat(mapper.countExpired()).isEqualTo(1);

        freezeAt("2099-06-01 08:30:00", 600);
        assertThat(timeService.localDateTime()).isEqualTo(LocalDateTime.of(2099, 6, 1, 8, 30));
        assertThat(mapper.countExpired()).isEqualTo(2);
        assertThat(repository.countExpiredJpql()).isEqualTo(2);

        admin("update time_travel_override set enabled = false");
        assertThat(timeService.today().getYear()).isLessThan(REAL_YEAR_LIMIT);
        assertThat(mapper.countExpired()).isZero();
    }

    @Test
    void everyAnsweredCallIsTracedWithCallSiteAndReturnedTime() {
        freezeAt("2099-02-01 00:00:00", 600);
        admin("truncate time_travel_history");

        timeService.today();
        mapper.databaseCurrentDate();
        timeService.fromInjectedClock();
        timeService.legacyMillis();

        List<Map<String, Object>> rows = adminRows(
                "select api, caller, returned_time::text as returned_time, travel_mode,"
                        + " extract(year from called_at)::int as called_year, thread_name"
                        + " from time_travel_history order by id");
        assertThat(rows).as("one row per call, nothing else: %s", rows).hasSize(4);

        assertThat(rows.get(0)).containsEntry("api", "LocalDate.now()")
                .containsEntry("returned_time", "2099-02-01 00:00:00")
                .containsEntry("travel_mode", "FROZEN");
        assertThat((String) rows.get(0).get("caller")).startsWith("com.example.demo.TimeService.today:");
        assertThat((Integer) rows.get(0).get("called_year")).as("called_at is the real time")
                .isLessThan(REAL_YEAR_LIMIT);
        assertThat((String) rows.get(0).get("thread_name")).isNotBlank();

        assertThat(rows.get(1)).containsEntry("api", "SQL").containsEntry("caller", "select current_date");

        assertThat(rows.get(2)).containsEntry("api", injectedClockApi());
        assertThat(rows.get(3)).containsEntry("api", "System.currentTimeMillis()");
        assertThat((String) rows.get(3).get("caller")).startsWith("com.example.demo.TimeService.legacyMillis:");
        assertThat((String) rows.get(2).get("caller"))
                .startsWith("com.example.demo.TimeService.fromInjectedClock:");
    }

    @Test
    void configurationChangesAreAuditedWithRealTimestamps() {
        long before = adminValue("select count(*) from time_travel_audit", Long.class);

        freezeAt("2099-02-01 00:00:00", 600);
        admin("update time_travel_override set note = 'only a note'");

        assertThat(adminValue("select count(*) from time_travel_audit", Long.class)).isEqualTo(before + 1);
        Map<String, Object> last = adminRows(
                "select operation, old_enabled, new_enabled, new_travel_mode, new_target_time::text as target,"
                        + " new_freeze_max_seconds, extract(year from changed_at)::int as changed_year"
                        + " from time_travel_audit order by id desc limit 1").get(0);
        assertThat(last).containsEntry("operation", "UPDATE")
                .containsEntry("old_enabled", false)
                .containsEntry("new_enabled", true)
                .containsEntry("new_travel_mode", "FROZEN")
                .containsEntry("target", "2099-02-01 00:00:00")
                .containsEntry("new_freeze_max_seconds", 600);
        assertThat((Integer) last.get("changed_year")).isLessThan(REAL_YEAR_LIMIT);
    }

    @Test
    void literalsDdlAndColumnDefaultsKeepTheRealDatabaseTime() {
        freezeAt("2099-02-01 00:00:00", 600);

        assertThat(jdbcTemplate.queryForObject("select 'now()'", String.class)).isEqualTo("now()");

        jdbcTemplate.execute("drop table if exists tt_default_probe");
        jdbcTemplate.execute("create table tt_default_probe (id int, created_at timestamptz default now())");
        jdbcTemplate.update("insert into tt_default_probe (id) values (1)");
        jdbcTemplate.update("insert into tt_default_probe (id, created_at) values (2, now())");

        assertThat(adminValue("select extract(year from created_at)::int from tt_default_probe where id = 1",
                Integer.class)).as("column DEFAULT runs inside the database: real time").isLessThan(REAL_YEAR_LIMIT);
        assertThat(adminValue("select extract(year from created_at)::int from tt_default_probe where id = 2",
                Integer.class)).as("now() written in the statement: fake time").isEqualTo(2099);
        jdbcTemplate.execute("drop table tt_default_probe");
    }

    @Test
    void bareSelectItemsKeepTheirColumnLabel() {
        freezeAt("2099-02-01 00:00:00", 600);

        assertThat(jdbcTemplate.queryForMap("select now()")).containsOnlyKeys("now");
        assertThat(jdbcTemplate.queryForMap("select current_date")).containsOnlyKeys("current_date");
    }
}
