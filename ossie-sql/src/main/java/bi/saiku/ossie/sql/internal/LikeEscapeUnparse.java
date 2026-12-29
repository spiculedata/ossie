/*
 *   Copyright 2026 Spicule Ltd
 *   Apache License, Version 2.0.
 */
package bi.saiku.ossie.sql.internal;

import org.apache.calcite.sql.SqlCall;
import org.apache.calcite.sql.SqlKind;
import org.apache.calcite.sql.SqlLiteral;
import org.apache.calcite.sql.SqlWriter;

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
}
