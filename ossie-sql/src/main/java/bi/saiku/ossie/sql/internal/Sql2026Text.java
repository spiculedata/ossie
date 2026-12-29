/*
 *   Copyright 2026 Spicule Ltd
 *   Apache License, Version 2.0.
 */
package bi.saiku.ossie.sql.internal;

import org.apache.calcite.sql.SqlNode;
import org.apache.calcite.sql.dialect.CalciteSqlDialect;
import org.apache.calcite.sql.parser.SqlParseException;
import org.apache.calcite.sql.parser.SqlParser;

/**
 * Text helpers for {@link bi.saiku.ossie.sql.OssieSql2026Rewriter}: parse and unparse with the
 * same parser configuration an {@code OssieEngine} connection uses, and the one lexical pre-pass
 * Calcite's parser needs.
 */
public final class Sql2026Text {

    private static final String DATEDIFF = "DATEDIFF";

    private Sql2026Text() {}

    /** Parse one expression with Calcite's default parser (the engine connection's lexical rules). */
    public static SqlNode parse(String expression) {
        try {
            return SqlParser.create(expression, SqlParser.config()).parseExpression();
        } catch (SqlParseException e) {
            throw new IllegalArgumentException(
                    "Not a parsable OSSIE_SQL_2026 expression: " + expression + " (" + firstLine(e) + ")", e);
        }
    }

    /** Unparse on one line, quoting identifiers so their parsed case is kept. */
    public static String unparse(SqlNode node) {
        return node.toSqlString(c -> c.withDialect(CalciteSqlDialect.DEFAULT)
                        .withClauseStartsLine(false)
                        .withClauseEndsLine(false)
                        .withIndentation(0))
                .getSql()
                .replace('\n', ' ');
    }

    /**
     * {@code DATEDIFF(part, start, end)} writes {@code part} as a bare word, and Calcite's parser
     * rejects {@code month}, {@code day}, {@code year} etc. there because they are keywords. Turn
     * the word into a string literal ({@code DATEDIFF('month', ...)}) so the call parses; the
     * shuttle then expands it. String literals, quoted identifiers and comments ({@code -- ...} to
     * the end of the line, {@code /* ... *}{@code /}) are skipped.
     */
    public static String quoteDateDiffPart(String sql) {
        StringBuilder out = new StringBuilder(sql.length() + 8);
        int i = 0;
        int n = sql.length();
        while (i < n) {
            char c = sql.charAt(i);
            int commentEnd = commentEnd(sql, i);
            if (commentEnd > i) {
                out.append(sql, i, commentEnd);
                i = commentEnd;
            } else if (c == '\'' || c == '"') {
                int end = skipQuoted(sql, i, c);
                out.append(sql, i, end);
                i = end;
            } else if (isIdentStart(c) && isWordBoundary(sql, i)) {
                int end = i;
                while (end < n && isIdentPart(sql.charAt(end))) end++;
                out.append(sql, i, end);
                boolean isDateDiff = sql.substring(i, end).equalsIgnoreCase(DATEDIFF);
                i = isDateDiff ? quotePartAfter(sql, end, out) : end;
            } else {
                out.append(c);
                i++;
            }
        }
        return out.toString();
    }

    /** End (exclusive) of a comment starting at {@code i}, or {@code i} when none starts there. */
    private static int commentEnd(String sql, int i) {
        if (sql.startsWith("--", i)) {
            int nl = sql.indexOf('\n', i);
            return nl < 0 ? sql.length() : nl;
        }
        if (sql.startsWith("/*", i)) {
            int close = sql.indexOf("*/", i + 2);
            return close < 0 ? sql.length() : close + 2;
        }
        return i;
    }

    private static boolean isWordBoundary(String sql, int i) {
        if (i == 0) return true;
        char prev = sql.charAt(i - 1);
        return !isIdentPart(prev) && prev != '.';
    }

    /** At the position after "DATEDIFF": rewrite "( word ," to "('word',"; returns the new index. */
    private static int quotePartAfter(String sql, int from, StringBuilder out) {
        int open = skipSpace(sql, from);
        if (open >= sql.length() || sql.charAt(open) != '(') return from;
        int wordStart = skipSpace(sql, open + 1);
        int wordEnd = wordStart;
        while (wordEnd < sql.length() && Character.isLetter(sql.charAt(wordEnd))) wordEnd++;
        if (wordEnd == wordStart) return from;
        int comma = skipSpace(sql, wordEnd);
        if (comma >= sql.length() || sql.charAt(comma) != ',') return from;
        out.append(sql, from, wordStart)
                .append('\'')
                .append(sql, wordStart, wordEnd)
                .append('\'');
        return wordEnd;
    }

    private static int skipQuoted(String sql, int start, char quote) {
        int i = start + 1;
        while (i < sql.length()) {
            if (sql.charAt(i) == quote) {
                boolean isEscaped = i + 1 < sql.length() && sql.charAt(i + 1) == quote;
                if (!isEscaped) return i + 1;
                i += 2;
            } else {
                i++;
            }
        }
        return sql.length();
    }

    private static int skipSpace(String sql, int i) {
        while (i < sql.length() && Character.isWhitespace(sql.charAt(i))) i++;
        return i;
    }

    private static boolean isIdentStart(char c) {
        return Character.isLetter(c) || c == '_';
    }

    private static boolean isIdentPart(char c) {
        return Character.isLetterOrDigit(c) || c == '_' || c == '$';
    }

    private static String firstLine(Exception e) {
        String m = e.getMessage();
        if (m == null) return e.getClass().getSimpleName();
        int nl = m.indexOf('\n');
        return nl < 0 ? m : m.substring(0, nl);
    }
}
