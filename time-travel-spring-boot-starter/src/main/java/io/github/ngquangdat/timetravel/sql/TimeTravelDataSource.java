package io.github.ngquangdat.timetravel.sql;

import java.lang.reflect.InvocationHandler;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.ZoneId;
import java.util.Arrays;
import java.util.HashSet;
import java.util.Set;

import javax.sql.DataSource;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.datasource.DelegatingDataSource;

import io.github.ngquangdat.timetravel.TimeTravel;
import io.github.ngquangdat.timetravel.db.Database;

/**
 * Wraps the application's {@link DataSource} so every SQL string passes through a {@link SqlRewriter}
 * before it reaches the driver. Because JPA/Hibernate, MyBatis and {@code JdbcTemplate} all obtain their
 * connections from the {@code DataSource} bean, one wrapper covers all three.
 *
 * <p>The database type is detected per data source from the JDBC metadata, so an application with both a
 * PostgreSQL and an Oracle data source gets the right rewriter for each. Unsupported databases are passed
 * through untouched.
 */
public class TimeTravelDataSource extends DelegatingDataSource {

    private static final Logger log = LoggerFactory.getLogger(TimeTravelDataSource.class);

    private static final Set<String> CONNECTION_SQL_METHODS =
            new HashSet<>(Arrays.asList("prepareStatement", "prepareCall", "nativeSQL"));
    private static final Set<String> STATEMENT_SQL_METHODS = new HashSet<>(
            Arrays.asList("execute", "executeQuery", "executeUpdate", "executeLargeUpdate", "addBatch"));

    /** Marker for "detected, and not a supported database". */
    private static final SqlRewriter UNSUPPORTED = new PostgresSqlRewriter();

    private volatile SqlRewriter rewriter;

    public TimeTravelDataSource(DataSource target) {
        super(target);
    }

    @Override
    public Connection getConnection() throws SQLException {
        return wrap(obtainTargetDataSource().getConnection());
    }

    @Override
    public Connection getConnection(String username, String password) throws SQLException {
        return wrap(obtainTargetDataSource().getConnection(username, password));
    }

    private Connection wrap(Connection connection) {
        if (!TimeTravel.isInstalled()) {
            return connection;
        }
        SqlRewriter current = rewriterFor(connection);
        if (current == UNSUPPORTED) {
            return connection;
        }
        return (Connection) Proxy.newProxyInstance(
                TimeTravelDataSource.class.getClassLoader(),
                new Class<?>[] {Connection.class},
                new RewritingHandler(connection, current, CONNECTION_SQL_METHODS, null));
    }

    private SqlRewriter rewriterFor(Connection connection) {
        SqlRewriter current = rewriter;
        if (current != null) {
            return current;
        }
        try {
            String product = connection.getMetaData().getDatabaseProductName();
            Database database = Database.fromProductName(product);
            if (database == null) {
                log.warn("[time-travel] SQL rewriting is not supported for '{}'; statements on this data source "
                        + "keep the real database time.", product);
                current = UNSUPPORTED;
            } else {
                current = database.newRewriter(ZoneId::systemDefault);
            }
        } catch (SQLException e) {
            log.warn("[time-travel] Cannot detect the database type, SQL rewriting is off for this data source: {}",
                    e.toString());
            current = UNSUPPORTED;
        }
        rewriter = current;
        return current;
    }

    /** The statement as it appears in the call trace: single line, at most 500 characters. */
    static String abbreviate(String sql) {
        String singleLine = sql.trim().replaceAll("\\s+", " ");
        return singleLine.length() <= 500 ? singleLine : singleLine.substring(0, 497) + "...";
    }

    /** Shared by the connection proxy and the plain {@link Statement} proxies it hands out. */
    private static final class RewritingHandler implements InvocationHandler {

        private final Object target;
        private final SqlRewriter rewriter;
        private final Set<String> sqlMethods;
        /** For statement proxies: the connection proxy that created them. */
        private final Object owner;

        RewritingHandler(Object target, SqlRewriter rewriter, Set<String> sqlMethods, Object owner) {
            this.target = target;
            this.rewriter = rewriter;
            this.sqlMethods = sqlMethods;
            this.owner = owner;
        }

        @Override
        public Object invoke(Object proxy, Method method, Object[] args) throws Throwable {
            String name = method.getName();
            int argCount = args == null ? 0 : args.length;
            // Spring compares connections by identity/equals; answer for the proxy, not for the target.
            if (argCount == 1 && name.equals("equals")) {
                return proxy == args[0];
            }
            if (argCount == 0 && name.equals("hashCode")) {
                return System.identityHashCode(proxy);
            }
            if (owner != null && argCount == 0 && name.equals("getConnection")) {
                return owner;
            }

            Object[] actualArgs = args;
            if (argCount > 0 && args[0] instanceof String && sqlMethods.contains(name)) {
                String original = (String) args[0];
                String rewritten = rewriter.rewrite(original,
                        () -> TimeTravel.fakeInstantOrNull("SQL", abbreviate(original)));
                if (rewritten != original) {
                    log.debug("[time-travel] rewrote SQL: {}", rewritten);
                    actualArgs = args.clone();
                    actualArgs[0] = rewritten;
                }
            }

            Object result;
            try {
                result = method.invoke(target, actualArgs);
            } catch (InvocationTargetException e) {
                throw e.getCause();
            }
            if (owner == null && argCount <= 3 && name.equals("createStatement") && result instanceof Statement) {
                return Proxy.newProxyInstance(
                        TimeTravelDataSource.class.getClassLoader(),
                        new Class<?>[] {Statement.class},
                        new RewritingHandler(result, rewriter, STATEMENT_SQL_METHODS, proxy));
            }
            return result;
        }
    }
}
