/*
 *   Copyright 2026 Spicule Ltd
 *   Apache License, Version 2.0.
 */
package bi.saiku.ossie.sql.internal;

import bi.saiku.ossie.sql.OssieSql2026Rewriter.TargetEngine;
import org.apache.calcite.sql.SqlCall;
import org.apache.calcite.sql.SqlFunction;
import org.apache.calcite.sql.SqlFunctionCategory;
import org.apache.calcite.sql.SqlKind;
import org.apache.calcite.sql.SqlWriter;
import org.apache.calcite.sql.type.OperandTypes;
import org.apache.calcite.sql.type.ReturnTypes;

/**
 * The warehouse's text of a string read as a value of a warehouse type: {@code CAST(CAST(s AS
 * <type>) AS VARCHAR)}. The warehouse reads each spelling it accepts ({@code
 * A0EEBC99A0EEBC99...}, {@code {a0eebc99-...}} for a Postgres uuid, {@code 0:0:0:0:0:ffff:1.2.3.4}
 * for a MariaDB {@code INET6}) and writes the one text its column's values have; text it does not
 * read as such a value fails, as the warehouse's own comparison of the column with it does.
 *
 * <p>MariaDB reads such text as NULL, with a warning only. There the expression fails when the
 * cast is NULL for a string that is not: {@code (-9223372036854775807 - CHAR_LENGTH(CONCAT(message,
 * s)))} overflows BIGINT, and MariaDB's error quotes the expression, message and string included.
 */
final class WarehouseValueText {

    /** The smallest BIGINT plus one, from which subtracting a positive length overflows. */
    private static final String OVERFLOW_BASE = "-9223372036854775807";

    private WarehouseValueText() {}

    /** The function writing the warehouse's text of a string read as a {@code typeName} on {@code engine}. */
    static SqlFunction function(String typeName, TargetEngine engine) {
        return new SqlFunction(
                "WAREHOUSE_VALUE_TEXT",
                SqlKind.OTHER_FUNCTION,
                ReturnTypes.ARG0,
                null,
                OperandTypes.ANY,
                SqlFunctionCategory.STRING) {
            @Override
            public void unparse(SqlWriter writer, SqlCall call, int leftPrec, int rightPrec) {
                if (engine == TargetEngine.MYSQL) {
                    unparseChecked(writer, call, typeName);
                } else {
                    unparseText(writer, call, typeName, "VARCHAR");
                }
            }
        };
    }

    /** The function reading a string as a {@code typeName}, which fails on text that is not one. */
    static SqlFunction valueFunction(String typeName) {
        return new SqlFunction(
                "WAREHOUSE_VALUE",
                SqlKind.OTHER_FUNCTION,
                ReturnTypes.ARG0,
                null,
                OperandTypes.ANY,
                SqlFunctionCategory.STRING) {
            @Override
            public void unparse(SqlWriter writer, SqlCall call, int leftPrec, int rightPrec) {
                unparseCast(writer, call, typeName);
            }
        };
    }

    /** {@code CAST(CAST(s AS type) AS text)}. */
    private static void unparseText(SqlWriter writer, SqlCall call, String typeName, String text) {
        SqlWriter.Frame outer = writer.startFunCall("CAST");
        unparseCast(writer, call, typeName);
        writer.sep("AS");
        writer.keyword(text);
        writer.endFunCall(outer);
    }

    private static void unparseCast(SqlWriter writer, SqlCall call, String typeName) {
        SqlWriter.Frame inner = writer.startFunCall("CAST");
        call.operand(0).unparse(writer, 0, 0);
        writer.sep("AS");
        writer.keyword(typeName);
        writer.endFunCall(inner);
    }

    /** MariaDB: {@code CASE WHEN CAST(s AS type) IS NULL AND s IS NOT NULL THEN <error> ELSE <text> END}. */
    private static void unparseChecked(SqlWriter writer, SqlCall call, String typeName) {
        SqlWriter.Frame frame = writer.startList("(", ")");
        writer.keyword("CASE WHEN");
        unparseCast(writer, call, typeName);
        writer.keyword("IS NULL AND");
        call.operand(0).unparse(writer, 0, 0);
        writer.keyword("IS NOT NULL THEN");
        SqlWriter.Frame error = writer.startFunCall("CAST");
        SqlWriter.Frame overflow = writer.startList("(", ")");
        writer.literal(OVERFLOW_BASE);
        writer.sep("-");
        SqlWriter.Frame length = writer.startFunCall("CHAR_LENGTH");
        SqlWriter.Frame concat = writer.startFunCall("CONCAT");
        writer.literal("'Invalid " + typeName + " value: '");
        writer.sep(",", true);
        call.operand(0).unparse(writer, 0, 0);
        writer.endFunCall(concat);
        writer.endFunCall(length);
        writer.endList(overflow);
        writer.sep("AS");
        writer.keyword("CHAR");
        writer.endFunCall(error);
        writer.keyword("ELSE");
        unparseText(writer, call, typeName, "CHAR");
        writer.keyword("END");
        writer.endList(frame);
    }
}
