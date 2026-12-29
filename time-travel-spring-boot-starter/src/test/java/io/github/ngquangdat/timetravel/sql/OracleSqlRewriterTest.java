package io.github.ngquangdat.timetravel.sql;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Instant;
import java.time.ZoneId;

import org.junit.jupiter.api.Test;

class OracleSqlRewriterTest {

    /** 2027-02-01 00:00:00 in Asia/Ho_Chi_Minh. */
    private static final Instant FAKE = Instant.parse("2027-01-31T17:00:00Z");
    private static final String DATE = "TO_DATE('2027-02-01 00:00:00', 'YYYY-MM-DD HH24:MI:SS')";
    private static final String TS = "TO_TIMESTAMP('2027-02-01 00:00:00.000000', 'YYYY-MM-DD HH24:MI:SS.FF6')";
    private static final String TSTZ =
            "TO_TIMESTAMP_TZ('2027-02-01 00:00:00.000000 +07:00', 'YYYY-MM-DD HH24:MI:SS.FF6 TZH:TZM')";

    private final OracleSqlRewriter rewriter = new OracleSqlRewriter(() -> ZoneId.of("Asia/Ho_Chi_Minh"));

    private String rewrite(String sql) {
        return rewriter.rewrite(sql, () -> FAKE);
    }

    @Test
    void replacesEveryOracleTimeFunction() {
        assertThat(rewrite("UPDATE t SET a = SYSDATE, b = systimestamp, c = CURRENT_DATE, d = CURRENT_TIMESTAMP,"
                + " e = LOCALTIMESTAMP WHERE f < sysdate - 7"))
                .isEqualTo("UPDATE t SET a = " + DATE + ", b = " + TSTZ + ", c = " + DATE + ", d = " + TSTZ
                        + ", e = " + TS + " WHERE f < " + DATE + " - 7");
    }

    @Test
    void keepsPrecision() {
        assertThat(rewrite("insert into t (a, b) values (CURRENT_TIMESTAMP(3), LOCALTIMESTAMP(0))"))
                .isEqualTo("insert into t (a, b) values (CAST(" + TSTZ + " AS TIMESTAMP(3) WITH TIME ZONE),"
                        + " CAST(" + TS + " AS TIMESTAMP(0)))");
    }

    @Test
    void keepsColumnLabelOfBareFirstSelectItem() {
        assertThat(rewrite("select sysdate from dual")).isEqualTo("select " + DATE + " AS \"SYSDATE\" from dual");
        assertThat(rewrite("SELECT CURRENT_TIMESTAMP(3) FROM DUAL"))
                .isEqualTo("SELECT CAST(" + TSTZ + " AS TIMESTAMP(3) WITH TIME ZONE) AS \"CURRENT_TIMESTAMP(3)\""
                        + " FROM DUAL");
        assertThat(rewrite("select sysdate d from dual")).isEqualTo("select " + DATE + " d from dual");
        assertThat(rewrite("select trunc(sysdate) from dual")).isEqualTo("select trunc(" + DATE + ") from dual");
    }

    @Test
    void leavesStringsHintsAndAlternativeQuotingAlone() {
        String sql = "select /*+ sysdate */ 'sysdate', q'[it's sysdate]', Q'{sysdate}', nq'!sysdate!', \"SYSDATE\""
                + " from dual -- sysdate";
        assertThat(rewrite(sql)).isSameAs(sql);
        assertThat(rewrite("select q'[a'b]', sysdate from dual"))
                .isEqualTo("select q'[a'b]', " + DATE + " from dual");
    }

    @Test
    void leavesBindVariablesQualifiedNamesAndLookalikesAlone() {
        String sql = "select :sysdate, t.sysdate, my_sysdate, sysdate# , sysdate_col from t";
        assertThat(rewrite(sql)).isSameAs(sql);
    }

    @Test
    void neverTouchesDdlOrPlSql() {
        String ddl = "CREATE TABLE t (id NUMBER, created DATE DEFAULT SYSDATE)";
        assertThat(rewrite(ddl)).isSameAs(ddl);
        String block = "BEGIN INSERT INTO t (d) VALUES (SYSDATE); END;";
        assertThat(rewrite(block)).isSameAs(block);
        String call = "{call close_day(sysdate)}";
        assertThat(rewrite(call)).isSameAs(call);
    }

    @Test
    void rewritesMergeAndSubqueries() {
        assertThat(rewrite("merge into t using (select sysdate d from dual) s on (t.id = 1)"
                + " when matched then update set t.d = systimestamp"))
                .isEqualTo("merge into t using (select " + DATE + " d from dual) s on (t.id = 1)"
                        + " when matched then update set t.d = " + TSTZ);
    }
}
