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
 *       once ({@code AVG}, whose sum Calcite casts to the mean's type, and any explicit cast).
 *   <li>Any other quotient keeps {@value #WORKING_SCALE} places, or its own scale if more, as far as
 *       its operands' declared types leave room in DuckDB's 38-digit DECIMAL: it is written as it is
 *       computed, as on the other warehouses. Arithmetic, {@code CASE} and {@code COALESCE} over it
 *       carry the wider type up; any other expression reads it cast back to Calcite's type, which
 *       rounds once ({@link NumericUnparse#isDecimalDownscale}).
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

    private static final Set<SqlKind> CARRIERS =
            Set.of(SqlKind.PLUS, SqlKind.MINUS, SqlKind.TIMES, SqlKind.MINUS_PREFIX, SqlKind.CASE, SqlKind.COALESCE);

    private static final RelDataTypeFactory TYPES = new SqlTypeFactoryImpl(OssieTypeSystem.INSTANCE);

    static final RexBuilder REX = new RexBuilder(TYPES);

    private DuckDbWorkingScale() {}

    /** {@code rex} with its quotients rounded once, as above. */
    static RexNode widen(RexNode rex) {
        RexNode visited = visit(rex);
        return visited instanceof RexCall call && isPlainQuotient(call) ? working(null, call) : visited;
    }

    private static RexNode visit(RexNode rex) {
        if (!(rex instanceof RexCall original)) return rex;
        RexCall call = original;
        if (isPlainQuotient(call)) {
            RexCall folded = VarianceFold.fold(call);
            if (folded != null) call = folded;
        }
        List<RexNode> operands = new ArrayList<>();
        boolean changed = call != original;
        for (RexNode operand : call.getOperands()) {
            RexNode visited = visit(operand);
            RexNode working = visited instanceof RexCall q && isPlainQuotient(q) ? working(call, q) : visited;
            changed |= working != operand;
            operands.add(working);
        }
        if (!changed) return rex;
        if (CARRIERS.contains(call.getKind()) && isDecimal(call.getType())) return carried(call, operands);
        List<RexNode> typed = new ArrayList<>();
        for (int k = 0; k < operands.size(); k++) {
            RexNode declared = call.getOperands().get(k);
            RexNode operand = operands.get(k);
            boolean asIs = readsWide(call) || operand.getType().equals(declared.getType());
            typed.add(asIs ? operand : REX.makeAbstractCast(declared.getType(), operand, false));
        }
        return copy(call, call.getType(), typed);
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
        return call.clone(type, operands);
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

    /** {@code quotient}, an operand of {@code parent} (null at the top), at the scale it is rounded to. */
    private static RexNode working(RexCall parent, RexCall quotient) {
        int scale = quotient.getType().getScale();
        int target;
        if (parent != null && parent.getKind() == SqlKind.CAST && isDecimal(parent.getType())) {
            target = parent.getType().getScale();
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
        return call instanceof WorkingQuotient
                ? new WorkingQuotient(type, call.getOperator(), operands)
                : call.clone(type, operands);
    }

    static RelDataType decimal(int scale, boolean nullable) {
        return TYPES.createTypeWithNullability(
                TYPES.createSqlType(SqlTypeName.DECIMAL, MAX_PRECISION, scale), nullable);
    }

    private static boolean isDecimal(RelDataType type) {
        return type.getSqlTypeName() == SqlTypeName.DECIMAL;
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
