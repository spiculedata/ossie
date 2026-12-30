/*
 *   Copyright 2026 Spicule Ltd
 *   Apache License, Version 2.0.
 */
package bi.saiku.ossie.sql.internal;

import bi.saiku.ossie.sql.OssieSql2026Rewriter.TargetEngine;
import java.math.BigDecimal;
import java.util.List;
import org.apache.calcite.avatica.util.TimeUnit;
import org.apache.calcite.avatica.util.TimeUnitRange;
import org.apache.calcite.rel.type.RelDataTypeSystem;
import org.apache.calcite.rex.RexBuilder;
import org.apache.calcite.rex.RexCall;
import org.apache.calcite.rex.RexLiteral;
import org.apache.calcite.rex.RexNode;
import org.apache.calcite.sql.SqlIntervalQualifier;
import org.apache.calcite.sql.SqlKind;
import org.apache.calcite.sql.SqlOperator;
import org.apache.calcite.sql.fun.SqlFloorFunction;
import org.apache.calcite.sql.fun.SqlStdOperatorTable;
import org.apache.calcite.sql.parser.SqlParserPos;
import org.apache.calcite.sql.type.SqlTypeFactoryImpl;
import org.apache.calcite.sql.type.SqlTypeFamily;

/**
 * Week starts, for the pushdown dialects' {@code prepareUnparse}.
 *
 * <p>Calcite's {@code FLOOR(d TO WEEK)} starts weeks on Sunday ({@code FLOOR(DATE '2024-01-31' TO
 * WEEK)} is 2024-01-28), but every warehouse's week truncation, which the dialects write for it,
 * starts on Monday. OSSIE_SQL_2026's {@code DATE_TRUNC('week', d)} starts on Monday; {@link
 * DateTruncExpansion} writes it as {@code FLOOR((d - INTERVAL '1' DAY) TO WEEK) + INTERVAL '1' DAY},
 * which Calcite's Sunday weeks make the Monday.
 *
 * <p>{@link #prepare} writes that Monday form as {@link #MONDAY_FLOOR} of {@code d}, a FLOOR the
 * dialects write as the warehouse's own (Monday) week truncation, and any other {@code FLOOR(d TO
 * WEEK)} as {@code MONDAY_FLOOR(d + INTERVAL '1' DAY) - INTERVAL '1' DAY}, the Sunday. On DuckDB a
 * DATE or TIMESTAMP keeps its FLOOR, which {@link DatetimeFloorUnparse#duckDbPrepare} buckets from a
 * Sunday.
 */
final class WeekStart {

    /** FLOOR to the warehouse's week, which starts on Monday; written as each dialect writes FLOOR. */
    static final SqlFloorFunction MONDAY_FLOOR = new SqlFloorFunction(SqlKind.FLOOR);

    private static final BigDecimal DAY_MILLIS = BigDecimal.valueOf(86_400_000L);
    private static final RexBuilder REX = new RexBuilder(new SqlTypeFactoryImpl(RelDataTypeSystem.DEFAULT));

    private WeekStart() {}

    /** {@code rex} with its week starts written as described in the class comment. */
    static RexNode prepare(TargetEngine engine, RexNode rex) {
        if (!(rex instanceof RexCall call)) return rex;
        RexNode monday = mondayOperand(call);
        if (monday != null) return new PreparedCall(call, MONDAY_FLOOR, List.of(monday, weekUnit(call)));
        if (!isWeekFloor(call)) return rex;
        if (engine == TargetEngine.DUCKDB
                && isDateOrTimestamp(call.getOperands().get(0))) return rex;
        RexNode operand = call.getOperands().get(0);
        RexNode nextDay = new PreparedCall(operand, SqlStdOperatorTable.DATETIME_PLUS, List.of(operand, oneDay()));
        RexNode mondayFloor = new PreparedCall(
                call, MONDAY_FLOOR, List.of(nextDay, call.getOperands().get(1)));
        return new PreparedCall(call, SqlStdOperatorTable.MINUS, List.of(mondayFloor, oneDay()));
    }

    /** Whether {@code call} is Calcite's {@code FLOOR(d TO WEEK)} (not {@link #MONDAY_FLOOR}). */
    static boolean isWeekFloor(RexCall call) {
        return call.getOperator() == SqlStdOperatorTable.FLOOR
                && call.getOperands().size() == 2
                && call.getOperands().get(1) instanceof RexLiteral unit
                && unit.getValue() == TimeUnitRange.WEEK;
    }

    /** {@code d} when {@code call} is {@code FLOOR((d - INTERVAL '1' DAY) TO WEEK) + INTERVAL '1' DAY}. */
    private static RexNode mondayOperand(RexCall call) {
        if (call.getKind() != SqlKind.PLUS || call.getOperands().size() != 2) return null;
        if (!isOneDay(call.getOperands().get(1))) return null;
        if (!(call.getOperands().get(0) instanceof RexCall floor) || !isWeekFloor(floor)) return null;
        if (!(floor.getOperands().get(0) instanceof RexCall minus) || minus.getKind() != SqlKind.MINUS) return null;
        if (minus.getOperands().size() != 2 || !isOneDay(minus.getOperands().get(1))) return null;
        return minus.getOperands().get(0);
    }

    private static RexNode weekUnit(RexCall mondayForm) {
        return ((RexCall) mondayForm.getOperands().get(0)).getOperands().get(1);
    }

    private static boolean isOneDay(RexNode node) {
        return node instanceof RexLiteral literal
                && literal.getType().getSqlTypeName().getFamily() == SqlTypeFamily.INTERVAL_DAY_TIME
                && DAY_MILLIS.equals(literal.getValueAs(BigDecimal.class));
    }

    private static boolean isDateOrTimestamp(RexNode node) {
        return switch (node.getType().getSqlTypeName()) {
            case DATE, TIMESTAMP -> true;
            default -> false;
        };
    }

    private static RexLiteral oneDay() {
        return REX.makeIntervalLiteral(DAY_MILLIS, new SqlIntervalQualifier(TimeUnit.DAY, null, SqlParserPos.ZERO));
    }

    /** A call with the type of {@code typed}, for {@code prepareUnparse}. */
    private static final class PreparedCall extends RexCall {
        PreparedCall(RexNode typed, SqlOperator operator, List<RexNode> operands) {
            super(typed.getType(), operator, operands);
        }
    }
}
