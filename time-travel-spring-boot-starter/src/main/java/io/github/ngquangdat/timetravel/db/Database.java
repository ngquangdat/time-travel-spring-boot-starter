package io.github.ngquangdat.timetravel.db;

import java.time.ZoneId;
import java.util.Locale;
import java.util.function.Supplier;

import io.github.ngquangdat.timetravel.sql.OracleSqlRewriter;
import io.github.ngquangdat.timetravel.sql.PostgresSqlRewriter;
import io.github.ngquangdat.timetravel.sql.SqlRewriter;

/** Databases the starter knows how to talk to. */
public enum Database {

    POSTGRESQL(
            "schema-postgresql.sql",
            "SELECT travel_mode, offset_seconds, CASE"
                    + " WHEN clock_timestamp() - anchored_at > freeze_max_seconds * interval '1 second'"
                    + " THEN target_time + (clock_timestamp() - anchored_at - freeze_max_seconds * interval '1 second')"
                    + " ELSE target_time END"
                    + " FROM time_travel_override WHERE id = 1 AND enabled",
            "INSERT INTO time_travel_history (returned_time, travel_mode, api, caller, thread_name)"
                    + " VALUES (?, ?, ?, ?, ?)"),

    ORACLE(
            "schema-oracle.sql",
            "SELECT travel_mode, offset_seconds, CASE"
                    + " WHEN SYSTIMESTAMP - anchored_at > NUMTODSINTERVAL(freeze_max_seconds, 'SECOND')"
                    + " THEN target_time + (SYSTIMESTAMP - anchored_at - NUMTODSINTERVAL(freeze_max_seconds, 'SECOND'))"
                    + " ELSE target_time END"
                    + " FROM time_travel_override WHERE id = 1 AND enabled = 1",
            "INSERT INTO time_travel_history (id, returned_time, travel_mode, api, caller, thread_name)"
                    + " VALUES (time_travel_history_seq.NEXTVAL, ?, ?, ?, ?, ?)");

    private final String schemaResource;
    private final String lookupSql;
    private final String traceSql;

    Database(String schemaResource, String lookupSql, String traceSql) {
        this.schemaResource = schemaResource;
        this.lookupSql = lookupSql;
        this.traceSql = traceSql;
    }

    /** Classpath name of the DDL script, relative to {@code io/github/ngquangdat/timetravel/}. */
    public String schemaResource() {
        return schemaResource;
    }

    /**
     * Query returning {@code travel_mode}, {@code offset_seconds} and the current frozen-mode time, or no row
     * when the override is disabled.
     *
     * <p>The third column implements FROZEN: {@code target_time} for the first {@code freeze_max_seconds}
     * after the override was set, then the clock resumes from {@code target_time} so deadline loops in the
     * application can finish. Elapsed time uses the database clock on both sides of the subtraction, so
     * JVM/database clock skew does not matter.
     */
    public String lookupSql() {
        return lookupSql;
    }

    /** Insert of one call-trace row: returned_time, travel_mode, api, caller, thread_name. */
    public String traceSql() {
        return traceSql;
    }

    public SqlRewriter newRewriter(Supplier<ZoneId> zone) {
        return this == ORACLE ? new OracleSqlRewriter(zone) : new PostgresSqlRewriter();
    }

    /** @return the database for a JDBC URL, or {@code null} when it is not supported */
    public static Database fromJdbcUrl(String url) {
        if (url == null) {
            return null;
        }
        String lower = url.toLowerCase(Locale.ROOT);
        if (lower.contains(":postgresql:")) {
            return POSTGRESQL;
        }
        if (lower.contains(":oracle:")) {
            return ORACLE;
        }
        return null;
    }

    /** @return the database for {@code DatabaseMetaData.getDatabaseProductName()}, or {@code null} */
    public static Database fromProductName(String productName) {
        if (productName == null) {
            return null;
        }
        String lower = productName.toLowerCase(Locale.ROOT);
        if (lower.contains("postgres")) {
            return POSTGRESQL;
        }
        if (lower.contains("oracle")) {
            return ORACLE;
        }
        return null;
    }

    /** @return the database for a {@code time-travel.database} value, or {@code null} for blank */
    public static Database fromName(String name) {
        if (name == null || name.trim().isEmpty()) {
            return null;
        }
        String lower = name.trim().toLowerCase(Locale.ROOT);
        if (lower.startsWith("postgres")) {
            return POSTGRESQL;
        }
        if (lower.equals("oracle")) {
            return ORACLE;
        }
        throw new IllegalArgumentException(
                "Unsupported time-travel.database '" + name + "'. Supported: postgresql, oracle");
    }
}
