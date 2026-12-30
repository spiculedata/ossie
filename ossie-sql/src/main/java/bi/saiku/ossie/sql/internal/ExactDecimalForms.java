/*
 *   Copyright 2026 Spicule Ltd
 *   Apache License, Version 2.0.
 */
package bi.saiku.ossie.sql.internal;

import java.math.BigDecimal;
import java.math.RoundingMode;
import org.apache.calcite.rel.type.RelDataType;
import org.apache.calcite.rex.RexBuilder;
import org.apache.calcite.rex.RexCall;
import org.apache.calcite.rex.RexNode;
import org.apache.calcite.sql.SqlKind;
import org.apache.calcite.sql.SqlOperator;
import org.apache.calcite.sql.fun.SqlStdOperatorTable;
import org.apache.calcite.sql.type.SqlTypeName;

/**
 * Exact forms of {@code a kind x}, where Calcite would compare in a DECIMAL type {@code T} that
 * holds every value of {@code a} but would drop decimal places of {@code x}.
 *
 * <p>For a literal {@code x}, the bound at {@code T}'s scale: {@code a < 1.5} is {@code a <= 1}. For
 * any other {@code x} with {@code T} of scale 0 (a {@code DECIMAL(38, 0)} or BIGINT {@code a}), its
 * whole-number neighbours: {@code a > x} is {@code a > FLOOR(x)}, {@code a >= x} is {@code a >=
 * CEIL(x)}, {@code a < x} is {@code a < CEIL(x)}, {@code a <= x} is {@code a <= FLOOR(x)}, and
 * {@code a = x} is {@code a = FLOOR(x)} where {@code x} is whole and never true otherwise, NULL
 * where either side is NULL as before. {@code FLOOR(x)} and {@code CEIL(x)} keep {@code x}'s
 * integer digits, so their cast to {@code T} drops nothing.
 */
final class ExactDecimalForms {

    private ExactDecimalForms() {}

    /**
     * Whether {@code node} is a CAST to a DECIMAL of the type system's full precision with fewer
     * decimal places than its DECIMAL operand, as Calcite writes for a common type that does not
     * fit.
     */
    static boolean narrows(RexBuilder rexBuilder, RexNode node) {
        if (node.getKind() != SqlKind.CAST || !(node instanceof RexCall cast)) return false;
        RelDataType target = cast.getType();
        RelDataType source = cast.getOperands().get(0).getType();
        int max = rexBuilder.getTypeFactory().getTypeSystem().getMaxPrecision(SqlTypeName.DECIMAL);
        return target.getSqlTypeName() == SqlTypeName.DECIMAL
                && source.getSqlTypeName() == SqlTypeName.DECIMAL
                && target.getPrecision() == max
                && source.getScale() > target.getScale();
    }

    /** The operand of a narrowing cast. */
    static RexNode operand(RexNode cast) {
        return ((RexCall) cast).getOperands().get(0);
    }

    /** {@code CAST(FLOOR(x) AS type)} (or CEIL): {@code x} rounded to a whole number, exactly. */
    static RexNode whole(RexBuilder rexBuilder, RexNode x, RelDataType type, boolean up) {
        SqlOperator round = up ? SqlStdOperatorTable.CEIL : SqlStdOperatorTable.FLOOR;
        RexNode rounded = rexBuilder.makeCall(round, x);
        RelDataType target = rexBuilder
                .getTypeFactory()
                .createTypeWithNullability(type, x.getType().isNullable());
        return rexBuilder.makeCast(target, rounded, true, false);
    }

    /** Whether {@code kind} is one of {@code <}, {@code <=}, {@code >}, {@code >=}. */
    static boolean isOrdering(SqlKind kind) {
        return kind == SqlKind.LESS_THAN
                || kind == SqlKind.LESS_THAN_OR_EQUAL
                || kind == SqlKind.GREATER_THAN
                || kind == SqlKind.GREATER_THAN_OR_EQUAL;
    }

    /** Which neighbour stands for {@code x} in {@code a kind x}: CEIL for {@code >=} and {@code <}. */
    static boolean roundsUp(SqlKind kind) {
        return kind == SqlKind.GREATER_THAN_OR_EQUAL || kind == SqlKind.LESS_THAN;
    }

    /** {@code a kind x} exactly, for a scale-0 comparison {@code type}; {@code kind} has a at left. */
    static RexNode column(RexBuilder rexBuilder, SqlKind kind, RexNode a, RexNode x, RelDataType type) {
        RexNode floor = whole(rexBuilder, x, type, false);
        RexNode fraction = rexBuilder.makeCall(
                SqlStdOperatorTable.NOT_EQUALS, x, rexBuilder.makeCall(SqlStdOperatorTable.FLOOR, x));
        switch (kind) {
            case EQUALS:
                return rexBuilder.makeCall(
                        SqlStdOperatorTable.CASE, fraction, never(rexBuilder, a), compare(rexBuilder, kind, a, floor));
            case NOT_EQUALS:
                return rexBuilder.makeCall(
                        SqlStdOperatorTable.CASE, fraction, always(rexBuilder, a), compare(rexBuilder, kind, a, floor));
            case IS_NOT_DISTINCT_FROM:
                return rexBuilder.makeCall(
                        SqlStdOperatorTable.CASE,
                        fraction,
                        rexBuilder.makeLiteral(false),
                        compare(rexBuilder, kind, a, floor));
            case IS_DISTINCT_FROM:
                return rexBuilder.makeCall(
                        SqlStdOperatorTable.CASE,
                        fraction,
                        rexBuilder.makeLiteral(true),
                        compare(rexBuilder, kind, a, floor));
            default:
                return compare(rexBuilder, kind, a, whole(rexBuilder, x, type, roundsUp(kind)));
        }
    }

    /** {@code a kind value} exactly, for {@code a} whose values all lie on {@code type}'s scale. */
    static RexNode literal(RexBuilder rexBuilder, SqlKind kind, RexNode a, BigDecimal value, RelDataType type) {
        int scale = type.getScale();
        RelDataType boundType = rexBuilder.getTypeFactory().createTypeWithNullability(type, false);
        if (value.stripTrailingZeros().scale() <= scale) {
            return compare(rexBuilder, kind, a, rexBuilder.makeExactLiteral(value.setScale(scale), boundType));
        }
        switch (kind) {
            case EQUALS:
                return never(rexBuilder, a);
            case NOT_EQUALS:
                return always(rexBuilder, a);
            case IS_NOT_DISTINCT_FROM:
                return rexBuilder.makeLiteral(false);
            case IS_DISTINCT_FROM:
                return rexBuilder.makeLiteral(true);
            default:
                break;
        }
        // off the scale: a < v is a <= FLOOR(v), a > v is a >= CEIL(v)
        boolean below = kind == SqlKind.LESS_THAN || kind == SqlKind.LESS_THAN_OR_EQUAL;
        BigDecimal bound = value.setScale(scale, below ? RoundingMode.FLOOR : RoundingMode.CEILING);
        if (bound.precision() - bound.scale() > type.getPrecision() - scale) {
            // beyond every value of the type
            return below == (bound.signum() > 0) ? always(rexBuilder, a) : never(rexBuilder, a);
        }
        return compare(
                rexBuilder,
                below ? SqlKind.LESS_THAN_OR_EQUAL : SqlKind.GREATER_THAN_OR_EQUAL,
                a,
                rexBuilder.makeExactLiteral(bound, boundType));
    }

    private static RexNode compare(RexBuilder rexBuilder, SqlKind kind, RexNode a, RexNode b) {
        SqlOperator op =
                switch (kind) {
                    case EQUALS -> SqlStdOperatorTable.EQUALS;
                    case NOT_EQUALS -> SqlStdOperatorTable.NOT_EQUALS;
                    case LESS_THAN -> SqlStdOperatorTable.LESS_THAN;
                    case LESS_THAN_OR_EQUAL -> SqlStdOperatorTable.LESS_THAN_OR_EQUAL;
                    case GREATER_THAN -> SqlStdOperatorTable.GREATER_THAN;
                    case GREATER_THAN_OR_EQUAL -> SqlStdOperatorTable.GREATER_THAN_OR_EQUAL;
                    case IS_DISTINCT_FROM -> SqlStdOperatorTable.IS_DISTINCT_FROM;
                    case IS_NOT_DISTINCT_FROM -> SqlStdOperatorTable.IS_NOT_DISTINCT_FROM;
                    default -> throw new IllegalArgumentException(kind.toString());
                };
        return rexBuilder.makeCall(op, a, b);
    }

    /** NULL for a NULL {@code a}, otherwise FALSE. */
    private static RexNode never(RexBuilder rexBuilder, RexNode a) {
        return rexBuilder.makeCall(
                SqlStdOperatorTable.AND, rexBuilder.makeCall(SqlStdOperatorTable.IS_NULL, a), unknown(rexBuilder));
    }

    /** NULL for a NULL {@code a}, otherwise TRUE. */
    private static RexNode always(RexBuilder rexBuilder, RexNode a) {
        return rexBuilder.makeCall(
                SqlStdOperatorTable.OR, rexBuilder.makeCall(SqlStdOperatorTable.IS_NOT_NULL, a), unknown(rexBuilder));
    }

    private static RexNode unknown(RexBuilder rexBuilder) {
        return rexBuilder.makeNullLiteral(rexBuilder.getTypeFactory().createSqlType(SqlTypeName.BOOLEAN));
    }
}
