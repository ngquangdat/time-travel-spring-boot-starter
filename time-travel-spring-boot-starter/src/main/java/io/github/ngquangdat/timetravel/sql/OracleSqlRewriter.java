package io.github.ngquangdat.timetravel.sql;

import java.time.Instant;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;
import java.util.function.Supplier;

/**
 * Oracle: {@code SYSDATE}, {@code SYSTIMESTAMP}, {@code CURRENT_DATE}, {@code CURRENT_TIMESTAMP} and
 * {@code LOCALTIMESTAMP}.
 *
 * <p>Literals are written as wall-clock values in the application's time zone. For {@code CURRENT_DATE},
 * {@code CURRENT_TIMESTAMP} and {@code LOCALTIMESTAMP} that matches Oracle exactly, because the JDBC driver
 * sets the session time zone to the JVM's. {@code SYSDATE} and {@code SYSTIMESTAMP} really use the database
 * server's time zone, so they are only equivalent when the application and the server share a time zone.
 */
public class OracleSqlRewriter extends SqlRewriter {

    private static final DateTimeFormatter DATE = DateTimeFormatter.ofPattern("uuuu-MM-dd HH:mm:ss");
    private static final DateTimeFormatter TIMESTAMP = DateTimeFormatter.ofPattern("uuuu-MM-dd HH:mm:ss.SSSSSS");
    private static final DateTimeFormatter TIMESTAMP_TZ =
            DateTimeFormatter.ofPattern("uuuu-MM-dd HH:mm:ss.SSSSSS xxx");

    private static final String DATE_TYPE = "DATE";
    private static final String TIMESTAMP_TYPE = "TIMESTAMP";
    private static final String TIMESTAMP_TZ_TYPE = "TIMESTAMP WITH TIME ZONE";

    private static final String[] HINTS = {"sysdate", "systimestamp", "current_date", "current_timestamp",
            "localtimestamp"};

    private static final Map<String, TimeFunction> FUNCTIONS = new HashMap<>();

    static {
        FUNCTIONS.put("sysdate", new TimeFunction(DATE_TYPE, Parens.NONE));
        FUNCTIONS.put("current_date", new TimeFunction(DATE_TYPE, Parens.NONE));
        FUNCTIONS.put("systimestamp", new TimeFunction(TIMESTAMP_TZ_TYPE, Parens.NONE));
        FUNCTIONS.put("current_timestamp", new TimeFunction(TIMESTAMP_TZ_TYPE, Parens.OPTIONAL_PRECISION));
        FUNCTIONS.put("localtimestamp", new TimeFunction(TIMESTAMP_TYPE, Parens.OPTIONAL_PRECISION));
    }

    private final Supplier<ZoneId> zone;

    public OracleSqlRewriter(Supplier<ZoneId> zone) {
        this.zone = zone;
    }

    @Override
    protected Map<String, TimeFunction> functions() {
        return FUNCTIONS;
    }

    @Override
    protected String[] hints() {
        return HINTS;
    }

    @Override
    protected String literal(TimeFunction function, String precision, Instant fake) {
        ZonedDateTime local = fake.atZone(zone.get());
        if (function.sqlType.equals(DATE_TYPE)) {
            return "TO_DATE('" + DATE.format(local) + "', 'YYYY-MM-DD HH24:MI:SS')";
        }
        if (function.sqlType.equals(TIMESTAMP_TYPE)) {
            String value = "TO_TIMESTAMP('" + TIMESTAMP.format(local) + "', 'YYYY-MM-DD HH24:MI:SS.FF6')";
            return precision == null ? value : "CAST(" + value + " AS TIMESTAMP(" + precision + "))";
        }
        String value = "TO_TIMESTAMP_TZ('" + TIMESTAMP_TZ.format(local) + "', 'YYYY-MM-DD HH24:MI:SS.FF6 TZH:TZM')";
        return precision == null ? value : "CAST(" + value + " AS TIMESTAMP(" + precision + ") WITH TIME ZONE)";
    }

    @Override
    protected String label(String functionName, String precision) {
        String upper = functionName.toUpperCase(Locale.ROOT);
        return precision == null ? upper : upper + "(" + precision + ")";
    }

    @Override
    protected boolean isIdentifierPart(char c) {
        return super.isIdentifierPart(c) || c == '#';
    }

    /** Alternative quoting: {@code q'[ .. ]'}, {@code q'{ .. }'}, {@code q'! .. !'}, also with an N prefix. */
    @Override
    protected int skipPrefixedString(String sql, int prefixStart, int quote) {
        char last = sql.charAt(quote - 1);
        int prefixLength = quote - prefixStart;
        boolean alternative = (last == 'q' || last == 'Q')
                && (prefixLength == 1 || (prefixLength == 2
                        && (sql.charAt(prefixStart) == 'n' || sql.charAt(prefixStart) == 'N')));
        if (!alternative || quote + 1 >= sql.length()) {
            return skipQuoted(sql, quote, '\'', false);
        }
        char open = sql.charAt(quote + 1);
        char close;
        switch (open) {
            case '[':
                close = ']';
                break;
            case '{':
                close = '}';
                break;
            case '(':
                close = ')';
                break;
            case '<':
                close = '>';
                break;
            default:
                close = open;
        }
        int end = sql.indexOf(close + "'", quote + 2);
        return end < 0 ? sql.length() : end + 2;
    }
}
