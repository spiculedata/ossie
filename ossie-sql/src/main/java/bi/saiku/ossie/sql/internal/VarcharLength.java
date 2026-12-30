/*
 *   Copyright 2026 Spicule Ltd
 *   Apache License, Version 2.0.
 */
package bi.saiku.ossie.sql.internal;

import bi.saiku.ossie.sql.OssieSql2026Rewriter.TargetEngine;
import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;
import org.apache.calcite.jdbc.JavaTypeFactoryImpl;
import org.apache.calcite.rel.type.RelDataType;
import org.apache.calcite.rel.type.RelDataTypeFactory;
import org.apache.calcite.rex.RexBuilder;
import org.apache.calcite.rex.RexCall;
import org.apache.calcite.rex.RexNode;
import org.apache.calcite.sql.fun.SqlStdOperatorTable;
import org.apache.calcite.sql.type.SqlTypeName;
import org.apache.calcite.sql.type.SqlTypeUtil;
import org.checkerframework.checker.nullness.qual.Nullable;

/**
 * A cast of a character string to a shorter {@code VARCHAR(n)} or {@code CHAR(n)} keeps the first n
 * characters, as in Calcite and standard SQL ({@code CAST('abcd' AS VARCHAR(2))} is {@code 'ab'}).
 *
 * <ul>
 *   <li>DuckDB ignores VARCHAR lengths, so the cast returned the whole string.
 *   <li>On H2 and MySQL, Calcite drops a cast of a character value that is compared with another
 *       value ({@code CAST(s AS VARCHAR(3)) = 'abc'} is written {@code s = 'abc'}), as those
 *       warehouses convert types implicitly; the comparison then saw the whole string.
 * </ul>
 *
 * <p>In the dialects' {@code prepareUnparse}, where types are known, such a cast, and such a cast
 * that is an operand of the expression being prepared (before Calcite would drop it), becomes
 * {@code SUBSTRING(s FROM 1 FOR n)}, of type {@code VARCHAR(n)}; for {@code CHAR(n)} on H2 and MySQL
 * it is cast to {@code CHAR(n)} too. A cast to {@code CHAR(n)} on DuckDB is written with {@code
 * RPAD}, which truncates ({@link CharPadding}). A cast to a type at least as long as the value's is
 * left alone; DuckDB columns are typed with the longest length ({@link WarehouseTable}), as DuckDB
 * keeps longer strings than a declared length. On DuckDB a cast of a number, date or other
 * non-character value to {@code VARCHAR(n)} is written {@code SUBSTRING(CAST(x AS VARCHAR) FROM 1 FOR
 * n)} too ({@code CAST(-1 AS VARCHAR(1))} is {@code '-'}). Comparisons, IN lists and LIKE of the column itself have
 * no cast and still compare the whole value.
 */
final class VarcharLength {

    private static final RexBuilder REX = new RexBuilder(new JavaTypeFactoryImpl());

    private VarcharLength() {}

    /** {@code rex} with its truncating string casts, and those among its operands, as substrings. */
    static RexNode prepare(RexNode rex, TargetEngine engine) {
        if (!(rex instanceof RexCall call) || !applies(engine)) return rex;
        RexNode self = truncated(call, engine);
        if (self != null) return self;
        if (rex.getClass() != RexCall.class) return rex;
        List<RexNode> operands = new ArrayList<>(call.getOperands().size());
        boolean changed = false;
        for (RexNode operand : call.getOperands()) {
            RexNode truncated = operand instanceof RexCall c ? truncated(c, engine) : null;
            operands.add(truncated == null ? operand : truncated);
            changed |= truncated != null;
        }
        return changed ? call.clone(call.getType(), operands) : rex;
    }

    private static boolean applies(TargetEngine engine) {
        return engine == TargetEngine.DUCKDB || engine == TargetEngine.H2 || engine == TargetEngine.MYSQL;
    }

    /** {@code call} as a substring if it is a cast that shortens a character string, else null. */
    private static @Nullable RexNode truncated(RexCall call, TargetEngine engine) {
        if (call.getOperator() != SqlStdOperatorTable.CAST || call.getOperands().size() != 1) return null;
        RexNode value = call.getOperands().get(0);
        RelDataType target = call.getType();
        SqlTypeName name = target.getSqlTypeName();
        if (name != SqlTypeName.VARCHAR && name != SqlTypeName.CHAR) return null;
        if (!SqlTypeUtil.isCharacter(value.getType())) return duckDbTextOf(call, engine);
        if (name == SqlTypeName.CHAR && engine == TargetEngine.DUCKDB) return null;
        int length = target.getPrecision();
        if (length == RelDataType.PRECISION_NOT_SPECIFIED || !isLongerThan(value.getType(), length)) return null;
        RexNode substring = REX.makeCall(
                varchar(target, length),
                SqlStdOperatorTable.SUBSTRING,
                List.of(value, REX.makeExactLiteral(BigDecimal.ONE), REX.makeExactLiteral(BigDecimal.valueOf(length))));
        return name == SqlTypeName.VARCHAR ? substring : REX.makeAbstractCast(target, substring, false);
    }

    /**
     * {@code CAST(x AS VARCHAR(n))} of a non-character {@code x} as {@code SUBSTRING(CAST(x AS VARCHAR)
     * FROM 1 FOR n)} on DuckDB, which ignores the length ({@code CAST(-1 AS VARCHAR(1))} is {@code
     * '-'}); null elsewhere and for other casts. DuckDB's CAST to CHAR(n) is written with {@code RPAD}
     * ({@link CharPadding}), which truncates.
     */
    private static @Nullable RexNode duckDbTextOf(RexCall call, TargetEngine engine) {
        RelDataType target = call.getType();
        int length = target.getPrecision();
        if (engine != TargetEngine.DUCKDB || target.getSqlTypeName() != SqlTypeName.VARCHAR) return null;
        if (length == RelDataType.PRECISION_NOT_SPECIFIED) return null;
        RelDataTypeFactory types = REX.getTypeFactory();
        RelDataType text =
                types.createTypeWithNullability(types.createSqlType(SqlTypeName.VARCHAR), target.isNullable());
        RexNode value = REX.makeAbstractCast(text, call.getOperands().get(0), false);
        return REX.makeCall(
                varchar(target, length),
                SqlStdOperatorTable.SUBSTRING,
                List.of(value, REX.makeExactLiteral(BigDecimal.ONE), REX.makeExactLiteral(BigDecimal.valueOf(length))));
    }

    private static boolean isLongerThan(RelDataType type, int length) {
        return type.getPrecision() == RelDataType.PRECISION_NOT_SPECIFIED || type.getPrecision() > length;
    }

    /** {@code VARCHAR(length)} of the character set, collation and nullability of {@code type}. */
    private static RelDataType varchar(RelDataType type, int length) {
        RelDataTypeFactory types = REX.getTypeFactory();
        RelDataType varchar = types.createSqlType(SqlTypeName.VARCHAR, length);
        if (type.getCharset() != null && type.getCollation() != null) {
            varchar = types.createTypeWithCharsetAndCollation(varchar, type.getCharset(), type.getCollation());
        }
        return types.createTypeWithNullability(varchar, type.isNullable());
    }
}
