/*
 *   Copyright 2026 Spicule Ltd
 *   Apache License, Version 2.0.
 */
package bi.saiku.ossie.sql.internal;

import bi.saiku.ossie.sql.OssieSql2026Rewriter.TargetEngine;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.apache.calcite.avatica.util.TimeUnitRange;
import org.apache.calcite.plan.RelOptPlanner;
import org.apache.calcite.plan.RelOptRule;
import org.apache.calcite.rel.RelNode;
import org.apache.calcite.rel.logical.LogicalProject;
import org.apache.calcite.rel.rules.DateRangeRules;
import org.apache.calcite.rel.type.RelDataType;
import org.apache.calcite.rel.type.RelDataTypeField;
import org.apache.calcite.rel.type.RelDataTypeSystem;
import org.apache.calcite.rex.RexBuilder;
import org.apache.calcite.rex.RexCall;
import org.apache.calcite.rex.RexLiteral;
import org.apache.calcite.rex.RexNode;
import org.apache.calcite.rex.RexUtil;
import org.apache.calcite.sql.SqlCall;
import org.apache.calcite.sql.SqlFunction;
import org.apache.calcite.sql.SqlFunctionCategory;
import org.apache.calcite.sql.SqlKind;
import org.apache.calcite.sql.SqlLiteral;
import org.apache.calcite.sql.SqlNode;
import org.apache.calcite.sql.SqlOperator;
import org.apache.calcite.sql.SqlWriter;
import org.apache.calcite.sql.fun.SqlStdOperatorTable;
import org.apache.calcite.sql.type.OperandTypes;
import org.apache.calcite.sql.type.ReturnTypes;
import org.apache.calcite.sql.type.SqlTypeFactoryImpl;
import org.apache.calcite.sql.type.SqlTypeName;
import org.apache.calcite.util.TimeString;
import org.apache.calcite.util.TimestampString;

/**
 * Keeps times and timestamps at the millisecond precision Calcite holds them in, on the warehouse
 * as well as in Calcite.
 *
 * <p>Calcite's {@code TIMESTAMP} and {@code TIME} hold milliseconds. A column the warehouse stores
 * with more fractional digits (Postgres and H2 above precision 3, DuckDB's {@code TIMESTAMP} and
 * {@code TIME}, MySQL above fsp 3) would otherwise be compared, grouped and joined at its full
 * precision by the warehouse, but returned truncated, and compared at milliseconds where Calcite
 * evaluates an expression itself. {@link #truncatedScan} reads such a column as {@code FLOOR(col TO
 * MILLISECOND)}, so every query sees the values it returns.
 *
 * <p>{@link #prepare}, called from each pushdown dialect's {@code prepareUnparse}, writes that
 * truncation in the warehouse's SQL, and two forms that would otherwise round or lose an index:
 *
 * <ul>
 *   <li>a {@code CAST} of a time or timestamp to a smaller precision ({@code CAST(ts AS TIMESTAMP)}
 *       is {@code TIMESTAMP(0)}) truncates in Calcite; Postgres, DuckDB, H2 and MySQL round, so it
 *       is written as a truncation followed by the cast;
 *   <li>a comparison of a truncated column with a literal is written as a range on the column
 *       ({@code FLOOR(ts TO MILLISECOND) = L} as {@code ts >= L AND ts < L + 1ms}), which a
 *       warehouse index on the column can serve.
 * </ul>
 *
 * <p>It also marks a bound DATE, TIME or TIMESTAMP parameter with its type ({@link
 * DatetimeParameters}).
 */
final class MillisecondTruncation {

    /** Fractional second digits Calcite keeps. */
    static final int MAX_DIGITS = 3;

    private static final int MICRO_DIGITS = 6;
    private static final int NANO_DIGITS = 9;
    private static final long MILLIS_PER_DAY = 86_400_000L;

    /** Builds the literals and calls of rewritten comparisons; only their SQL is used. */
    private static final RexBuilder REX = new RexBuilder(new SqlTypeFactoryImpl(RelDataTypeSystem.DEFAULT));

    private MillisecondTruncation() {}

    /**
     * The time and timestamp columns of a warehouse table.
     *
     * @param fractionDigits the fractional second digits the warehouse stores for each column
     *     Calcite types as TIME or TIMESTAMP; a column not in the map is assumed to hold more than
     *     milliseconds
     * @param untyped the columns Calcite types as ANY (a time zone, or DuckDB's nanosecond
     *     TIMESTAMP_NS) that hold more than milliseconds, each mapped to whether it is a time of day
     */
    record TemporalColumns(Map<String, Integer> fractionDigits, Map<String, Boolean> untyped) {
        static final TemporalColumns NONE = new TemporalColumns(Map.of(), Map.of());
    }

    /**
     * {@code scan} with each time or timestamp column of more than {@link #MAX_DIGITS} fractional
     * digits read as {@code FLOOR(col TO MILLISECOND)}, and each such untyped column read
     * truncated to milliseconds in the warehouse ({@link TruncateFraction}); {@code scan} itself
     * when there is none.
     */
    static RelNode truncatedScan(RelNode scan, TargetEngine engine, TemporalColumns columns) {
        RexBuilder rexBuilder = scan.getCluster().getRexBuilder();
        List<RexNode> projects = new ArrayList<>();
        boolean truncatesTime = false;
        boolean truncates = false;
        for (RelDataTypeField field : scan.getRowType().getFieldList()) {
            RexNode ref = rexBuilder.makeInputRef(scan, field.getIndex());
            Boolean untypedIsTime = field.getType().getSqlTypeName() == SqlTypeName.ANY
                    ? columns.untyped().get(field.getName())
                    : null;
            if (untypedIsTime != null) {
                projects.add(rexBuilder.makeCall(
                        field.getType(),
                        new TruncateFraction(engine),
                        List.of(
                                ref,
                                rexBuilder.makeExactLiteral(java.math.BigDecimal.valueOf(MAX_DIGITS)),
                                rexBuilder.makeLiteral(untypedIsTime))));
                truncates = true;
                continue;
            }
            if (!holdsSubMilliseconds(field, columns.fractionDigits())) {
                projects.add(ref);
                continue;
            }
            projects.add(rexBuilder.makeCall(
                    field.getType(),
                    SqlStdOperatorTable.FLOOR,
                    List.of(ref, rexBuilder.makeFlag(TimeUnitRange.MILLISECOND))));
            truncates = true;
            truncatesTime |= field.getType().getSqlTypeName() == SqlTypeName.TIME;
        }
        if (!truncates) return scan;
        if (truncatesTime) withoutDateRangeRule(scan.getCluster().getPlanner());
        return LogicalProject.create(
                scan, List.of(), projects, scan.getRowType().getFieldNames(), java.util.Set.of());
    }

    private static boolean holdsSubMilliseconds(RelDataTypeField field, Map<String, Integer> fractionDigits) {
        SqlTypeName name = field.getType().getSqlTypeName();
        if (name != SqlTypeName.TIMESTAMP && name != SqlTypeName.TIME) return false;
        Integer digits = fractionDigits.get(field.getName());
        return digits == null || digits > MAX_DIGITS;
    }

    /**
     * Removes Calcite's {@code FilterDateRangeRule} from {@code planner}. It rewrites comparisons of
     * {@code FLOOR(x TO unit)} with a literal and fails with an AssertionError when {@code x} is a
     * TIME (Calcite 1.41 and 1.42). It only narrows filters to ranges, so results do not change.
     */
    private static void withoutDateRangeRule(RelOptPlanner planner) {
        for (RelOptRule rule : List.copyOf(planner.getRules())) {
            if (rule instanceof DateRangeRules.FilterDateRangeRule) planner.removeRule(rule);
        }
    }

    /**
     * For a pushdown dialect's {@code prepareUnparse}: {@code rex} with a millisecond FLOOR or a
     * narrowing time or timestamp CAST written as {@code engine}'s truncation, and a comparison of a
     * millisecond FLOOR with a literal written as a range; anything else is returned as is.
     */
    static RexNode prepare(TargetEngine engine, RexNode rex) {
        if (!(rex instanceof RexCall call)) return DatetimeParameters.prepare(engine, rex);
        RexNode range = rangeComparison(call);
        if (range != null) return range;
        if (millisecondFloorOperand(call) != null) {
            return truncation(engine, call.getType(), call.getOperands().get(0), MAX_DIGITS);
        }
        return narrowingCast(engine, call);
    }

    /** The operand of {@code FLOOR(x TO MILLISECOND)} of a time or timestamp; otherwise null. */
    private static RexNode millisecondFloorOperand(RexNode rex) {
        if (!(rex instanceof RexCall call)
                || call.getKind() != SqlKind.FLOOR
                || call.getOperands().size() != 2) {
            return null;
        }
        if (!(call.getOperands().get(1) instanceof RexLiteral unit) || unit.getValue() != TimeUnitRange.MILLISECOND) {
            return null;
        }
        RexNode operand = call.getOperands().get(0);
        return isTemporal(operand.getType()) ? operand : null;
    }

    private static boolean isTemporal(RelDataType type) {
        SqlTypeName name = type.getSqlTypeName();
        return name == SqlTypeName.TIMESTAMP || name == SqlTypeName.TIME;
    }

    /**
     * {@code CAST(x AS TIMESTAMP(p))} or {@code TIME(p)} of a more precise x, as truncate-then-cast;
     * x may be an untyped column read at milliseconds ({@link #truncatedScan}).
     */
    private static RexNode narrowingCast(TargetEngine engine, RexCall call) {
        if (call.getKind() != SqlKind.CAST || call.getOperands().size() != 1) return call;
        RexNode operand = call.getOperands().get(0);
        RelDataType target = call.getType();
        boolean isUntyped = operand instanceof RexCall c && c.getOperator() instanceof TruncateFraction;
        if (!isTemporal(target) || !(isTemporal(operand.getType()) || isUntyped)) return call;
        int precision = target.getPrecision();
        int operandPrecision = isUntyped ? MAX_DIGITS : operand.getType().getPrecision();
        if (precision < 0 || precision >= operandPrecision) return call;
        RelDataType truncatedType = isUntyped
                ? operand.getType()
                : REX.getTypeFactory().createSqlType(operand.getType().getSqlTypeName(), precision);
        boolean isTime = target.getSqlTypeName() == SqlTypeName.TIME;
        return new PreparedCall(
                target,
                SqlStdOperatorTable.CAST,
                List.of(truncation(engine, truncatedType, operand, precision, isTime)));
    }

    static RexNode truncation(TargetEngine engine, RelDataType type, RexNode operand, int digits) {
        return truncation(engine, type, operand, digits, type.getSqlTypeName() == SqlTypeName.TIME);
    }

    private static RexNode truncation(
            TargetEngine engine, RelDataType type, RexNode operand, int digits, boolean isTime) {
        return new PreparedCall(
                type,
                new TruncateFraction(engine),
                List.of(operand, REX.makeExactLiteral(java.math.BigDecimal.valueOf(digits)), REX.makeLiteral(isTime)));
    }

    /**
     * A comparison of {@code FLOOR(x TO MILLISECOND)} with a time or timestamp literal, or a SEARCH
     * of such a FLOOR, as the equivalent condition on x; otherwise null.
     */
    private static RexNode rangeComparison(RexCall call) {
        if (call.getKind() == SqlKind.SEARCH
                && millisecondFloorOperand(call.getOperands().get(0)) != null) {
            return RexUtil.expandSearch(REX, null, call);
        }
        if (call.getOperands().size() != 2) return null;
        RexNode left = call.getOperands().get(0);
        RexNode right = call.getOperands().get(1);
        SqlKind kind = call.getKind();
        if (millisecondFloorOperand(left) == null && millisecondFloorOperand(right) != null) {
            RexNode swap = left;
            left = right;
            right = swap;
            kind = kind.reverse();
        }
        RexNode column = millisecondFloorOperand(left);
        if (column == null || !(right instanceof RexLiteral literal)) return null;
        RexLiteral next = nextMillisecond(literal);
        if (next == null) return null;
        RexNode atOrAfter = REX.makeCall(SqlStdOperatorTable.GREATER_THAN_OR_EQUAL, column, literal);
        RexNode beforeNext = REX.makeCall(SqlStdOperatorTable.LESS_THAN, column, next);
        return switch (kind) {
            case EQUALS -> REX.makeCall(SqlStdOperatorTable.AND, atOrAfter, beforeNext);
            case NOT_EQUALS ->
                REX.makeCall(
                        SqlStdOperatorTable.OR,
                        REX.makeCall(SqlStdOperatorTable.LESS_THAN, column, literal),
                        REX.makeCall(SqlStdOperatorTable.GREATER_THAN_OR_EQUAL, column, next));
            case LESS_THAN -> REX.makeCall(SqlStdOperatorTable.LESS_THAN, column, literal);
            case GREATER_THAN_OR_EQUAL -> atOrAfter;
            case GREATER_THAN -> REX.makeCall(SqlStdOperatorTable.GREATER_THAN_OR_EQUAL, column, next);
            case LESS_THAN_OR_EQUAL -> beforeNext;
            default -> null;
        };
    }

    /** {@code literal} plus one millisecond, or null when that is not a value of its type. */
    private static RexLiteral nextMillisecond(RexLiteral literal) {
        switch (literal.getType().getSqlTypeName()) {
            case TIMESTAMP -> {
                TimestampString value = literal.getValueAs(TimestampString.class);
                if (value == null) return null;
                return REX.makeTimestampLiteral(
                        TimestampString.fromMillisSinceEpoch(value.getMillisSinceEpoch() + 1), MAX_DIGITS);
            }
            case TIME -> {
                TimeString value = literal.getValueAs(TimeString.class);
                if (value == null || value.getMillisOfDay() + 1 >= MILLIS_PER_DAY) return null;
                return REX.makeTimeLiteral(TimeString.fromMillisOfDay(value.getMillisOfDay() + 1), MAX_DIGITS);
            }
            default -> {
                return null;
            }
        }
    }

    /** A call built for unparsing only. */
    private static final class PreparedCall extends RexCall {
        PreparedCall(RelDataType type, SqlOperator operator, List<? extends RexNode> operands) {
            super(type, operator, operands);
        }
    }

    /**
     * {@code x} truncated to {@code digits} fractional second digits, written for one warehouse.
     * Operands: the time or timestamp, the digits, and whether it is a TIME.
     */
    static final class TruncateFraction extends SqlFunction implements UntypedPassThrough {
        private final TargetEngine engine;

        TruncateFraction(TargetEngine engine) {
            super(
                    "TRUNCATE_FRACTION",
                    SqlKind.OTHER_FUNCTION,
                    ReturnTypes.ARG0,
                    null,
                    OperandTypes.ANY,
                    SqlFunctionCategory.TIMEDATE);
            this.engine = engine;
        }

        @Override
        public void unparse(SqlWriter writer, SqlCall call, int leftPrec, int rightPrec) {
            SqlNode value = call.operand(0);
            int digits = ((SqlLiteral) call.operand(1)).intValue(true);
            boolean isTime = ((SqlLiteral) call.operand(2)).booleanValue();
            boolean isTruncUnit = digits == 0 || digits == MAX_DIGITS;
            String unit = digits == 0 ? "SECOND" : "MILLISECOND";
            switch (engine) {
                case POSTGRES, DUCKDB -> {
                    if (isTruncUnit && !isTime) {
                        dateTrunc(writer, unit, value);
                    } else {
                        writer.print("(");
                        parenthesized(writer, value);
                        writer.print(" - MOD(CAST(EXTRACT(MICROSECONDS FROM ");
                        parenthesized(writer, value);
                        writer.print(") AS BIGINT), " + pow10(MICRO_DIGITS - digits) + ") * INTERVAL '1 microsecond')");
                    }
                }
                case H2 -> {
                    if (isTruncUnit) {
                        dateTrunc(writer, unit, value);
                    } else {
                        writer.print("DATEADD(NANOSECOND, -MOD(EXTRACT(NANOSECOND FROM ");
                        parenthesized(writer, value);
                        writer.print("), " + pow10(NANO_DIGITS - digits) + "), ");
                        parenthesized(writer, value);
                        writer.print(")");
                    }
                }
                default -> {
                    writer.print("(");
                    parenthesized(writer, value);
                    writer.print(" - INTERVAL MOD(MICROSECOND(");
                    parenthesized(writer, value);
                    writer.print("), " + pow10(MICRO_DIGITS - digits) + ") MICROSECOND)");
                }
            }
        }

        private static void dateTrunc(SqlWriter writer, String unit, SqlNode value) {
            writer.print("DATE_TRUNC('" + unit + "', ");
            parenthesized(writer, value);
            writer.print(")");
        }

        private static void parenthesized(SqlWriter writer, SqlNode operand) {
            SqlWriter.Frame frame = writer.startList("(", ")");
            operand.unparse(writer, 0, 0);
            writer.endList(frame);
        }

        private static long pow10(int exponent) {
            long value = 1;
            for (int i = 0; i < exponent; i++) value *= 10;
            return value;
        }
    }
}
