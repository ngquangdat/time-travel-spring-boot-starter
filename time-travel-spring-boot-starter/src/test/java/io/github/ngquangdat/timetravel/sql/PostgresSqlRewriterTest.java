package io.github.ngquangdat.timetravel.sql;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Instant;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.Test;

class PostgresSqlRewriterTest {

    private static final Instant FAKE = Instant.parse("2027-01-31T17:00:00Z");
    private static final String TS = "TIMESTAMPTZ '2027-01-31 17:00:00.000000+00'";

    private final PostgresSqlRewriter rewriter = new PostgresSqlRewriter();

    private String rewrite(String sql) {
        return rewriter.rewrite(sql, () -> FAKE);
    }

    @Test
    void replacesNowInsideExpressions() {
        assertThat(rewrite("select * from t where created_at < now() - interval '1 day'"))
                .isEqualTo("select * from t where created_at < (" + TS + ") - interval '1 day'");
    }

    @Test
    void replacesEveryPostgresTimeFunction() {
        assertThat(rewrite("update t set a = now ( ), b = CURRENT_TIMESTAMP, c = current_date, d = localtimestamp,"
                + " e = current_time, f = localtime, g = clock_timestamp(), h = transaction_timestamp(),"
                + " i = statement_timestamp()"))
                .isEqualTo("update t set a = (" + TS + "), b = (" + TS + "), c = CAST(" + TS + " AS date),"
                        + " d = CAST(" + TS + " AS timestamp), e = CAST(" + TS + " AS timetz),"
                        + " f = CAST(" + TS + " AS time), g = (" + TS + "), h = (" + TS + "), i = (" + TS + ")");
    }

    @Test
    void keepsPrecision() {
        assertThat(rewrite("insert into t (a, b) values (current_timestamp(3), localtimestamp (0))"))
                .isEqualTo("insert into t (a, b) values (CAST(" + TS + " AS timestamptz(3)),"
                        + " CAST(" + TS + " AS timestamp(0)))");
    }

    @Test
    void keepsColumnLabelOfBareFirstSelectItem() {
        assertThat(rewrite("select now()")).isEqualTo("select (" + TS + ") AS \"now\"");
        assertThat(rewrite("SELECT CURRENT_DATE FROM t"))
                .isEqualTo("SELECT CAST(" + TS + " AS date) AS \"current_date\" FROM t");
        assertThat(rewrite("select now() as n")).isEqualTo("select (" + TS + ") as n");
        assertThat(rewrite("select now() - interval '1 hour'")).isEqualTo("select (" + TS + ") - interval '1 hour'");
    }

    @Test
    void leavesStringsQuotedIdentifiersAndCommentsAlone() {
        String sql = "select 'now()', 'it''s current_date', \"now\"(), E'a\\'now()', $$ now() $$, $tag$ current_date $tag$"
                + " /* now() /* nested */ now() */ from t -- now()";
        assertThat(rewrite(sql)).isSameAs(sql);
    }

    @Test
    void stillReplacesAfterSkippedLiterals() {
        assertThat(rewrite("select 'now()', E'x\\'', $$now()$$, now() from t -- current_date"))
                .isEqualTo("select 'now()', E'x\\'', $$now()$$, (" + TS + ") from t -- current_date");
    }

    @Test
    void respectsWordBoundariesAndQualifiers() {
        String sql = "select snow(), nowhere, now, t.current_date, myschema.now(), now(1), renow() from t";
        assertThat(rewrite(sql)).isSameAs(sql);
        assertThat(rewrite("select x, pg_catalog.now() from t")).isEqualTo("select x, (" + TS + ") from t");
    }

    @Test
    void leavesPositionalParametersAndBindVariablesAlone() {
        assertThat(rewrite("select * from t where a = $1 and b < now() and c = ?"))
                .isEqualTo("select * from t where a = $1 and b < (" + TS + ") and c = ?");
        String named = "select * from t where a = :current_date";
        assertThat(rewrite(named)).isSameAs(named);
    }

    @Test
    void neverTouchesDdlOrProcedureCalls() {
        String ddl = "create table t (id int, created_at timestamptz default now())";
        assertThat(rewrite(ddl)).isSameAs(ddl);
        String alter = "ALTER TABLE t ALTER COLUMN c SET DEFAULT current_timestamp";
        assertThat(rewrite(alter)).isSameAs(alter);
        String call = "call refresh_stats(now())";
        assertThat(rewrite(call)).isSameAs(call);
    }

    @Test
    void rewritesCtesSubqueriesAndCommentedStatements() {
        assertThat(rewrite("/* load */ with x as (select now() as n) select * from x"))
                .isEqualTo("/* load */ with x as (select (" + TS + ") as n) select * from x");
        assertThat(rewrite("(select current_date) union (select current_date)"))
                .isEqualTo("(select CAST(" + TS + " AS date) AS \"current_date\") union (select CAST(" + TS
                        + " AS date) AS \"current_date\")");
    }

    @Test
    void returnsOriginalWhenNoOverrideIsActive() {
        String sql = "select now()";
        assertThat(rewriter.rewrite(sql, () -> null)).isSameAs(sql);
    }

    @Test
    void asksForTheFakeTimeOnlyWhenNeededAndOnlyOnce() {
        AtomicInteger calls = new AtomicInteger();
        rewriter.rewrite("select 1 from known_items", () -> {
            calls.incrementAndGet();
            return FAKE;
        });
        assertThat(calls).hasValue(0);
        rewriter.rewrite("select now(), current_date, localtimestamp", () -> {
            calls.incrementAndGet();
            return FAKE;
        });
        assertThat(calls).hasValue(1);
    }
}
