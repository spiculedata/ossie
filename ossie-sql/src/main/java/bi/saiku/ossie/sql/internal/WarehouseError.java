/*
 *   Copyright 2026 Spicule Ltd
 *   Apache License, Version 2.0.
 */
package bi.saiku.ossie.sql.internal;

import bi.saiku.ossie.sql.OssieSql2026Rewriter.TargetEngine;
import org.apache.calcite.rel.type.RelDataType;
import org.apache.calcite.sql.SqlBasicTypeNameSpec;
import org.apache.calcite.sql.SqlCall;
import org.apache.calcite.sql.SqlDataTypeSpec;
import org.apache.calcite.sql.SqlFunction;
import org.apache.calcite.sql.SqlFunctionCategory;
import org.apache.calcite.sql.SqlKind;
import org.apache.calcite.sql.SqlLiteral;
import org.apache.calcite.sql.SqlNode;
import org.apache.calcite.sql.SqlOperator;
import org.apache.calcite.sql.SqlWriter;
import org.apache.calcite.sql.fun.SqlStdOperatorTable;
import org.apache.calcite.sql.parser.SqlParserPos;
import org.apache.calcite.sql.type.OperandTypes;
import org.apache.calcite.sql.type.ReturnTypes;
import org.apache.calcite.sql.type.SqlTypeName;
import org.checkerframework.checker.nullness.qual.Nullable;

/**
 * An expression that makes the warehouse fail the statement, with a message, when it is evaluated:
 * the pushed-down form of an operation whose Calcite (standard SQL) result is an error but which the
 * warehouse would answer with a value.
 *
 * <p>Operands: the message (a character literal) and a value appended to it. The value must be
 * non-NULL wherever the expression is evaluated (NULL would make the message, and the expression,
 * NULL); it also keeps the expression from being constant, so a warehouse that folds constants while
 * planning does not fail a statement whose branch is never taken.
 *
 * <ul>
 *   <li>MySQL has no function that raises an error. {@code (-9223372036854775807 -
 *       CHAR_LENGTH(CONCAT(message, value)))} overflows BIGINT, and MySQL's error quotes the
 *       expression, message included.
 *   <li>DuckDB: {@code error(message || CAST(value AS VARCHAR))}.
 *   <li>H2 and Postgres have no such function either: {@code CAST(message || CAST(value AS VARCHAR)
 *       AS INTEGER)} fails with a conversion error that quotes the message.
 * </ul>
 */
final class WarehouseError {

    private static final SqlParserPos POS = SqlParserPos.ZERO;

    private static final SqlFunction MYSQL = new MySqlError(null);

    /** MySQL's largest DECIMAL precision and scale. */
    private static final int MYSQL_MAX_PRECISION = 65;

    private static final int MYSQL_MAX_SCALE = 30;

    /** The MySQL cast type for an integer or unknown type. */
    private static final String MYSQL_INTEGER = "SIGNED";

    private static final SqlFunction DUCKDB = new ErrorFunction() {
        @Override
        public void unparse(SqlWriter writer, SqlCall call, int leftPrec, int rightPrec) {
            SqlWriter.Frame error = writer.startFunCall("ERROR");
            message(call).unparse(writer, 0, 0);
            writer.endFunCall(error);
        }
    };

    private static final SqlFunction H2 = new ErrorFunction() {
        @Override
        public void unparse(SqlWriter writer, SqlCall call, int leftPrec, int rightPrec) {
            cast(message(call), SqlTypeName.INTEGER).unparse(writer, leftPrec, rightPrec);
        }
    };

    private WarehouseError() {}

    /**
     * The expression that fails on {@code engine} with {@code message} followed by {@code value}.
     *
     * @throws IllegalArgumentException for an engine without one (other warehouses are not
     *     rewritten)
     */
    static SqlCall call(TargetEngine engine, String message, SqlNode value) {
        return function(engine).createCall(POS, SqlLiteral.createCharString(message, POS), value);
    }

    /**
     * SQL text that fails on {@code engine} with {@code message}, for an operator that writes its
     * own SQL ({@code DivisionGuard}), in an expression of type {@code type} (null: unknown).
     * DuckDB: {@code error(message)}. MySQL and MariaDB: {@code ~0 + CHAR_LENGTH(message)} overflows
     * BIGINT UNSIGNED and the error quotes the message; MySQL does not fold it out of a WHERE. It is
     * wrapped in {@code IF(..., NULL, NULL)} and cast to the MySQL type of {@code type} ({@link
     * #mysqlType}, SIGNED for an integer or unknown type): MariaDB types a COALESCE of a number and
     * an untyped NULL as a string.
     */
    static String text(TargetEngine engine, String message, @Nullable RelDataType type) {
        String literal = "'" + message.replace("'", "''") + "'";
        return switch (engine) {
            case MYSQL -> {
                String castType = type == null ? null : mysqlType(type);
                yield "CAST(IF(~0 + CHAR_LENGTH(" + literal + ") > 0, NULL, NULL) AS "
                        + (castType == null ? MYSQL_INTEGER : castType) + ")";
            }
            case DUCKDB -> "error(" + literal + ")";
            default -> throw new IllegalArgumentException("No error expression for " + engine);
        };
    }

    /** Whether {@code operator} is one of the error functions. */
    static boolean isError(SqlOperator operator) {
        return operator instanceof ErrorFunction;
    }

    /**
     * The error function for {@code engine} in an expression of type {@code type}, for a RexCall. On
     * MySQL the error is cast to {@code type} where MySQL would otherwise give a CASE of the value
     * and the error another type: a CASE of a DATE and a BIGINT is a VARCHAR on MySQL and MariaDB.
     */
    static SqlFunction function(TargetEngine engine, RelDataType type) {
        if (engine != TargetEngine.MYSQL) return function(engine);
        String castType = mysqlType(type);
        return castType == null ? MYSQL : new MySqlError(castType);
    }

    /**
     * The MySQL type to cast an error to so that a CASE of a value of Calcite type {@code type} and
     * the error keeps that type, or null where the error's BIGINT does not change it (integers,
     * strings).
     */
    static @Nullable String mysqlType(RelDataType type) {
        return switch (type.getSqlTypeName()) {
            case DATE -> "DATE";
            case TIME -> "TIME" + fraction(type);
            case TIMESTAMP -> "DATETIME" + fraction(type);
            case FLOAT, REAL, DOUBLE -> "DOUBLE";
            case DECIMAL -> {
                int precision = Math.min(type.getPrecision(), MYSQL_MAX_PRECISION);
                int scale = Math.min(Math.min(type.getScale(), MYSQL_MAX_SCALE), precision);
                yield "DECIMAL(" + precision + ", " + scale + ")";
            }
            default -> null;
        };
    }

    private static String fraction(RelDataType type) {
        int precision = type.getPrecision();
        return precision > 0 && precision != RelDataType.PRECISION_NOT_SPECIFIED
                ? "(" + Math.min(precision, 6) + ")"
                : "";
    }

    /** The error function for {@code engine}, for use in a RexCall or a SqlCall. */
    static SqlFunction function(TargetEngine engine) {
        return switch (engine) {
            case MYSQL -> MYSQL;
            case DUCKDB -> DUCKDB;
            case H2, POSTGRES -> H2;
            default -> throw new IllegalArgumentException("No error expression for " + engine);
        };
    }

    /** {@code message || CAST(value AS VARCHAR)}. */
    private static SqlNode message(SqlCall call) {
        return SqlStdOperatorTable.CONCAT.createCall(POS, call.operand(0), cast(call.operand(1), SqlTypeName.VARCHAR));
    }

    private static SqlNode cast(SqlNode value, SqlTypeName type) {
        SqlDataTypeSpec spec = new SqlDataTypeSpec(new SqlBasicTypeNameSpec(type, POS), POS);
        return SqlStdOperatorTable.CAST.createCall(POS, value, spec);
    }

    /** MySQL's error, cast to {@code castType} when that is not null. */
    private static final class MySqlError extends ErrorFunction {
        private final @Nullable String castType;

        MySqlError(@Nullable String castType) {
            this.castType = castType;
        }

        @Override
        public void unparse(SqlWriter writer, SqlCall call, int leftPrec, int rightPrec) {
            SqlWriter.Frame cast = castType == null ? null : writer.startFunCall("CAST");
            SqlWriter.Frame difference = writer.startList("(", ")");
            writer.literal("-9223372036854775807");
            writer.sep("-");
            SqlWriter.Frame length = writer.startFunCall("CHAR_LENGTH");
            SqlWriter.Frame concat = writer.startFunCall("CONCAT");
            call.operand(0).unparse(writer, 0, 0);
            writer.sep(",", true);
            call.operand(1).unparse(writer, 0, 0);
            writer.endFunCall(concat);
            writer.endFunCall(length);
            writer.endList(difference);
            if (cast != null) {
                writer.sep("AS");
                writer.keyword(castType);
                writer.endFunCall(cast);
            }
        }
    }

    /** A function that has no result of its own: it is never evaluated by Calcite, only unparsed. */
    private abstract static class ErrorFunction extends SqlFunction {
        ErrorFunction() {
            super(
                    "OSSIE_WAREHOUSE_ERROR",
                    SqlKind.OTHER_FUNCTION,
                    ReturnTypes.ARG1_NULLABLE,
                    null,
                    OperandTypes.ANY_ANY,
                    SqlFunctionCategory.SYSTEM);
        }

        @Override
        public boolean isDeterministic() {
            return false;
        }
    }
}
