/*
 *   Copyright 2026 Spicule Ltd
 *   Apache License, Version 2.0.
 */
package bi.saiku.ossie.sql.internal;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;
import org.apache.calcite.rel.RelNode;
import org.apache.calcite.rel.core.Aggregate;
import org.apache.calcite.rel.core.AggregateCall;
import org.apache.calcite.rel.core.TableScan;
import org.apache.calcite.rel.type.RelDataType;
import org.apache.calcite.rel.type.RelDataTypeField;
import org.apache.calcite.rex.RexCall;
import org.apache.calcite.rex.RexNode;
import org.apache.calcite.rex.RexOver;
import org.apache.calcite.rex.RexShuttle;
import org.apache.calcite.rex.RexSubQuery;
import org.apache.calcite.runtime.Hook;
import org.apache.calcite.sql.SqlKind;
import org.apache.calcite.sql.type.SqlTypeFamily;
import org.apache.calcite.sql.type.SqlTypeUtil;
import org.apache.calcite.tools.Program;
import org.apache.calcite.util.Holder;
import org.checkerframework.checker.nullness.qual.Nullable;

/**
 * Refuses every use of a value Calcite types as {@code ANY} (a warehouse column whose type has no
 * Calcite type, {@link UntypedColumns}) but the few whose result does not depend on the warehouse's
 * rules for that type. Calcite cannot check any other operation on such a value, so it went to the
 * warehouse as written: MySQL cast the {@code JSON} value {@code "7abc"} to the integer 7 and gave
 * {@code ABS} of it as 7, a model metric {@code SUM} over it as 14, H2 cast an {@code ENUM} value
 * to its position, Postgres added 1 to an {@code inet}. Each was a value with no error.
 *
 * <p>Allowed, anywhere in the statement, sub-queries included:
 *
 * <ul>
 *   <li>reading, grouping and ordering by the value (ordering, in {@code ORDER BY} and in a window's
 *       {@code ORDER BY}, is the warehouse's order for its type: H2 orders an {@code ENUM} by
 *       position, MySQL a {@code JSON} string after a number);
 *   <li>{@code IS [NOT] NULL}, {@code COUNT} and {@code COUNT(DISTINCT ...)};
 *   <li>a {@code CAST} to a character type, which is how such a column is read as text;
 *   <li>passing the value through {@code CASE} or {@code COALESCE} while it stays untyped (what is
 *       then done with the result is checked in turn);
 *   <li>{@code =}, {@code <>} and {@code IS [NOT] DISTINCT FROM} between two columns of the same
 *       warehouse type (a join between such columns), except JSON, whose equal values can differ in
 *       text (MySQL's {@code 1} and {@code 1.0});
 *   <li>{@code =}, {@code <>}, {@code IS [NOT] DISTINCT FROM}, {@code IN} and {@code NOT IN} with
 *       character literals or bound strings, for the types {@link UntypedText} compares: such a
 *       comparison is made between the column's text and the warehouse's text of the literal;
 *   <li>adding an interval to, or subtracting one from, a column of a datetime type Calcite does
 *       not type (a time zone or DuckDB {@code TIMESTAMP_MS} column), and truncating such a value
 *       to a unit ({@code FLOOR}/{@code CEIL ... TO}, Ossie's {@code DATE_TRUNC}), the warehouse's
 *       datetime arithmetic, which Ossie's DATE_TRUNC tests pin. On any other untyped value (a
 *       MySQL {@code JSON} plus an interval gave NULL) it is refused;
 *   <li>comparing such a datetime column with a date, a timestamp, a character literal, a parameter
 *       or another such column, and its {@code MIN} and {@code MAX} (not as window functions, which Calcite cannot run on it), which the warehouse makes on the
 *       datetime ({@link UntypedOperands#comparesDatetimes});
 *   <li>an Ossie operator that returns the value at the same warehouse type ({@link
 *       UntypedPassThrough});
 *   <li>every use of a DuckDB {@code UBIGINT}, {@code HUGEINT} or {@code UHUGEINT} column, which
 *       DuckDB computes with as an exact integer ({@link DuckDbUnsignedColumns}).
 * </ul>
 *
 * <p>Everything else is refused with a message naming the statement's untyped columns: casts to
 * other types, other comparisons (with numbers, with other columns, ordering, {@code LIKE}),
 * arithmetic, functions, {@code MIN}, {@code MAX} and every other aggregate. MIN and MAX are otherwise refused
 * because the warehouse's order of an {@code ENUM} or a {@code JSON} value is not its text's.
 *
 * <p>A comparison of a list, map or structure (a DuckDB {@code STRUCT} or a Postgres array, which
 * Calcite types as such rather than as {@code ANY}) is refused too: a DuckDB {@code STRUCT}
 * compared with a sub-query's gave no rows where the warehouse's comparison matched. Reading and
 * counting such a column is not affected.
 *
 * <p>The check runs on every statement Calcite converts, through the global {@link
 * Hook#CONVERTED}, and acts only on a statement that reads a table of the warehouse sub-schema
 * ({@link WarehouseTable}), so it changes nothing for other Calcite connections in the same JVM.
 * The comparisons with literals are made text comparisons by a step put in front of the statement
 * program ({@link Hook#PROGRAM}, {@link UntypedText#rewrite}).
 */
final class UntypedColumnUses {

    private static final AtomicBoolean INSTALLED = new AtomicBoolean();

    /** Aggregates whose result does not depend on the type of their argument. */
    private static final Set<SqlKind> TYPE_FREE_AGGREGATES =
            Set.of(SqlKind.COUNT, SqlKind.SINGLE_VALUE, SqlKind.ANY_VALUE, SqlKind.GROUPING);

    /** Aggregates that need only an order, which the warehouse has for its datetime types. */
    private static final Set<SqlKind> ORDER_AGGREGATES = Set.of(SqlKind.MIN, SqlKind.MAX);

    private static final Set<SqlKind> EQUALITIES =
            Set.of(SqlKind.EQUALS, SqlKind.NOT_EQUALS, SqlKind.IS_DISTINCT_FROM, SqlKind.IS_NOT_DISTINCT_FROM);

    private UntypedColumnUses() {}

    /** Registers the check and the text comparison step once per JVM. */
    static void install() {
        if (!INSTALLED.compareAndSet(false, true)) return;
        Hook.CONVERTED.add((Consumer<Object>) rel -> {
            if (rel instanceof RelNode node) check(node);
        });
        Hook.PROGRAM.add((Consumer<Holder<Program>>) UntypedText::wrapProgram);
    }

    /**
     * Throws when {@code rel}, which reads a warehouse table, uses an untyped value in a way the
     * class comment does not allow.
     *
     * @throws UnsupportedOperationException naming the refused operation and the untyped columns
     *     of the tables {@code rel} reads
     */
    static void check(RelNode rel) {
        List<TableScan> scans = warehouseScans(rel);
        if (scans.isEmpty()) return;
        UntypedOperands.forEachNode(rel, node -> {
            String refused = refusal(node);
            if (refused != null) throw refuse(refused, scans);
        });
    }

    /** The scans of warehouse tables in {@code rel}, its sub-queries included. */
    static List<TableScan> warehouseScans(RelNode rel) {
        List<TableScan> scans = new ArrayList<>();
        UntypedOperands.forEachNode(rel, node -> {
            if (node instanceof TableScan scan && scan.getTable().unwrap(WarehouseTable.class) != null) {
                scans.add(scan);
            }
        });
        return scans;
    }

    /** What {@code node}'s own expressions and aggregates do that is refused, or null. */
    private static @Nullable String refusal(RelNode node) {
        if (node instanceof Aggregate aggregate) {
            for (AggregateCall call : aggregate.getAggCallList()) {
                String refused = aggregateRefusal(aggregate, call);
                if (refused != null) return refused;
            }
        }
        String[] refused = new String[1];
        node.accept(new RexShuttle() {
            @Override
            public RexNode visitCall(RexCall call) {
                if (refused[0] == null) refused[0] = compositeRefusal(call);
                if (refused[0] == null) refused[0] = callRefusal(call, node);
                return super.visitCall(call);
            }

            @Override
            public RexNode visitOver(RexOver over) {
                if (refused[0] == null && !TYPE_FREE_AGGREGATES.contains(over.getKind())) {
                    refused[0] = refusedUnlessExempt(over.getOperands(), node, "the window function " + name(over));
                }
                return super.visitOver(over);
            }

            @Override
            public RexNode visitSubQuery(RexSubQuery subQuery) {
                boolean comparesComposite = subQuery.getKind() != SqlKind.EXISTS
                        && subQuery.getKind() != SqlKind.SCALAR_QUERY
                        && (subQuery.rel.getRowType().getFieldList().stream()
                                        .anyMatch(f -> UntypedOperands.isComposite(f.getType()))
                                || subQuery.getOperands().stream()
                                        .anyMatch(o -> UntypedOperands.isComposite(o.getType())));
                if (refused[0] == null && comparesComposite) {
                    refused[0] = COMPOSITE + "the sub-query comparison " + subQuery.getKind();
                }
                if (refused[0] == null && subQuery.getKind() != SqlKind.EXISTS) {
                    boolean untypedResult = subQuery.rel.getRowType().getFieldList().stream()
                            .anyMatch(f -> UntypedOperands.isUntyped(f.getType()));
                    boolean comparesUntyped = subQuery.getKind() != SqlKind.SCALAR_QUERY
                            && (untypedResult
                                    || subQuery.getOperands().stream()
                                            .anyMatch(o -> UntypedOperands.isUntyped(o.getType())));
                    if (comparesUntyped) refused[0] = "the sub-query comparison " + subQuery.getKind();
                }
                return super.visitSubQuery(subQuery);
            }
        });
        return refused[0];
    }

    /** Marks a refusal of a comparison of a list, map or structure ({@link #compositeRefusal}). */
    private static final String COMPOSITE = "composite:";

    /**
     * A comparison of a list, map or structure, which is refused, or null: Calcite does not type
     * every such column as {@code ANY}, and a DuckDB {@code STRUCT} compared with a sub-query's
     * gave no rows where the warehouse's comparison matches.
     */
    private static @Nullable String compositeRefusal(RexCall call) {
        SqlKind kind = call.getKind();
        boolean isComparison =
                kind.belongsTo(SqlKind.COMPARISON) || kind == SqlKind.SEARCH || EQUALITIES.contains(kind);
        if (!isComparison) return null;
        return call.getOperands().stream().anyMatch(o -> UntypedOperands.isComposite(o.getType()))
                ? COMPOSITE + "the comparison " + name(call)
                : null;
    }

    private static @Nullable String aggregateRefusal(Aggregate aggregate, AggregateCall call) {
        if (TYPE_FREE_AGGREGATES.contains(call.getAggregation().getKind())) return null;
        RelNode input = aggregate.getInput();
        for (int arg : call.getArgList()) {
            if (!UntypedOperands.isUntyped(
                    input.getRowType().getFieldList().get(arg).getType())) continue;
            String typeName = UntypedOperands.columnTypeName(input, arg);
            boolean isOrderedDatetime =
                    ORDER_AGGREGATES.contains(call.getAggregation().getKind())
                            && UntypedOperands.isDatetimeType(typeName);
            if (!UntypedOperands.isExactInteger(typeName) && !isOrderedDatetime) {
                return "the aggregate " + call.getAggregation().getName();
            }
        }
        return null;
    }

    /** What is refused about {@code call}, whose input refs refer to {@code node}'s inputs, or null. */
    private static @Nullable String callRefusal(RexCall call, RelNode node) {
        List<RexNode> operands = call.getOperands();
        if (operands.stream().noneMatch(o -> UntypedOperands.isUntyped(o.getType()))) return null;
        if (UntypedOperands.allUntypedAreExactIntegers(operands, node)) return null;
        if (call.getOperator() instanceof UntypedPassThrough) return null;
        SqlKind kind = call.getKind();
        switch (kind) {
            case CAST -> {
                RelDataType to = call.getType();
                return UntypedOperands.isUntyped(to) || SqlTypeFamily.CHARACTER.contains(to)
                        ? null
                        : "a CAST to " + to.getFullTypeString();
            }
            case IS_NULL, IS_NOT_NULL -> {
                return null;
            }
            case CASE, COALESCE -> {
                return UntypedOperands.isUntyped(call.getType()) ? null : "the conditional " + name(call);
            }
            case SEARCH -> {
                return UntypedText.isTextSearch(call, node) || UntypedOperands.comparesDatetimes(call, node)
                        ? null
                        : "the comparison IN";
            }
            case FLOOR, CEIL -> {
                return UntypedOperands.isDatetimeTruncation(call, node) ? null : "the function " + name(call);
            }
            case PLUS, MINUS -> {
                if (UntypedOperands.isDatetimeIntervalArithmetic(call, node)) return null;
                return "the arithmetic " + name(call);
            }
            default -> {
                boolean isComparison = kind.belongsTo(SqlKind.COMPARISON) || EQUALITIES.contains(kind);
                if (isComparison && UntypedOperands.comparesDatetimes(call, node)) return null;
                if (EQUALITIES.contains(kind)) {
                    if (UntypedOperands.comparesSameColumnType(call, node) || UntypedText.isTextEquality(call, node)) {
                        return null;
                    }
                    return "the comparison " + name(call);
                }
                if (kind.belongsTo(SqlKind.COMPARISON) || kind == SqlKind.LIKE || kind == SqlKind.SIMILAR) {
                    return "the comparison " + name(call);
                }
                if (SqlTypeUtil.isInterval(call.getType()) || kind.belongsTo(SqlKind.BINARY_ARITHMETIC)) {
                    return "the arithmetic " + name(call);
                }
                return "the function " + name(call);
            }
        }
    }

    private static @Nullable String refusedUnlessExempt(List<RexNode> operands, RelNode node, String refusal) {
        if (operands.stream().noneMatch(o -> UntypedOperands.isUntyped(o.getType()))) return null;
        return UntypedOperands.allUntypedAreExactIntegers(operands, node) ? null : refusal;
    }

    private static String name(RexCall call) {
        return call.getOperator().getName();
    }

    private static UnsupportedOperationException refuse(String refused, List<TableScan> scans) {
        if (refused.startsWith(COMPOSITE)) {
            return new UnsupportedOperationException("Cannot apply " + refused.substring(COMPOSITE.length())
                    + " to a column of a list, map or structure type: Ossie does not compare such values the way"
                    + " the warehouse does. Compare one of its elements or fields instead.");
        }
        Set<String> columns = new LinkedHashSet<>();
        for (TableScan scan : scans) {
            WarehouseTable table = scan.getTable().unwrap(WarehouseTable.class);
            List<String> name = scan.getTable().getQualifiedName();
            for (RelDataTypeField field : scan.getRowType().getFieldList()) {
                if (!UntypedOperands.isUntyped(field.getType())) continue;
                String typeName = table == null ? null : table.warehouseTypeName(field.getName());
                columns.add(name.get(name.size() - 1) + "." + field.getName()
                        + (typeName == null ? "" : " (" + typeName + ")"));
            }
        }
        return new UnsupportedOperationException("Cannot apply " + refused
                + " to a column whose warehouse type has no SQL type in Ossie: the warehouse's own rules for"
                + " that type would decide the result. Cast the column to VARCHAR first to use it as text."
                + (columns.isEmpty() ? "" : " Such columns here: " + String.join(", ", columns)));
    }
}
