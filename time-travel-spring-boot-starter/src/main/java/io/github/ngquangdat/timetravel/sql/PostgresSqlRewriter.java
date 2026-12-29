package io.github.ngquangdat.timetravel.sql;

import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.HashMap;
import java.util.Map;

/**
 * PostgreSQL: {@code now()}, {@code current_timestamp}, {@code current_date}, {@code current_time},
 * {@code localtimestamp}, {@code localtime}, {@code transaction_timestamp()}, {@code statement_timestamp()}
 * and {@code clock_timestamp()}.
 *
 * <p>Everything is derived from one {@code TIMESTAMPTZ} literal in UTC; date and local variants are casts of
 * it, so the session time zone applies exactly as it does for the real functions.
 */
public class PostgresSqlRewriter extends SqlRewriter {

    private static final DateTimeFormatter UTC_LITERAL =
            DateTimeFormatter.ofPattern("uuuu-MM-dd HH:mm:ss.SSSSSS").withZone(ZoneOffset.UTC);

    private static final String[] HINTS = {"now", "current_date", "current_time", "localtime", "_timestamp"};

    private static final Map<String, TimeFunction> FUNCTIONS = new HashMap<>();

    static {
        FUNCTIONS.put("now", new TimeFunction("timestamptz", Parens.EMPTY_REQUIRED));
        FUNCTIONS.put("transaction_timestamp", new TimeFunction("timestamptz", Parens.EMPTY_REQUIRED));
        FUNCTIONS.put("statement_timestamp", new TimeFunction("timestamptz", Parens.EMPTY_REQUIRED));
        FUNCTIONS.put("clock_timestamp", new TimeFunction("timestamptz", Parens.EMPTY_REQUIRED));
        FUNCTIONS.put("current_timestamp", new TimeFunction("timestamptz", Parens.OPTIONAL_PRECISION));
        FUNCTIONS.put("localtimestamp", new TimeFunction("timestamp", Parens.OPTIONAL_PRECISION));
        FUNCTIONS.put("current_time", new TimeFunction("timetz", Parens.OPTIONAL_PRECISION));
        FUNCTIONS.put("localtime", new TimeFunction("time", Parens.OPTIONAL_PRECISION));
        FUNCTIONS.put("current_date", new TimeFunction("date", Parens.NONE));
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
        String base = "TIMESTAMPTZ '" + UTC_LITERAL.format(fake) + "+00'";
        if (precision != null) {
            return "CAST(" + base + " AS " + function.sqlType + "(" + precision + "))";
        }
        if (function.sqlType.equals("timestamptz")) {
            return "(" + base + ")";
        }
        return "CAST(" + base + " AS " + function.sqlType + ")";
    }

    @Override
    protected String label(String functionName, String precision) {
        return functionName;
    }

    @Override
    protected String builtinQualifier() {
        return "pg_catalog";
    }

    @Override
    protected boolean nestedBlockComments() {
        return true;
    }

    /** {@code E'..'} strings use backslash escapes; every other prefix ({@code B}, {@code X}, {@code U&}) does not. */
    @Override
    protected int skipPrefixedString(String sql, int prefixStart, int quote) {
        boolean escapeString = quote - prefixStart == 1
                && (sql.charAt(prefixStart) == 'e' || sql.charAt(prefixStart) == 'E');
        return skipQuoted(sql, quote, '\'', escapeString);
    }

    /** Dollar-quoted strings: {@code $$ .. $$} and {@code $tag$ .. $tag$}. */
    @Override
    protected int skipDialectToken(String sql, int i) {
        final int n = sql.length();
        if (sql.charAt(i) != '$') {
            return i;
        }
        int j = i + 1;
        if (j < n && (Character.isLetter(sql.charAt(j)) || sql.charAt(j) == '_')) {
            j++;
            while (j < n && (Character.isLetterOrDigit(sql.charAt(j)) || sql.charAt(j) == '_')) {
                j++;
            }
        }
        if (j >= n || sql.charAt(j) != '$') {
            return i; // a positional parameter such as $1
        }
        String tag = sql.substring(i, j + 1);
        int close = sql.indexOf(tag, j + 1);
        return close < 0 ? n : close + tag.length();
    }
}
