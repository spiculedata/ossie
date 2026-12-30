/*
 *   Copyright 2026 Spicule Ltd
 *   Apache License, Version 2.0.
 */
package bi.saiku.ossie.sql.internal;

import org.apache.calcite.sql.SqlCall;
import org.apache.calcite.sql.SqlCharStringLiteral;
import org.apache.calcite.sql.SqlKind;
import org.apache.calcite.sql.SqlLiteral;
import org.apache.calcite.sql.SqlNode;
import org.apache.calcite.sql.SqlWriter;
import org.apache.calcite.sql.fun.SqlStdOperatorTable;
import org.apache.calcite.sql.parser.SqlParserPos;

/**
 * Writes a {@code LIKE} that has no {@code ESCAPE} clause as {@code LIKE pattern ESCAPE ''}.
 *
 * <p>Without {@code ESCAPE}, Calcite's {@code LIKE} has no escape character: only {@code %} and
 * {@code _} are special and a backslash in the pattern matches a backslash
 * (core-spec/expression_language.md, "Pattern Matching", lists only the two wildcards). PostgreSQL,
 * H2, and MySQL or MariaDB (unless their sql_mode includes {@code NO_BACKSLASH_ESCAPES}) read a
 * backslash in a pattern as an escape by default, so {@code 'a\_b'} would match {@code a_b} instead
 * of {@code a\_b}. {@code ESCAPE ''} tells them the pattern has no escape character. {@code NOT
 * LIKE} and {@code ILIKE} are written the same way; an explicit {@code ESCAPE} is kept.
 *
 * <p>MariaDB, which uses the MySQL dialect, does not take {@code ESCAPE ''} that way: it still reads a
 * backslash as the escape (and rejects {@code ESCAPE ''} under {@code NO_BACKSLASH_ESCAPES}, where
 * its default escape is still a backslash). The MySQL dialect, for MySQL and MariaDB alike, writes
 * the pattern with {@code !} as its escape and each {@code !} in it doubled ({@link
 * #withBangEscape}), which matches what the pattern means with no escape.
 */
final class LikeEscapeUnparse {

    private LikeEscapeUnparse() {}

    /**
     * Writes {@code call} with {@code ESCAPE ''} when it is a {@code LIKE} without an {@code
     * ESCAPE} clause.
     *
     * @return whether {@code call} was written; when false the caller writes it as usual
     */
    static boolean withNoEscape(SqlWriter writer, SqlCall call, int leftPrec, int rightPrec) {
        if (call.getKind() != SqlKind.LIKE || call.operandCount() != 2) return false;
        call.getOperator()
                .createCall(
                        call.getParserPosition(),
                        call.operand(0),
                        call.operand(1),
                        SqlLiteral.createCharString("", call.getParserPosition()))
                .unparse(writer, leftPrec, rightPrec);
        return true;
    }

    /** The escape character written for MariaDB. */
    static final String BANG = "!";

    /**
     * Writes {@code call} as {@code LIKE pattern' ESCAPE '!'} when it is a {@code LIKE} without an
     * {@code ESCAPE} clause, {@code pattern'} being the pattern with each {@code !} doubled: in the
     * literal itself, or with {@code REPLACE(pattern, '!', '!!')} when it is not a literal.
     *
     * @return whether {@code call} was written; when false the caller writes it as usual
     */
    static boolean withBangEscape(SqlWriter writer, SqlCall call, int leftPrec, int rightPrec) {
        if (call.getKind() != SqlKind.LIKE || call.operandCount() != 2) return false;
        SqlParserPos pos = call.getParserPosition();
        call.getOperator()
                .createCall(
                        pos,
                        call.operand(0),
                        bangsDoubled(call.operand(1), pos),
                        SqlLiteral.createCharString(BANG, pos))
                .unparse(writer, leftPrec, rightPrec);
        return true;
    }

    private static SqlNode bangsDoubled(SqlNode pattern, SqlParserPos pos) {
        if (pattern instanceof SqlCharStringLiteral literal) {
            String text = literal.getValueAs(String.class);
            return SqlLiteral.createCharString(text.replace(BANG, BANG + BANG), pos);
        }
        return SqlStdOperatorTable.REPLACE.createCall(
                pos, pattern, SqlLiteral.createCharString(BANG, pos), SqlLiteral.createCharString(BANG + BANG, pos));
    }
}
