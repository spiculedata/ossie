/*
 *   Copyright 2026 Spicule Ltd
 *   Apache License, Version 2.0.
 */
package bi.saiku.ossie.sql.internal;

import bi.saiku.ossie.sql.OssieSql2026Rewriter.TargetEngine;
import java.math.BigDecimal;
import java.util.List;
import java.util.Set;
import org.apache.calcite.rel.type.RelDataType;
import org.apache.calcite.rel.type.RelDataTypeFactory;
import org.apache.calcite.rex.RexBuilder;
import org.apache.calcite.rex.RexCall;
import org.apache.calcite.rex.RexNode;
import org.apache.calcite.sql.SqlCall;
import org.apache.calcite.sql.SqlFunction;
import org.apache.calcite.sql.SqlFunctionCategory;
import org.apache.calcite.sql.SqlKind;
import org.apache.calcite.sql.SqlWriter;
import org.apache.calcite.sql.fun.SqlStdOperatorTable;
import org.apache.calcite.sql.type.OperandTypes;
import org.apache.calcite.sql.type.ReturnTypes;
import org.apache.calcite.sql.type.SqlTypeFactoryImpl;
import org.apache.calcite.sql.type.SqlTypeFamily;
import org.apache.calcite.sql.type.SqlTypeName;
import org.apache.calcite.sql.type.SqlTypeUtil;

/**
 * Makes a cast that drops decimal places truncate toward zero, as Calcite does, where the warehouse
 * rounds: {@code CAST(123.456 AS DECIMAL(5, 2))} is 123.45 and {@code CAST(-2.75 AS INTEGER)} is -2
 * in Calcite, 123.46 and -3 on H2, Postgres, MySQL and MariaDB. The cast's operand is truncated to
 * the target's scale first: {@code CAST(TRUNCATE(x, s) AS t)} on MySQL, {@code CAST(TRUNC(x, s) AS
 * t)} on H2, {@code TRUNC(x)} or {@code TRUNC(CAST(x AS NUMERIC), s)} on Postgres. DuckDB gets
 * {@code TRUNC(x)} for an integer target and {@code TRUNC(x * 10^s) * 10^-s} for a DECIMAL one, a
 * string read first into a DECIMAL with nine more places. A string cast to a DECIMAL is truncated through a wide DECIMAL on the other warehouses
 * too; a string cast to an integer type is not, as one with a fraction is invalid. This applies to
 * every such cast, written in the query or added by Calcite (as around a mean). The range checks of
 * {@link DecimalCastGuard} and {@link StringCastGuard} are on the value before truncation, which is
 * in range exactly when the truncated value is.
 */
final class NumericTruncation {

    private static final RexBuilder REX = new RexBuilder(new SqlTypeFactoryImpl(OssieTypeSystem.INSTANCE));

    private static final Set<SqlTypeName> INTEGERS =
            Set.of(SqlTypeName.TINYINT, SqlTypeName.SMALLINT, SqlTypeName.INTEGER, SqlTypeName.BIGINT);

    private static final SqlFunction TRUNCATE = function("TRUNCATE");

    private static final SqlFunction TRUNC = function("TRUNC");

    /** Extra places of the DECIMAL DuckDB reads a DOUBLE or a string into before truncating. */
    private static final int DUCKDB_EXTRA_PLACES = 9;

    private static final int DUCKDB_MAX_PRECISION = 38;

    private NumericTruncation() {}

    /** {@code rex} with its operand truncated, when it is a standard cast that drops places. */
    static RexNode prepare(RexNode rex, TargetEngine engine) {
        if (!(rex instanceof RexCall call) || call.getOperator() != SqlStdOperatorTable.CAST) return rex;
        if (call.getOperands().size() != 1) return rex;
        RexNode value = call.getOperands().get(0);
        RexNode truncated = operand(value, call.getType(), engine);
        return truncated == value ? rex : call.clone(call.getType(), List.of(truncated));
    }

    /** {@code value} truncated to the scale of {@code target}, or {@code value} if it needs no truncation. */
    static RexNode operand(RexNode value, RelDataType target, TargetEngine engine) {
        SqlTypeName to = target.getSqlTypeName();
        boolean integer = INTEGERS.contains(to);
        if (!integer && to != SqlTypeName.DECIMAL) return value;
        int scale = integer ? 0 : target.getScale();
        RelDataType source = value.getType();
        boolean string = SqlTypeFamily.CHARACTER.contains(source);
        boolean approximate = SqlTypeUtil.isApproximateNumeric(source);
        if (string && integer) return value;
        if (!string && !approximate && !(SqlTypeUtil.isExactNumeric(source) && source.getScale() > scale)) {
            return value;
        }
        return switch (engine) {
            case MYSQL -> truncate(TRUNCATE, string ? wide(value, "DECIMAL(65, 30)") : value, scale);
            case H2 -> truncate(TRUNC, string ? wide(value, "DECFLOAT") : value, scale);
            case POSTGRES ->
                scale == 0 && !string ? call(TRUNC, value) : truncate(TRUNC, wide(value, "NUMERIC"), scale);
            case DUCKDB -> duckDb(value, target, integer, string);
            default -> value;
        };
    }

    /**
     * DuckDB: {@code TRUNC(x)} for an integer target, {@code TRUNC(x * 10^s) * 10^-s} for a DECIMAL
     * one, exact for a DECIMAL {@code x}. DuckDB computes a DECIMAL quotient as a DOUBLE, and fails
     * some exact casts to fewer places (DECIMAL(38, 4) 99999999.9900 to DECIMAL(10, 2)), so its own
     * truncation is not relied on.
     */
    private static RexNode duckDb(RexNode value, RelDataType target, boolean integer, boolean string) {
        if (integer || target.getScale() == 0) return call(TRUNC, value);
        int scale = target.getScale();
        RexNode base = value;
        if (string) {
            int wideScale = Math.min(scale + DUCKDB_EXTRA_PLACES, DUCKDB_MAX_PRECISION - integerDigits(target));
            base = wide(value, "DECIMAL(" + DUCKDB_MAX_PRECISION + ", " + wideScale + ")");
        }
        RexNode shifted =
                REX.makeCall(SqlStdOperatorTable.MULTIPLY, base, REX.makeExactLiteral(BigDecimal.TEN.pow(scale)));
        RexNode back = REX.makeExactLiteral(BigDecimal.ONE.movePointLeft(scale));
        return REX.makeCall(SqlStdOperatorTable.MULTIPLY, call(TRUNC, shifted), back);
    }

    private static int integerDigits(RelDataType decimal) {
        return decimal.getPrecision() - decimal.getScale();
    }

    private static RexNode truncate(SqlFunction function, RexNode value, int scale) {
        RexNode places = REX.makeExactLiteral(BigDecimal.valueOf(scale));
        return REX.makeCall(value.getType(), function, List.of(value, places));
    }

    private static RexNode call(SqlFunction function, RexNode value) {
        return REX.makeCall(value.getType(), function, List.of(value));
    }

    /** {@code CAST(value AS sqlType)}, written as is (a wide type Calcite's types do not reach). */
    private static RexNode wide(RexNode value, String sqlType) {
        RelDataTypeFactory types = REX.getTypeFactory();
        RelDataType decimal = types.createTypeWithNullability(
                types.createSqlType(SqlTypeName.DECIMAL, types.getTypeSystem().getMaxPrecision(SqlTypeName.DECIMAL), 0),
                value.getType().isNullable());
        return REX.makeCall(decimal, castAs(sqlType), List.of(value));
    }

    private static SqlFunction function(String name) {
        return new SqlFunction(
                name, SqlKind.OTHER_FUNCTION, ReturnTypes.ARG0, null, OperandTypes.ANY, SqlFunctionCategory.NUMERIC);
    }

    private static SqlFunction castAs(String sqlType) {
        return new SqlFunction(
                "CAST", SqlKind.OTHER_FUNCTION, ReturnTypes.ARG0, null, OperandTypes.ANY, SqlFunctionCategory.NUMERIC) {
            @Override
            public void unparse(SqlWriter writer, SqlCall call, int leftPrec, int rightPrec) {
                SqlWriter.Frame frame = writer.startFunCall("CAST");
                call.operand(0).unparse(writer, 0, 0);
                writer.sep("AS");
                writer.keyword(sqlType);
                writer.endFunCall(frame);
            }
        };
    }
}
