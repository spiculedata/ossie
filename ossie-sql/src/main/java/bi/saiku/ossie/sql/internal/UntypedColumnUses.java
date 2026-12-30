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
import org.apache.calcite.rel.RelVisitor;
import org.apache.calcite.rel.core.TableScan;
import org.apache.calcite.rel.type.RelDataType;
import org.apache.calcite.rel.type.RelDataTypeField;
import org.apache.calcite.rex.RexCall;
import org.apache.calcite.rex.RexNode;
import org.apache.calcite.rex.RexShuttle;
import org.apache.calcite.runtime.Hook;
import org.apache.calcite.sql.SqlKind;
import org.apache.calcite.sql.type.SqlTypeFamily;
import org.apache.calcite.sql.type.SqlTypeName;
import org.apache.calcite.sql.type.SqlTypeUtil;

/**
 * Refuses a cast, comparison or arithmetic on a value Calcite types as {@code ANY}: a warehouse
 * column whose type has no Calcite type ({@link UntypedColumns}). Calcite cannot check such an
 * operation, so it went to the warehouse as written and the warehouse's rules for its own type
 * decided the result: MySQL cast the {@code JSON} value {@code "7abc"} to the integer 7, H2 cast
 * an {@code ENUM} value to its position, Postgres added 1 to an {@code inet}. Each of those was a
 * value with no error.
 *
 * <p>Refused, with a message naming the table's untyped columns:
 *
 * <ul>
 *   <li>a {@code CAST} of such a value to any type but a character type. A cast to {@code VARCHAR}
 *       or {@code CHAR} is allowed: it is how such a column is read as text, which the other
 *       operations then treat as any text;
 *   <li>a comparison ({@code =}, {@code <>}, {@code <}, {@code <=}, {@code >}, {@code >=}, {@code
 *       IS [NOT] DISTINCT FROM}, {@code LIKE}, {@code SIMILAR TO}) of such a value with a value
 *       Calcite types. Two untyped values (the keys of a join between two such columns) are
 *       compared by the warehouse under one type, and are allowed;
 *   <li>arithmetic ({@code +}, {@code -}, {@code *}, {@code /}, {@code MOD}, unary {@code -}) with
 *       such a value, but for the addition or subtraction of an interval: a time zone or DuckDB
 *       {@code TIMESTAMP_MS} column plus {@code INTERVAL '1' HOUR} is the warehouse's datetime
 *       arithmetic, whose result Ossie's DATE_TRUNC tests already pin.
 * </ul>
 *
 * <p>Reading, grouping, sorting and counting such a column is unchanged. The check runs on every
 * statement Calcite converts, through the global {@link Hook#CONVERTED}, and acts only on a
 * statement that reads a table of the warehouse sub-schema ({@link WarehouseTable}), so it changes
 * nothing for other Calcite connections in the same JVM.
 */
final class UntypedColumnUses {

    private static final AtomicBoolean INSTALLED = new AtomicBoolean();

    private UntypedColumnUses() {}

    /** Registers the check once per JVM. */
    static void install() {
        if (!INSTALLED.compareAndSet(false, true)) return;
        Hook.CONVERTED.add((Consumer<Object>) rel -> {
            if (rel instanceof RelNode node) check(node);
        });
    }

    /**
     * Throws when {@code rel}, which reads a warehouse table, casts, compares or computes with an
     * untyped value.
     *
     * @throws UnsupportedOperationException naming the refused operation and the untyped columns
     *     of the tables {@code rel} reads
     */
    static void check(RelNode rel) {
        List<TableScan> scans = warehouseScans(rel);
        if (scans.isEmpty()) return;
        RexShuttle refuser = new RexShuttle() {
            @Override
            public RexNode visitCall(RexCall call) {
                String refused = refusal(call);
                if (refused != null) throw refuse(refused, scans);
                return super.visitCall(call);
            }
        };
        new RelVisitor() {
            @Override
            public void visit(RelNode node, int ordinal, RelNode parent) {
                node.accept(refuser);
                super.visit(node, ordinal, parent);
            }
        }.go(rel);
    }

    private static List<TableScan> warehouseScans(RelNode rel) {
        List<TableScan> scans = new ArrayList<>();
        new RelVisitor() {
            @Override
            public void visit(RelNode node, int ordinal, RelNode parent) {
                if (node instanceof TableScan scan && scan.getTable().unwrap(WarehouseTable.class) != null) {
                    scans.add(scan);
                }
                super.visit(node, ordinal, parent);
            }
        }.go(rel);
        return scans;
    }

    /** What is refused about {@code call}, or null when nothing is. */
    private static String refusal(RexCall call) {
        SqlKind kind = call.getKind();
        if (kind == SqlKind.CAST) {
            RelDataType from = call.getOperands().get(0).getType();
            RelDataType to = call.getType();
            if (isUntyped(from) && !isUntyped(to) && !SqlTypeFamily.CHARACTER.contains(to)) {
                return "a CAST to " + to.getFullTypeString();
            }
            return null;
        }
        if (kind.belongsTo(SqlKind.COMPARISON) || kind == SqlKind.LIKE || kind == SqlKind.SIMILAR) {
            boolean anyUntyped = call.getOperands().stream().anyMatch(o -> isUntyped(o.getType()));
            boolean allUntyped = call.getOperands().stream().allMatch(o -> isUntyped(o.getType()));
            return anyUntyped && !allUntyped
                    ? "the comparison " + call.getOperator().getName()
                    : null;
        }
        if (isArithmetic(kind)
                && call.getOperands().stream().anyMatch(o -> isUntyped(o.getType()))
                && call.getOperands().stream().noneMatch(o -> SqlTypeUtil.isInterval(o.getType()))) {
            return "the arithmetic " + call.getOperator().getName();
        }
        return null;
    }

    private static boolean isArithmetic(SqlKind kind) {
        return switch (kind) {
            case PLUS, MINUS, TIMES, DIVIDE, MOD, MINUS_PREFIX, PLUS_PREFIX -> true;
            default -> false;
        };
    }

    private static boolean isUntyped(RelDataType type) {
        return type.getSqlTypeName() == SqlTypeName.ANY;
    }

    private static UnsupportedOperationException refuse(String refused, List<TableScan> scans) {
        Set<String> columns = new LinkedHashSet<>();
        for (TableScan scan : scans) {
            WarehouseTable table = scan.getTable().unwrap(WarehouseTable.class);
            List<String> name = scan.getTable().getQualifiedName();
            for (RelDataTypeField field : scan.getRowType().getFieldList()) {
                if (!isUntyped(field.getType())) continue;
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
