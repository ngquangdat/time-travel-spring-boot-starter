package io.github.ngquangdat.timetravel.db;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;

import io.github.ngquangdat.timetravel.OverrideSource;

/**
 * Reads {@code time_travel_override} and writes the call trace to {@code time_travel_history} through a
 * small dedicated auto-commit pool.
 *
 * <p>The dedicated pool is required, not an optimisation: a connection that is part of a business
 * transaction may see an old snapshot of the row, its trace rows would roll back with the transaction, and
 * when the main pool is exhausted every {@code now()} call would block waiting for a connection that its
 * own thread is holding.
 */
public class JdbcOverrideStore implements OverrideSource, AutoCloseable {

    private static final Logger log = LoggerFactory.getLogger(JdbcOverrideStore.class);

    /** Advisory lock key so that instances starting at the same time do not race on the DDL (PostgreSQL). */
    private static final long SCHEMA_LOCK_KEY = 727_274_001L;

    /** ORA-00955: name is already used by an existing object. */
    private static final int ORA_NAME_ALREADY_USED = 955;

    private static final String MODE_OFFSET = "OFFSET";
    private static final int API_MAX = 200;
    private static final int CALLER_MAX = 1000;
    private static final int THREAD_MAX = 200;
    private static final long WARN_INTERVAL_NANOS = TimeUnit.SECONDS.toNanos(60);

    private final Database database;
    private final boolean traceCalls;
    private final HikariDataSource pool;
    private final AtomicLong lastTraceWarnNanos = new AtomicLong();

    public JdbcOverrideStore(Database database, String url, String username, String password, int poolSize,
            boolean traceCalls) {
        this.database = database;
        this.traceCalls = traceCalls;
        HikariConfig config = new HikariConfig();
        config.setPoolName("time-travel");
        config.setJdbcUrl(url);
        if (username != null) {
            config.setUsername(username);
        }
        if (password != null) {
            config.setPassword(password);
        }
        config.setMaximumPoolSize(Math.max(1, poolSize));
        config.setMinimumIdle(1);
        config.setAutoCommit(true);
        config.setConnectionTimeout(3_000);
        this.pool = new HikariDataSource(config);
    }

    public Database database() {
        return database;
    }

    @Override
    public Instant currentFakeInstant(String api, String caller) {
        try (Connection connection = pool.getConnection()) {
            String mode;
            Instant fake;
            try (PreparedStatement statement = connection.prepareStatement(database.lookupSql());
                 ResultSet rs = statement.executeQuery()) {
                if (!rs.next()) {
                    return null;
                }
                mode = rs.getString(1);
                if (MODE_OFFSET.equals(mode)) {
                    // Real time shifted by a fixed number of seconds (may be negative).
                    fake = Instant.now().plusSeconds(rs.getLong(2));
                } else {
                    Timestamp frozen = rs.getTimestamp(3);
                    if (frozen == null) {
                        return null;
                    }
                    // target_time is a wall-clock value in the JVM default zone: typing '2027-02-01 00:00:00'
                    // makes LocalDateTime.now() return exactly that.
                    fake = frozen.toLocalDateTime().atZone(ZoneId.systemDefault()).toInstant();
                }
            }
            if (traceCalls) {
                trace(connection, fake, mode, api, caller);
            }
            return fake;
        } catch (SQLException e) {
            throw new IllegalStateException(e.getMessage(), e);
        }
    }

    /** One row per answered call. A failure here must never change what the application gets back. */
    private void trace(Connection connection, Instant fake, String mode, String api, String caller) {
        try (PreparedStatement insert = connection.prepareStatement(database.traceSql())) {
            insert.setTimestamp(1, Timestamp.valueOf(LocalDateTime.ofInstant(fake, ZoneId.systemDefault())));
            insert.setString(2, mode);
            insert.setString(3, truncate(api, API_MAX));
            insert.setString(4, truncate(caller, CALLER_MAX));
            insert.setString(5, truncate(Thread.currentThread().getName(), THREAD_MAX));
            insert.executeUpdate();
        } catch (SQLException e) {
            long now = System.nanoTime();
            long last = lastTraceWarnNanos.get();
            if ((last == 0 || now - last > WARN_INTERVAL_NANOS) && lastTraceWarnNanos.compareAndSet(last, now)) {
                log.warn("[time-travel] Cannot write time_travel_history (the override still applies): {}",
                        e.toString());
            }
        }
    }

    private static String truncate(String value, int max) {
        return value == null || value.length() <= max ? value : value.substring(0, max);
    }

    /** Creates the override, history and audit tables and the audit trigger when they do not exist yet. */
    public void initSchema() {
        String script = readSchemaScript();
        try (Connection connection = pool.getConnection()) {
            if (database == Database.ORACLE) {
                initOracle(connection, script);
            } else {
                initPostgres(connection, script);
            }
        } catch (SQLException e) {
            throw new IllegalStateException(
                    "[time-travel] Cannot create the time_travel_* tables. Grant the user permission to create "
                            + "tables and triggers, or set time-travel.init-schema=false and run "
                            + database.schemaResource() + " manually: " + e.getMessage(), e);
        }
    }

    private static void initPostgres(Connection connection, String script) throws SQLException {
        connection.setAutoCommit(false);
        try (Statement statement = connection.createStatement()) {
            statement.execute("SELECT pg_advisory_xact_lock(" + SCHEMA_LOCK_KEY + ")");
            // The PostgreSQL driver runs a multi-statement script in one round trip.
            statement.execute(script);
            connection.commit();
        } catch (SQLException e) {
            connection.rollback();
            throw e;
        } finally {
            connection.setAutoCommit(true);
        }
    }

    private static void initOracle(Connection connection, String script) throws SQLException {
        try (Statement statement = connection.createStatement()) {
            // The trigger body contains :OLD / :NEW, which must reach the server untouched.
            statement.setEscapeProcessing(false);
            for (String block : splitOracleScript(script)) {
                try {
                    statement.execute(block);
                } catch (SQLException e) {
                    if (e.getErrorCode() != ORA_NAME_ALREADY_USED) {
                        throw e;
                    }
                }
            }
            // Oracle creates a trigger even when it does not compile; fail here instead of on the first UPDATE.
            try (ResultSet rs = statement.executeQuery(
                    "SELECT status FROM user_objects WHERE object_name = 'TIME_TRAVEL_OVERRIDE_AUDIT' "
                            + "AND object_type = 'TRIGGER'")) {
                if (rs.next() && !"VALID".equalsIgnoreCase(rs.getString(1))) {
                    throw new SQLException("trigger TIME_TRAVEL_OVERRIDE_AUDIT is " + rs.getString(1)
                            + "; see: SELECT text FROM user_errors WHERE name = 'TIME_TRAVEL_OVERRIDE_AUDIT'");
                }
            }
        }
    }

    /** Splits a SQL*Plus style script on lines that contain only {@code /}; comment-only lines are dropped. */
    static List<String> splitOracleScript(String script) {
        List<String> blocks = new ArrayList<>();
        StringBuilder current = new StringBuilder();
        for (String line : script.split("\r?\n")) {
            String trimmed = line.trim();
            if (trimmed.equals("/")) {
                addBlock(blocks, current);
                current.setLength(0);
            } else if (!trimmed.startsWith("--")) {
                current.append(line).append('\n');
            }
        }
        addBlock(blocks, current);
        return blocks;
    }

    private static void addBlock(List<String> blocks, StringBuilder current) {
        String block = current.toString().trim();
        if (!block.isEmpty()) {
            blocks.add(block);
        }
    }

    private String readSchemaScript() {
        String resource = "/io/github/ngquangdat/timetravel/" + database.schemaResource();
        try (InputStream in = JdbcOverrideStore.class.getResourceAsStream(resource)) {
            if (in == null) {
                throw new IllegalStateException("Missing classpath resource " + resource);
            }
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] buffer = new byte[4096];
            int read;
            while ((read = in.read(buffer)) != -1) {
                out.write(buffer, 0, read);
            }
            return new String(out.toByteArray(), StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
    }

    @Override
    public void close() {
        pool.close();
    }
}
