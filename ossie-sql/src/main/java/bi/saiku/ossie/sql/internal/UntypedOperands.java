/*
 *   Copyright 2026 Spicule Ltd
 *   Apache License, Version 2.0.
 */
package bi.saiku.ossie.sql.internal;

import java.util.EnumSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.function.Consumer;
import org.apache.calcite.plan.RelOptTable;
import org.apache.calcite.rel.RelNode;
import org.apache.calcite.rel.RelVisitor;
import org.apache.calcite.rel.core.Aggregate;
import org.apache.calcite.rel.core.AggregateCall;
import org.apache.calcite.rel.core.Filter;
import org.apache.calcite.rel.core.Project;
import org.apache.calcite.rel.core.Sort;
import org.apache.calcite.rel.metadata.RelColumnOrigin;
import org.apache.calcite.rel.type.RelDataType;
import org.apache.calcite.rex.RexCall;
import org.apache.calcite.rex.RexDynamicParam;
import org.apache.calcite.rex.RexInputRef;
import org.apache.calcite.rex.RexLiteral;
import org.apache.calcite.rex.RexNode;
import org.apache.calcite.rex.RexShuttle;
import org.apache.calcite.rex.RexSubQuery;
import org.apache.calcite.sql.SqlKind;
import org.apache.calcite.sql.type.SqlTypeName;
import org.apache.calcite.sql.type.SqlTypeUtil;
import org.checkerframework.checker.nullness.qual.Nullable;

/**
 * Where an untyped ({@code ANY}) operand comes from: the warehouse's name for the type of the
 * column it reads, through the plan's column origins. Used by {@link UntypedColumnUses} and {@link
 * UntypedText}.
 */
final class UntypedOperands {

    /** DuckDB's integer types that Calcite has no type for, computed with exactly by DuckDB. */
    private static final Set<String> EXACT_INTEGERS = Set.of("UBIGINT", "HUGEINT", "UHUGEINT");

    private UntypedOperands() {}

    static boolean isUntyped(RelDataType type) {
        return type.getSqlTypeName() == SqlTypeName.ANY;
    }

    /** Calls {@code action} on every node of {@code rel} and of the sub-queries in its expressions. */
    static void forEachNode(RelNode rel, Consumer<RelNode> action) {
        new RelVisitor() {
            @Override
            public void visit(RelNode node, int ordinal, @Nullable RelNode parent) {
                action.accept(node);
                node.accept(new RexShuttle() {
                    @Override
                    public RexNode visitSubQuery(RexSubQuery subQuery) {
                        forEachNode(subQuery.rel, action);
                        return super.visitSubQuery(subQuery);
                    }
                });
                super.visit(node, ordinal, parent);
            }
        }.go(rel);
    }

    /** A column of a warehouse table. */
    record WarehouseColumn(WarehouseTable table, String name) {
        @Nullable
        String typeName() {
            return table.warehouseTypeName(name);
        }
    }

    /**
     * The warehouse's type name of the column {@code operand} reads, where {@code operand}'s input
     * refs refer to the fields of {@code node}'s inputs, one after another; null when it is not a
     * column (or a cast of one to {@code ANY}) or its column is not known.
     */
    static @Nullable String typeName(RexNode operand, RelNode node) {
        WarehouseColumn column = column(operand, node);
        return column == null ? null : column.typeName();
    }

    /** The warehouse column {@code operand} reads (see {@link #typeName}), or null. */
    static @Nullable WarehouseColumn column(RexNode operand, RelNode node) {
        RexNode e = operand;
        while (e.getKind() == SqlKind.CAST && isUntyped(e.getType()))
            e = ((RexCall) e).getOperands().get(0);
        if (e instanceof RexCall call && keepsOperandType(call)) {
            for (RexNode o : call.getOperands()) {
                if (isUntyped(o.getType())) return column(o, node);
            }
        }
        if (!(e instanceof RexInputRef ref)) return null;
        int index = ref.getIndex();
        for (RelNode input : node.getInputs()) {
            int width = input.getRowType().getFieldCount();
            if (index < width) return fieldColumn(input, index);
            index -= width;
        }
        return null;
    }

    /**
     * Whether {@code call}'s value has the warehouse type of its untyped operand: interval
     * arithmetic, a truncation to a unit ({@code FLOOR}/{@code CEIL ... TO}), an {@link
     * UntypedPassThrough} operator.
     */
    private static boolean keepsOperandType(RexCall call) {
        if (call.getOperator() instanceof UntypedPassThrough) return true;
        boolean isTruncation = (call.getKind() == SqlKind.FLOOR || call.getKind() == SqlKind.CEIL)
                && call.getOperands().size() == 2;
        return isTruncation || isIntervalArithmetic(call);
    }

    /** Aggregates whose result is one of the values they read. */
    private static final Set<SqlKind> ONE_OF_THE_VALUES =
            Set.of(SqlKind.MIN, SqlKind.MAX, SqlKind.ANY_VALUE, SqlKind.SINGLE_VALUE);

    /** The warehouse's type name of field {@code index} of {@code rel}, or null when not known. */
    static @Nullable String columnTypeName(RelNode rel, int index) {
        WarehouseColumn column = fieldColumn(rel, index);
        return column == null ? null : column.typeName();
    }

    /**
     * The warehouse column field {@code index} of {@code rel} reads, or null. A field of a projection
     * is followed through its expression ({@link #column}), so a column read through an {@link
     * UntypedPassThrough} call keeps its type, as is a {@code MIN} or {@code MAX}; other nodes use the plan's column origins.
     */
    static @Nullable WarehouseColumn fieldColumn(RelNode rel, int index) {
        if (rel instanceof Project project) return column(project.getProjects().get(index), project);
        if (rel instanceof Filter || rel instanceof Sort) return fieldColumn(rel.getInput(0), index);
        if (rel instanceof Aggregate aggregate) {
            int groups = aggregate.getGroupCount();
            if (index < groups)
                return fieldColumn(aggregate.getInput(), aggregate.getGroupSet().nth(index));
            AggregateCall call = aggregate.getAggCallList().get(index - groups);
            boolean isOneOfItsValues =
                    ONE_OF_THE_VALUES.contains(call.getAggregation().getKind());
            return isOneOfItsValues
                    ? fieldColumn(aggregate.getInput(), call.getArgList().get(0))
                    : null;
        }
        RelColumnOrigin origin = rel.getCluster().getMetadataQuery().getColumnOrigin(rel, index);
        if (origin == null || origin.isDerived()) return null;
        RelOptTable table = origin.getOriginTable();
        WarehouseTable warehouse = table.unwrap(WarehouseTable.class);
        if (warehouse == null) return null;
        String column = table.getRowType()
                .getFieldList()
                .get(origin.getOriginColumnOrdinal())
                .getName();
        return new WarehouseColumn(warehouse, column);
    }

    /** Whether {@code typeName} is a DuckDB integer type Calcite has no type for. */
    static boolean isExactInteger(@Nullable String typeName) {
        return typeName != null && EXACT_INTEGERS.contains(typeName.toUpperCase(Locale.ROOT));
    }

    /** Whether every untyped operand of a call is a column of a {@link #isExactInteger} type. */
    static boolean allUntypedAreExactIntegers(List<RexNode> operands, RelNode node) {
        return operands.stream().filter(o -> isUntyped(o.getType())).allMatch(o -> isExactInteger(typeName(o, node)));
    }

    /**
     * Whether the two operands of {@code call} are columns of the same warehouse type, one whose
     * equal values have equal text: not JSON, where MySQL's {@code 1} equals {@code 1.0}, nor a
     * list, map or structure ({@link #isCompositeTypeName}).
     */
    static boolean comparesSameColumnType(RexCall call, RelNode node) {
        if (call.getOperands().size() != 2) return false;
        if (!call.getOperands().stream().allMatch(o -> isUntyped(o.getType()))) return false;
        String left = typeName(call.getOperands().get(0), node);
        String right = typeName(call.getOperands().get(1), node);
        return left != null
                && left.equalsIgnoreCase(right)
                && !left.toUpperCase(Locale.ROOT).contains("JSON");
    }

    /**
     * Whether {@code type} is a list, map or structure: Calcite types some of these (a DuckDB {@code
     * STRUCT}, a Postgres array) as such rather than as {@code ANY}, and compares them by rules the
     * warehouse does not share.
     */
    static boolean isComposite(RelDataType type) {
        return type.isStruct()
                || type.getComponentType() != null
                || type.getKeyType() != null
                || COMPOSITES.contains(type.getSqlTypeName());
    }

    private static final Set<SqlTypeName> COMPOSITES = EnumSet.of(
            SqlTypeName.ARRAY, SqlTypeName.MAP, SqlTypeName.MULTISET, SqlTypeName.ROW, SqlTypeName.STRUCTURED);

    /** Whether {@code call} adds an interval to, or subtracts one from, its other operand. */
    private static boolean isIntervalArithmetic(RexCall call) {
        return (call.getKind() == SqlKind.PLUS || call.getKind() == SqlKind.MINUS)
                && call.getOperands().size() == 2
                && call.getOperands().stream().anyMatch(o -> SqlTypeUtil.isInterval(o.getType()));
    }

    /** Whether {@code call} truncates or rounds a datetime column Calcite does not type to a unit. */
    static boolean isDatetimeTruncation(RexCall call, RelNode node) {
        return call.getOperands().size() == 2
                && call.getOperands().stream()
                        .filter(o -> isUntyped(o.getType()))
                        .allMatch(o -> isDatetimeType(typeName(o, node)));
    }

    /**
     * Whether {@code call} adds an interval to, or subtracts one from, a column of a datetime type
     * Calcite does not type (a time zone type, DuckDB's {@code TIMESTAMP_MS}).
     */
    static boolean isDatetimeIntervalArithmetic(RexCall call, RelNode node) {
        if (call.getOperands().size() != 2) return false;
        if (call.getOperands().stream().noneMatch(o -> SqlTypeUtil.isInterval(o.getType()))) return false;
        return call.getOperands().stream()
                .filter(o -> isUntyped(o.getType()))
                .allMatch(o -> isDatetimeType(typeName(o, node)));
    }

    /**
     * Whether {@code call} compares columns of a datetime type Calcite does not type with each
     * other, or with dates, timestamps, character literals or parameters. The warehouse compares
     * these as datetimes, in the session's zone where a value has none.
     */
    static boolean comparesDatetimes(RexCall call, RelNode node) {
        return call.getOperands().stream()
                .allMatch(o -> isUntyped(o.getType())
                        ? isValue(o) || isDatetimeType(valueTypeName(o, node))
                        : SqlTypeUtil.isDatetime(o.getType()) || (SqlTypeUtil.inCharFamily(o.getType()) && isValue(o)));
    }

    /** {@link #typeName}, or for a scalar sub-query that of the column it returns. */
    private static @Nullable String valueTypeName(RexNode operand, RelNode node) {
        return operand instanceof RexSubQuery sub && sub.getKind() == SqlKind.SCALAR_QUERY
                ? columnTypeName(sub.rel, 0)
                : typeName(operand, node);
    }

    /** Whether {@code e} is a literal or a parameter, cast or not. */
    private static boolean isValue(RexNode e) {
        RexNode n = e;
        while (n.getKind() == SqlKind.CAST) n = ((RexCall) n).getOperands().get(0);
        return n instanceof RexLiteral || n instanceof RexDynamicParam;
    }

    /**
     * Whether {@code typeName} is a date or time type. Its parameters are not part of the name: an
     * {@code ENUM('DATE')} and a {@code STRUCT(at TIMESTAMP)} are not, nor is an array.
     */
    static boolean isDatetimeType(@Nullable String typeName) {
        if (typeName == null || typeName.contains("[")) return false;
        String name = typeName.replaceAll("\\(.*\\)", "").toUpperCase(Locale.ROOT);
        return !name.contains("INTERVAL") && (name.contains("TIME") || name.contains("DATE"));
    }
}
