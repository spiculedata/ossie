/*
 *   Copyright 2026 Spicule Ltd
 *   Apache License, Version 2.0.
 */
package bi.saiku.ossie.sql.internal;

import java.util.regex.Pattern;
import java.util.regex.PatternSyntaxException;
import org.apache.calcite.sql.SqlCall;
import org.apache.calcite.sql.SqlCharStringLiteral;
import org.apache.calcite.sql.SqlFunction;
import org.apache.calcite.sql.SqlFunctionCategory;
import org.apache.calcite.sql.SqlKind;
import org.apache.calcite.sql.SqlLiteral;
import org.apache.calcite.sql.SqlNode;
import org.apache.calcite.sql.SqlOperator;
import org.apache.calcite.sql.SqlWriter;
import org.apache.calcite.sql.fun.SqlLikeOperator;
import org.apache.calcite.sql.fun.SqlStdOperatorTable;
import org.apache.calcite.sql.parser.SqlParserPos;
import org.apache.calcite.sql.type.OperandTypes;
import org.apache.calcite.sql.type.ReturnTypes;
import org.checkerframework.checker.nullness.qual.Nullable;

/**
 * {@code SIMILAR TO} written as a regular expression match with Calcite's meaning.
 *
 * <p>In Calcite a pattern has no escape character unless {@code ESCAPE} names one, so a backslash
 * is an ordinary character; {@code %} is any string, {@code _} and {@code .} any character but a line
 * terminator, and {@code | * + ? ( ) [ ] { } ^} work as in a regular expression. Postgres reads a
 * backslash in a {@code SIMILAR TO} pattern as an escape and {@code .} as an ordinary character;
 * DuckDB reads the pattern as a regular expression. So a pattern that is a literal is translated
 * here to a regular expression with Calcite's meaning, matched with {@code ~ '^(?:...)$'} on
 * Postgres and {@code regexp_full_match} on DuckDB. A pattern that is not a literal, or one using a
 * construct whose meaning could differ ({@code [:class:]}, a backslash or {@code &} in brackets,
 * {@code (?}), fails with an error instead of being pushed down with another meaning.
 */
final class SimilarToUnparse {

    /** The regular expression dialect a pattern is written in. */
    enum Flavor {
        /** Postgres advanced regular expressions; {@code .} matches a newline. */
        POSTGRES(".*", "[^\\n\\r\\u0085\\u2028\\u2029]"),
        /** RE2 (DuckDB); {@code .} does not match a newline. */
        RE2("(?s:.*)", "[^\\n\\r\\x{85}\\x{2028}\\x{2029}]");

        final String anyString;
        final String anyCharacter;

        Flavor(String anyString, String anyCharacter) {
            this.anyString = anyString;
            this.anyCharacter = anyCharacter;
        }
    }

    /** Characters an escape character may precede in Calcite (besides itself). */
    private static final String SPECIALS = "[]()|^-+*_%?{}";

    /** Characters Calcite rejects inside brackets ("Invalid regular expression"). */
    private static final String CALCITE_INVALID_IN_CLASS = "|*%_()+?{}";

    /** Characters written as themselves, as in Calcite's translation to a Java pattern. */
    private static final String REGEX_OPERATORS = "()|*+?{}^";

    private static final SqlFunction REGEXP_FULL_MATCH = new SqlFunction(
            "REGEXP_FULL_MATCH",
            SqlKind.OTHER_FUNCTION,
            ReturnTypes.BOOLEAN_NULLABLE,
            null,
            OperandTypes.STRING_STRING,
            SqlFunctionCategory.STRING);

    private SimilarToUnparse() {}

    /**
     * Writes {@code call} as a regular expression match when it is a {@code SIMILAR TO}.
     *
     * @return whether {@code call} was written; when false the caller writes it as usual
     * @throws UnsupportedOperationException if the pattern cannot be written with Calcite's meaning
     */
    static boolean unparse(SqlWriter writer, SqlCall call, int leftPrec, int rightPrec, Flavor flavor) {
        if (call.getKind() != SqlKind.SIMILAR || !(call.getOperator() instanceof SqlLikeOperator op)) return false;
        String pattern = literal(call.operand(1), "pattern");
        @Nullable String escape = call.operandCount() > 2 ? literal(call.operand(2), "escape") : null;
        if (escape != null && escape.length() != 1)
            throw unsupported("SIMILAR TO with an escape that is not a single character", escape);
        String regex = regex(pattern, escape == null ? null : escape.charAt(0), flavor);
        SqlParserPos pos = call.getParserPosition();
        SqlCall match;
        if (flavor == Flavor.POSTGRES) {
            SqlOperator tilde = op.isNegated()
                    ? SqlStdOperatorTable.NEGATED_POSIX_REGEX_CASE_SENSITIVE
                    : SqlStdOperatorTable.POSIX_REGEX_CASE_SENSITIVE;
            match = tilde.createCall(pos, call.operand(0), SqlLiteral.createCharString("^(?:" + regex + ")$", pos));
        } else {
            match = REGEXP_FULL_MATCH.createCall(pos, call.operand(0), SqlLiteral.createCharString(regex, pos));
            if (op.isNegated()) match = SqlStdOperatorTable.NOT.createCall(pos, match);
        }
        match.unparse(writer, leftPrec, rightPrec);
        return true;
    }

    /**
     * The regular expression in {@code flavor} that a whole string matches when it is {@code
     * SIMILAR TO pattern} in Calcite.
     */
    static String regex(String pattern, @Nullable Character escape, Flavor flavor) {
        if (escape != null && SPECIALS.indexOf(escape) >= 0)
            throw unsupported("SIMILAR TO with this escape character", String.valueOf(escape));
        StringBuilder out = new StringBuilder(pattern.length() * 2);
        for (int i = 0; i < pattern.length(); i++) {
            char c = pattern.charAt(i);
            if (escape != null && c == escape) {
                if (i + 1 == pattern.length()) throw invalid(pattern);
                char next = pattern.charAt(++i);
                if (next == escape) out.append(literal(next));
                else if (SPECIALS.indexOf(next) >= 0) out.append(literal(next));
                else throw invalid(pattern);
            } else if (c == '[') {
                i = characterClass(pattern, i, escape, out);
            } else {
                if (c == '(' && i + 1 < pattern.length() && pattern.charAt(i + 1) == '?')
                    throw unsupported("SIMILAR TO with (?", pattern);
                out.append(token(c, pattern, flavor));
            }
        }
        String regex = out.toString();
        checkCompiles(regex, pattern);
        return regex;
    }

    private static String token(char c, String pattern, Flavor flavor) {
        if (c == '%') return flavor.anyString;
        if (c == '_' || c == '.') return flavor.anyCharacter;
        if (c == ']' || c == '\u0000') throw invalid(pattern);
        if (REGEX_OPERATORS.indexOf(c) >= 0) return String.valueOf(c);
        return literal(c);
    }

    /** Copies the class starting at {@code start}; returns the index of its closing bracket. */
    private static int characterClass(String pattern, int start, @Nullable Character escape, StringBuilder out) {
        int end = pattern.indexOf(']', start + 1);
        if (end < 0) throw invalid(pattern);
        String body = pattern.substring(start + 1, end);
        for (char c : body.toCharArray()) {
            if (CALCITE_INVALID_IN_CLASS.indexOf(c) >= 0) throw invalid(pattern);
            if (c == '[' || c == '\\' || c == ':' || c == '&' || (escape != null && c == escape))
                throw unsupported("SIMILAR TO with this character class", pattern);
        }
        out.append('[').append(body).append(']');
        return end;
    }

    /** {@code c} as an ordinary character in either flavor. */
    private static String literal(char c) {
        return "\\.+*?()|[]{}^$-".indexOf(c) >= 0 ? "\\" + c : String.valueOf(c);
    }

    /** Fails, as Calcite does, when the translation is not a valid pattern (for example {@code a{}). */
    private static void checkCompiles(String regex, String pattern) {
        try {
            Pattern.compile(regex);
        } catch (PatternSyntaxException e) {
            throw invalid(pattern);
        }
    }

    private static String literal(SqlNode node, String what) {
        if (node instanceof SqlCharStringLiteral literal) return literal.getValueAs(String.class);
        throw unsupported("SIMILAR TO with a " + what + " that is not a literal", node.toString());
    }

    private static UnsupportedOperationException invalid(String pattern) {
        return new UnsupportedOperationException("Invalid SIMILAR TO pattern '" + pattern + "'");
    }

    private static UnsupportedOperationException unsupported(String what, String text) {
        return new UnsupportedOperationException(what + " cannot be pushed down to this warehouse: " + text);
    }
}
