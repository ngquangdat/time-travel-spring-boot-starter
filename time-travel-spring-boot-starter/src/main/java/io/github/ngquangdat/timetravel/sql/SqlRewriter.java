package io.github.ngquangdat.timetravel.sql;

import java.time.Instant;
import java.util.Arrays;
import java.util.HashSet;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.function.Supplier;

/**
 * Replaces the database's "current time" functions in a SQL statement with a literal of the fake time,
 * right before the statement is sent to the database.
 *
 * <p>This is a tokenizer, not a SQL parser. It skips string literals, quoted identifiers and comments, and
 * only touches whole words that are known time functions. Rules that keep it safe:
 * <ul>
 *   <li>Only DML is rewritten (statements starting with SELECT, INSERT, UPDATE, DELETE, WITH, MERGE, VALUES).
 *       DDL such as {@code CREATE TABLE ... DEFAULT now()} must keep the function, so it is never touched.</li>
 *   <li>Schema-qualified names ({@code myschema.now()}) and bind variables ({@code :sysdate}) are left alone.</li>
 *   <li>When the function is the first item of a select list and has no alias, the original column label is
 *       kept by appending {@code AS "label"}, so {@code SELECT SYSDATE FROM DUAL} still returns a column
 *       named SYSDATE.</li>
 * </ul>
 *
 * <p>Out of reach by design: column DEFAULTs, triggers, views and stored code, which run inside the database.
 */
public abstract class SqlRewriter {

    /** How a time function is written. */
    protected enum Parens {
        /** A bare keyword, e.g. {@code CURRENT_DATE}, {@code SYSDATE}. */
        NONE,
        /** A function call with empty parentheses, e.g. {@code now()}. */
        EMPTY_REQUIRED,
        /** A keyword with an optional precision, e.g. {@code CURRENT_TIMESTAMP(3)}. */
        OPTIONAL_PRECISION
    }

    /** A time function known to a dialect. */
    protected static final class TimeFunction {
        final String sqlType;
        final Parens parens;

        TimeFunction(String sqlType, Parens parens) {
            this.sqlType = sqlType;
            this.parens = parens;
        }
    }

    private static final Set<String> DML_KEYWORDS = new HashSet<>(
            Arrays.asList("select", "insert", "update", "delete", "with", "merge", "values"));

    /** Lower-case function name to definition. */
    protected abstract Map<String, TimeFunction> functions();

    /** Lower-case fragments; a statement containing none of them is returned without being scanned. */
    protected abstract String[] hints();

    /** The SQL expression that replaces the function. */
    protected abstract String literal(TimeFunction function, String precision, Instant fake);

    /** The column label the database would give the original expression. */
    protected abstract String label(String functionName, String precision);

    /** A schema qualifier (lower case) that still denotes the built-in function, or {@code null}. */
    protected String builtinQualifier() {
        return null;
    }

    protected boolean isIdentifierPart(char c) {
        return Character.isLetterOrDigit(c) || c == '_' || c == '$';
    }

    protected boolean nestedBlockComments() {
        return false;
    }

    /**
     * Skips a string literal that follows a prefix word, e.g. {@code E'..'} or {@code q'[..]'}.
     *
     * @param quote index of the opening quote
     * @return index just after the literal
     */
    protected int skipPrefixedString(String sql, int prefixStart, int quote) {
        return skipQuoted(sql, quote, '\'', false);
    }

    /**
     * Skips a dialect-specific token starting at {@code i} (e.g. PostgreSQL dollar quoting).
     *
     * @return index just after the token, or {@code i} when there is none
     */
    protected int skipDialectToken(String sql, int i) {
        return i;
    }

    /**
     * @param fakeNow supplies the fake instant; called at most once, and only when a time function is found
     * @return the rewritten statement, or the same {@code sql} instance when nothing changed
     */
    public final String rewrite(String sql, Supplier<Instant> fakeNow) {
        if (sql == null || sql.isEmpty() || !mayContainTimeFunction(sql) || !isDml(sql)) {
            return sql;
        }
        final int n = sql.length();
        StringBuilder out = null;
        int copied = 0;
        Instant fake = null;
        boolean afterSelect = false;
        int i = 0;
        while (i < n) {
            char c = sql.charAt(i);
            if (Character.isWhitespace(c)) {
                i++;
                continue;
            }
            if (c == '-' && i + 1 < n && sql.charAt(i + 1) == '-') {
                i = skipLineComment(sql, i);
                continue;
            }
            if (c == '/' && i + 1 < n && sql.charAt(i + 1) == '*') {
                i = skipBlockComment(sql, i);
                continue;
            }
            if (c == '\'' || c == '"') {
                i = skipQuoted(sql, i, c, false);
                afterSelect = false;
                continue;
            }
            if (!Character.isLetter(c) && c != '_') {
                int skipped = skipDialectToken(sql, i);
                i = skipped > i ? skipped : i + 1;
                afterSelect = false;
                continue;
            }

            int start = i;
            i++;
            while (i < n && isIdentifierPart(sql.charAt(i))) {
                i++;
            }
            int end = i;
            boolean firstSelectItem = afterSelect;
            afterSelect = end - start == 6 && sql.regionMatches(true, start, "select", 0, 6);

            if (end < n && sql.charAt(end) == '\'') {
                i = skipPrefixedString(sql, start, end);
                afterSelect = false;
                continue;
            }

            String name = sql.substring(start, end).toLowerCase(Locale.ROOT);
            TimeFunction function = functions().get(name);
            if (function == null) {
                continue;
            }
            if (start > 0 && sql.charAt(start - 1) == ':') {
                continue; // bind variable
            }
            int replaceStart = qualifiedStart(sql, start);
            if (replaceStart < 0) {
                continue; // someone else's function with the same name
            }

            int replaceEnd = end;
            String precision = null;
            int open = skipWhitespace(sql, end);
            if (function.parens != Parens.NONE && open < n && sql.charAt(open) == '(') {
                int close = sql.indexOf(')', open);
                String inside = close < 0 ? null : sql.substring(open + 1, close).trim();
                if (inside != null && inside.isEmpty() && function.parens == Parens.EMPTY_REQUIRED) {
                    replaceEnd = close + 1;
                } else if (inside != null && isDigits(inside) && function.parens == Parens.OPTIONAL_PRECISION) {
                    precision = inside;
                    replaceEnd = close + 1;
                } else if (function.parens == Parens.EMPTY_REQUIRED) {
                    continue; // called with arguments: not the built-in
                }
            } else if (function.parens == Parens.EMPTY_REQUIRED) {
                continue; // a column or alias that happens to be called "now"
            }

            if (fake == null) {
                fake = fakeNow.get();
                if (fake == null) {
                    return sql;
                }
            }
            if (out == null) {
                out = new StringBuilder(n + 96);
            }
            out.append(sql, copied, replaceStart).append(literal(function, precision, fake));
            if (firstSelectItem && replaceStart == start && endsSelectItem(sql, replaceEnd)) {
                out.append(" AS \"").append(label(name, precision)).append('"');
            }
            copied = replaceEnd;
            i = replaceEnd;
            afterSelect = false;
        }
        return out == null ? sql : out.append(sql, copied, n).toString();
    }

    private boolean mayContainTimeFunction(String sql) {
        String lower = sql.toLowerCase(Locale.ROOT);
        for (String hint : hints()) {
            if (lower.contains(hint)) {
                return true;
            }
        }
        return false;
    }

    private boolean isDml(String sql) {
        final int n = sql.length();
        int i = 0;
        while (i < n) {
            char c = sql.charAt(i);
            if (Character.isWhitespace(c) || c == '(') {
                i++;
            } else if (c == '-' && i + 1 < n && sql.charAt(i + 1) == '-') {
                i = skipLineComment(sql, i);
            } else if (c == '/' && i + 1 < n && sql.charAt(i + 1) == '*') {
                i = skipBlockComment(sql, i);
            } else {
                break;
            }
        }
        int start = i;
        while (i < n && Character.isLetter(sql.charAt(i))) {
            i++;
        }
        return DML_KEYWORDS.contains(sql.substring(start, i).toLowerCase(Locale.ROOT));
    }

    /**
     * @return where the replacement starts: {@code start} for an unqualified name, the start of the qualifier
     *         for the built-in schema, or -1 when the name is qualified with any other schema
     */
    private int qualifiedStart(String sql, int start) {
        int dot = lastNonWhitespaceBefore(sql, start);
        if (dot < 0 || sql.charAt(dot) != '.') {
            return start;
        }
        String builtin = builtinQualifier();
        int qualifierEnd = lastNonWhitespaceBefore(sql, dot) + 1;
        int qualifierStart = qualifierEnd;
        while (qualifierStart > 0 && isIdentifierPart(sql.charAt(qualifierStart - 1))) {
            qualifierStart--;
        }
        if (builtin == null
                || qualifierEnd - qualifierStart != builtin.length()
                || !sql.regionMatches(true, qualifierStart, builtin, 0, builtin.length())) {
            return -1;
        }
        int before = lastNonWhitespaceBefore(sql, qualifierStart);
        return before >= 0 && sql.charAt(before) == '.' ? -1 : qualifierStart;
    }

    /** True when the select item ends right here, i.e. it has no alias and is not part of an expression. */
    private boolean endsSelectItem(String sql, int from) {
        int i = skipWhitespace(sql, from);
        if (i >= sql.length()) {
            return true;
        }
        char c = sql.charAt(i);
        if (c == ',' || c == ')' || c == ';') {
            return true;
        }
        return sql.regionMatches(true, i, "from", 0, 4)
                && (i + 4 >= sql.length() || !isIdentifierPart(sql.charAt(i + 4)));
    }

    private static int skipWhitespace(String sql, int i) {
        while (i < sql.length() && Character.isWhitespace(sql.charAt(i))) {
            i++;
        }
        return i;
    }

    private static int lastNonWhitespaceBefore(String sql, int i) {
        int j = i - 1;
        while (j >= 0 && Character.isWhitespace(sql.charAt(j))) {
            j--;
        }
        return j;
    }

    private static boolean isDigits(String s) {
        if (s.isEmpty()) {
            return false;
        }
        for (int i = 0; i < s.length(); i++) {
            if (s.charAt(i) < '0' || s.charAt(i) > '9') {
                return false;
            }
        }
        return true;
    }

    private static int skipLineComment(String sql, int i) {
        int newline = sql.indexOf('\n', i);
        return newline < 0 ? sql.length() : newline + 1;
    }

    private int skipBlockComment(String sql, int i) {
        final int n = sql.length();
        int depth = 1;
        int j = i + 2;
        while (j < n) {
            if (sql.charAt(j) == '*' && j + 1 < n && sql.charAt(j + 1) == '/') {
                j += 2;
                if (--depth == 0) {
                    return j;
                }
            } else if (nestedBlockComments() && sql.charAt(j) == '/' && j + 1 < n && sql.charAt(j + 1) == '*') {
                depth++;
                j += 2;
            } else {
                j++;
            }
        }
        return n;
    }

    /**
     * @param i index of the opening quote
     * @return index just after the closing quote; a doubled quote is an escaped quote
     */
    protected static int skipQuoted(String sql, int i, char quote, boolean backslashEscapes) {
        final int n = sql.length();
        int j = i + 1;
        while (j < n) {
            char c = sql.charAt(j);
            if (backslashEscapes && c == '\\') {
                j += 2;
            } else if (c == quote) {
                if (j + 1 < n && sql.charAt(j + 1) == quote) {
                    j += 2;
                } else {
                    return j + 1;
                }
            } else {
                j++;
            }
        }
        return n;
    }
}
