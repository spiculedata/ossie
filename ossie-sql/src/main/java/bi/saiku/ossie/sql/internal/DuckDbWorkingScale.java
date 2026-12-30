/*
 *   Copyright 2026 Spicule Ltd
 *   Apache License, Version 2.0.
 */
package bi.saiku.ossie.sql.internal;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import org.apache.calcite.rel.type.RelDataType;
import org.apache.calcite.rel.type.RelDataTypeFactory;
import org.apache.calcite.rex.RexBuilder;
import org.apache.calcite.rex.RexCall;
import org.apache.calcite.rex.RexNode;
import org.apache.calcite.rex.RexOver;
import org.apache.calcite.rex.RexWindow;
import org.apache.calcite.sql.SqlKind;
import org.apache.calcite.sql.SqlOperator;
import org.apache.calcite.sql.fun.SqlStdOperatorTable;
import org.apache.calcite.sql.type.SqlTypeFactoryImpl;
import org.apache.calcite.sql.type.SqlTypeName;
import org.apache.calcite.sql.type.SqlTypeUtil;

/**
 * Where DuckDB's exact DECIMAL quotients ({@link NumericUnparse#duckDbExactQuotient}) are rounded.
 * Postgres, MySQL and H2 keep more places in a quotient than the scale Calcite types it with (6 or
 * more), and Calcite's own quotient has 16 significant digits; rounding each DuckDB quotient at
 * Calcite's scale, and again where the result is cast, gave other last digits: {@code AVG(d / 3)}
 * 0.2777780000000 where the others give 0.2777777777778, {@code VAR_SAMP} of 1, -1, 2.5 3.083334
 * (3.083333), {@code STDDEV_POP} of 1e-6, -1e-6, 2e-6 0 (0.000001). Before the dialect writes an
 * expression:
 *
 * <ul>
 *   <li>A quotient under a cast to a DECIMAL is worked out at the cast's scale, so it is rounded
 *       once ({@code AVG}, whose sum Calcite casts to the mean's type), unless the cast drops places:
 *       it then truncates the quotient ({@link NumericTruncation}), which keeps its places as below.
 *   <li>A product of quotients is one quotient ({@link QuotientProducts}).
 *   <li>A quotient read only as a DOUBLE ({@code POWER}, so the variance in {@code STDDEV_*}) is a
 *       DOUBLE quotient of its exact operands, whatever its scale.
 *   <li>Any other quotient keeps {@value #WORKING_SCALE} places, or its own scale if more, as far as
 *       its operands' declared types leave room in DuckDB's 38-digit DECIMAL: it is written as it is
 *       computed, as on the other warehouses. Sums, differences, {@code CASE}, {@code COALESCE} and
 *       windowed {@code SUM}, {@code MIN} and {@code MAX} over it carry the wider type up; any other
 *       expression reads it cast back to Calcite's type, which rounds once ({@link RoundingCast}). Where a wider value is read in another expression than
 *       the one that computes it (an {@code AVG} of a quotient, whose sum is divided above the
 *       aggregate), its places are read from the SQL written for it ({@link NumericUnparse}).
 *   <li>Calcite's variance, {@code (S2 - S1 * S1 / C) / D} (in a {@code CASE} that turns a negative
 *       difference into 0), is written with one division ({@link VarianceFold}), so the inner
 *       quotient, whose operands' types leave it no room for more places, is not rounded at all.
 * </ul>
 */
final class DuckDbWorkingScale {

    /** Most decimal places a quotient keeps, when its operands leave room for them. */
    static final int WORKING_SCALE = 18;

    private static final int MAX_PRECISION = 38;

    /** Calcite's default DECIMAL precision limit. */
    private static final int CALCITE_DEFAULT_PRECISION = 19;

    /** Calls whose DECIMAL result has the most places of any operand, in DuckDB as in Calcite. */
    private static final Set<SqlKind> CARRIERS =
            Set.of(SqlKind.PLUS, SqlKind.MINUS, SqlKind.MINUS_PREFIX, SqlKind.CASE, SqlKind.COALESCE);

    /** Window aggregates whose DECIMAL result has the places of their operand. */
    private static final Set<SqlKind> WINDOW_CARRIERS = Set.of(SqlKind.SUM, SqlKind.SUM0, SqlKind.MIN, SqlKind.MAX);

    private static final RelDataTypeFactory TYPES = new SqlTypeFactoryImpl(OssieTypeSystem.INSTANCE);

    static final RexBuilder REX = new RexBuilder(TYPES);

    private DuckDbWorkingScale() {}

    /** {@code rex} with its quotients rounded once, as above. */
    static RexNode widen(RexNode rex) {
        RexNode visited = visit(rex, false);
        return visited instanceof RexCall call && isPlainQuotient(call) ? working(null, call, false) : visited;
    }

    /**
     * {@code rex} with its quotients' places chosen; {@code approximate} when its value is read only
     * as a DOUBLE ({@code POWER}, through {@code CASE} and {@code COALESCE}).
     */
    private static RexNode visit(RexNode rex, boolean approximate) {
        if (!(rex instanceof RexCall original)) return rex;
        RexCall call = original;
        if (call.getKind() == SqlKind.TIMES && isDecimal(call.getType())) {
            RexCall folded = QuotientProducts.fold(call);
            if (folded != null) call = folded;
        }
        if (isPlainQuotient(call)) {
            RexCall folded = VarianceFold.fold(call);
            if (folded != null) call = folded;
        }
        List<RexNode> operands = new ArrayList<>();
        boolean changed = call != original;
        for (int k = 0; k < call.getOperands().size(); k++) {
            RexNode operand = call.getOperands().get(k);
            boolean readAsDouble = readsAsDouble(call, k, approximate);
            RexNode visited = visit(operand, readAsDouble);
            RexNode working =
                    visited instanceof RexCall q && isPlainQuotient(q) ? working(call, q, readAsDouble) : visited;
            changed |= working != operand;
            operands.add(working);
        }
        if (!changed) return rex;
        if (isDecimal(call.getType()) && isCarrier(call)) return carried(call, operands);
        List<RexNode> typed = new ArrayList<>();
        for (int k = 0; k < operands.size(); k++) {
            RexNode declared = call.getOperands().get(k);
            RexNode operand = operands.get(k);
            boolean asIs = readsWide(call) || operand.getType().equals(declared.getType());
            typed.add(asIs ? operand : new RoundingCast(declared.getType(), operand));
        }
        if (addsNoLoss(call)
                && isDecimal(typed.get(0).getType())
                && typed.get(0).getType().getScale() > call.getType().getScale()) {
            return new RoundingCast(call.getType(), typed.get(0));
        }
        return copy(call, call.getType(), typed);
    }

    /** Whether operand {@code k} of {@code call} is read only as a DOUBLE. */
    private static boolean readsAsDouble(RexCall call, int k, boolean approximate) {
        if (call.getOperator() == SqlStdOperatorTable.POWER) return k == 0;
        if (call.getKind() == SqlKind.COALESCE) return approximate;
        if (call.getKind() == SqlKind.CASE) {
            int last = call.getOperands().size() - 1;
            return approximate && (k == last || k % 2 == 1);
        }
        return false;
    }

    private static boolean isCarrier(RexCall call) {
        return call instanceof RexOver over
                ? WINDOW_CARRIERS.contains(over.getAggOperator().getKind())
                : CARRIERS.contains(call.getKind());
    }

    /** A carrier over {@code operands}, typed with the most places of any operand. */
    private static RexNode carried(RexCall call, List<RexNode> operands) {
        int scale = call.getType().getScale();
        for (RexNode operand : operands) {
            if (isDecimal(operand.getType()))
                scale = Math.max(scale, operand.getType().getScale());
        }
        RelDataType type = scale > call.getType().getScale()
                ? decimal(scale, call.getType().isNullable())
                : call.getType();
        return copy(call, type, operands);
    }

    /** Whether {@code call} reads an operand with more places than Calcite gave it as it is. */
    private static boolean readsWide(RexCall call) {
        return call.getKind() == SqlKind.CAST
                || call.getKind() == SqlKind.DIVIDE
                || call.getKind() == SqlKind.IS_NULL
                || call.getKind() == SqlKind.IS_NOT_NULL
                || call.getOperator() == SqlStdOperatorTable.POWER
                || SqlKind.COMPARISON.contains(call.getKind());
    }

    /**
     * {@code quotient}, an operand of {@code parent} (null at the top), at the scale it is rounded
     * to: a DOUBLE quotient of the exact operands where it is read only as a DOUBLE ({@code
     * approximate}), so that a variance under {@code POWER} keeps its significant digits however
     * small it is ({@code STDDEV_SAMP} of 1e-6, -1e-6, 2e-6 is 0.000002, but its variance at its
     * scale, 12, is 2e-12, whose root is 0.000001).
     */
    private static RexNode working(RexCall parent, RexCall quotient, boolean approximate) {
        if (approximate) {
            RelDataType dbl = TYPES.createTypeWithNullability(
                    TYPES.createSqlType(SqlTypeName.DOUBLE), quotient.getType().isNullable());
            List<RexNode> operands = new ArrayList<>();
            for (RexNode operand : quotient.getOperands()) operands.add(REX.makeAbstractCast(dbl, operand, false));
            return new WorkingQuotient(dbl, quotient.getOperator(), operands);
        }
        int scale = quotient.getType().getScale();
        int target;
        if (parent != null
                && parent.getKind() == SqlKind.CAST
                && isDecimal(parent.getType())
                && parent.getType().getScale() >= scale) {
            target = parent.getType().getScale();
        } else if (parent != null && parent.getKind() == SqlKind.TIMES) {
            target = scale;
        } else {
            target = Math.max(scale, Math.min(WORKING_SCALE, room(quotient)));
        }
        RelDataType type = target == scale
                ? quotient.getType()
                : decimal(target, quotient.getType().isNullable());
        return new WorkingQuotient(type, quotient.getOperator(), quotient.getOperands());
    }

    /**
     * Most places a quotient of these operands can have while every unscaled dividend of its
     * declared type, times the power of ten that scales it, stays within 38 digits.
     */
    private static int room(RexCall quotient) {
        RelDataType dividend = quotient.getOperands().get(0).getType();
        RelDataType divisor = quotient.getOperands().get(1).getType();
        int digits = SqlTypeUtil.isIntType(dividend) ? integerDigits(dividend) : declaredDigits(dividend);
        return MAX_PRECISION - digits + scale(dividend) - scale(divisor);
    }

    /**
     * The digits of a DECIMAL dividend; at 19, Calcite's default limit, a warehouse column may hold
     * more than Calcite read (up to 38), so 38 is assumed.
     */
    private static int declaredDigits(RelDataType type) {
        return type.getPrecision() >= CALCITE_DEFAULT_PRECISION ? MAX_PRECISION : type.getPrecision();
    }

    private static int integerDigits(RelDataType type) {
        return switch (type.getSqlTypeName()) {
            case TINYINT -> 3;
            case SMALLINT -> 5;
            case INTEGER -> 10;
            default -> 19;
        };
    }

    private static int scale(RelDataType type) {
        return SqlTypeUtil.isIntType(type) ? 0 : Math.max(type.getScale(), 0);
    }

    private static boolean isPlainQuotient(RexCall call) {
        return !(call instanceof WorkingQuotient) && NumericUnparse.isDecimalQuotient(call);
    }

    private static RexNode copy(RexCall call, RelDataType type, List<RexNode> operands) {
        if (call instanceof WorkingQuotient) return new WorkingQuotient(type, call.getOperator(), operands);
        if (call instanceof RexOver over) {
            RexWindow window = over.getWindow();
            return REX.makeOver(
                    type,
                    over.getAggOperator(),
                    operands,
                    window.partitionKeys,
                    window.orderKeys,
                    window.getLowerBound(),
                    window.getUpperBound(),
                    window.getExclude(),
                    window.isRows(),
                    true,
                    false,
                    over.isDistinct(),
                    over.ignoreNulls());
        }
        return call.clone(type, operands);
    }

    static RelDataType decimal(int scale, boolean nullable) {
        return TYPES.createTypeWithNullability(
                TYPES.createSqlType(SqlTypeName.DECIMAL, MAX_PRECISION, scale), nullable);
    }

    private static boolean isDecimal(RelDataType type) {
        return type.getSqlTypeName() == SqlTypeName.DECIMAL;
    }

    /** Whether {@code call} is a DECIMAL cast that, as Calcite typed its operand, drops no places. */
    private static boolean addsNoLoss(RexCall call) {
        if (call.getKind() != SqlKind.CAST || !isDecimal(call.getType())) return false;
        RelDataType from = call.getOperands().get(0).getType();
        return isDecimal(from) && from.getScale() <= call.getType().getScale();
    }

    /**
     * A cast of a value that was given more places here back to the places Calcite typed it with,
     * which rounds, where a cast that drops places in the query itself truncates.
     */
    static final class RoundingCast extends RexCall {
        RoundingCast(RelDataType type, RexNode operand) {
            super(type, SqlStdOperatorTable.CAST, List.of(operand));
        }

        @Override
        public RexCall clone(RelDataType type, List<RexNode> operands) {
            return new RoundingCast(type, operands.get(0));
        }
    }

    /** A quotient whose scale has been chosen here, so that it is not chosen again. */
    static final class WorkingQuotient extends RexCall {
        WorkingQuotient(RelDataType type, SqlOperator operator, List<? extends RexNode> operands) {
            super(type, operator, operands);
        }

        @Override
        public RexCall clone(RelDataType type, List<RexNode> operands) {
            return new WorkingQuotient(type, getOperator(), operands);
        }
    }
}
