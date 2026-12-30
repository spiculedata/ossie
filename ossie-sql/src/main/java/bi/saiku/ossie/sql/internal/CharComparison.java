/*
 *   Copyright 2026 Spicule Ltd
 *   Apache License, Version 2.0.
 */
package bi.saiku.ossie.sql.internal;

import java.util.ArrayList;
import java.util.EnumSet;
import java.util.List;
import java.util.Set;
import org.apache.calcite.jdbc.JavaTypeFactoryImpl;
import org.apache.calcite.rel.type.RelDataType;
import org.apache.calcite.rel.type.RelDataTypeFactory;
import org.apache.calcite.rex.RexBuilder;
import org.apache.calcite.rex.RexCall;
import org.apache.calcite.rex.RexInputRef;
import org.apache.calcite.rex.RexLiteral;
import org.apache.calcite.rex.RexNode;
import org.apache.calcite.rex.RexUtil;
import org.apache.calcite.sql.SqlFunction;
import org.apache.calcite.sql.SqlFunctionCategory;
import org.apache.calcite.sql.SqlKind;
import org.apache.calcite.sql.fun.SqlStdOperatorTable;
import org.apache.calcite.sql.type.OperandTypes;
import org.apache.calcite.sql.type.ReturnTypes;
import org.apache.calcite.sql.type.SqlTypeName;
import org.checkerframework.checker.nullness.qual.Nullable;

/**
 * Compares a CHAR(n) value with a VARCHAR value, or a CHAR(n) expression with anything, without the
 * CHAR value's trailing pad, on every warehouse: a dimension with a {@code CHAR(5)} key joins a fact
 * with a {@code VARCHAR(5)} key, {@code c = v} holds for {@code c = 'ab'} and {@code v = 'ab'}, and
 * {@code UPPER(c) = 'AB'} holds. Trailing spaces of the VARCHAR value still count, as on Postgres,
 * MySQL and DuckDB.
 *
 * <p>Calcite compares a CHAR column with a VARCHAR value as {@code CAST(c AS VARCHAR(n)) = v}, and
 * for a join it computes that cast below the join, as a column of its own. So the rule is on the
 * conversion: in the dialects' {@code prepareUnparse}, a cast of a CHAR(n) value to a VARCHAR at
 * least n long, written by the query or added by Calcite (a comparison, a CASE with a VARCHAR
 * branch), is written {@code RTRIM(value)}: the value without its pad, as Postgres converts a
 * bpchar to text. {@link CharPadding} padded that cast's operand, so Postgres compared {@code 'ab
 * '}; H2 keeps the pad in such a cast, so the join matched nothing even before. Calcite keeps the
 * pad in this cast, which is what makes its own CHAR-to-VARCHAR comparisons pad-sensitive; a
 * pad-insensitive comparison needs the conversion to drop it, so {@code CAST(c AS VARCHAR(5)) ||
 * '|'} is {@code 'ab|'} here, as on Postgres, MySQL and DuckDB. A cast to a shorter VARCHAR keeps its
 * truncation of the padded value.
 *
 * <p>A comparison of a CHAR(n) expression that is not a plain column ({@code UPPER(c) = 'AB'},
 * {@code c || '' = 'ab'}) compares {@code RTRIM} of each such operand, with CHAR literals written
 * without trailing spaces; a {@code SEARCH} (IN list, range) over one is expanded into comparisons
 * first. A plain CHAR column compared with CHAR literals or another CHAR column is left as is: every
 * warehouse already compares those pad-insensitively. Ordering comparisons ({@code <}, {@code
 * BETWEEN}) compare the trimmed values, which differs from padding the shorter value with spaces
 * only for values with characters that sort below a space. MySQL and DuckDB have no CHAR values
 * (MySQL CHAR columns are exposed as VARCHAR, see {@link WarehouseTable}), so nothing changes there.
 */
final class CharComparison {

    private static final RexBuilder REX = new RexBuilder(new JavaTypeFactoryImpl());

    /** Comparisons whose CHAR operands are compared without their pad. */
    private static final Set<SqlKind> COMPARISONS = EnumSet.of(
            SqlKind.EQUALS,
            SqlKind.NOT_EQUALS,
            SqlKind.LESS_THAN,
            SqlKind.LESS_THAN_OR_EQUAL,
            SqlKind.GREATER_THAN,
            SqlKind.GREATER_THAN_OR_EQUAL,
            SqlKind.IS_DISTINCT_FROM,
            SqlKind.IS_NOT_DISTINCT_FROM);

    /** {@code RTRIM(value)}, which removes trailing spaces on every warehouse. */
    static final SqlFunction RTRIM = new SqlFunction(
            "RTRIM",
            SqlKind.OTHER_FUNCTION,
            ReturnTypes.ARG0_NULLABLE,
            null,
            OperandTypes.STRING,
            SqlFunctionCategory.STRING);

    private CharComparison() {}

    /** {@code rex} as {@code RTRIM} of the CHAR values it converts or compares; else {@code rex}. */
    static RexNode prepare(RexNode rex) {
        if (rex.getClass() != RexCall.class) return rex;
        RexCall call = (RexCall) rex;
        if (call.getKind() == SqlKind.CAST) {
            RexNode value = charValue(call);
            return value == null || value == call ? rex : REX.makeCall(call.getType(), RTRIM, List.of(value));
        }
        if (call.getKind() == SqlKind.SEARCH) {
            return needsTrim(call.getOperands().get(0)) ? RexUtil.expandSearch(REX, null, call) : rex;
        }
        if (!COMPARISONS.contains(call.getKind())) return rex;
        if (call.getOperands().stream().noneMatch(CharComparison::needsTrim)) return rex;
        List<RexNode> operands = new ArrayList<>(call.getOperands().size());
        for (RexNode operand : call.getOperands()) operands.add(trimmed(operand));
        return call.clone(call.getType(), operands);
    }

    /** Whether {@code operand} is a CHAR value that the warehouse may compare with its pad. */
    private static boolean needsTrim(RexNode operand) {
        RexNode value = charValue(operand);
        return value != null && !(value == operand && operand instanceof RexInputRef);
    }

    /**
     * The CHAR(n) value {@code operand} compares: {@code operand} itself if it is a non-literal
     * CHAR(n), {@code x} if it is a cast of a non-literal CHAR(n) {@code x} to a character type at
     * least n long; otherwise null.
     */
    private static @Nullable RexNode charValue(RexNode operand) {
        if (isChar(operand)) return operand;
        if (!(operand instanceof RexCall cast) || cast.getKind() != SqlKind.CAST) return null;
        if (cast.getOperator() != SqlStdOperatorTable.CAST || cast.getOperands().size() != 1) return null;
        RexNode value = cast.getOperands().get(0);
        RelDataType target = cast.getType();
        if (!isChar(value) || target.getSqlTypeName() != SqlTypeName.VARCHAR) return null;
        boolean shortens = target.getPrecision() != RelDataType.PRECISION_NOT_SPECIFIED
                && target.getPrecision() < value.getType().getPrecision();
        return shortens ? null : value;
    }

    private static boolean isChar(RexNode node) {
        RelDataType type = node.getType();
        return !(node instanceof RexLiteral) && type.getSqlTypeName() == SqlTypeName.CHAR && type.getPrecision() > 0;
    }

    private static RexNode trimmed(RexNode operand) {
        RexNode value = charValue(operand);
        if (value != null) {
            RelDataTypeFactory types = REX.getTypeFactory();
            RelDataType varchar = types.createTypeWithNullability(
                    types.createSqlType(SqlTypeName.VARCHAR, value.getType().getPrecision()),
                    value.getType().isNullable());
            return REX.makeCall(varchar, RTRIM, List.of(value));
        }
        if (operand instanceof RexLiteral literal && literal.getType().getSqlTypeName() == SqlTypeName.CHAR) {
            String text = literal.getValueAs(String.class);
            return text == null ? operand : REX.makeLiteral(text.replaceAll(" +$", ""));
        }
        return operand;
    }
}
