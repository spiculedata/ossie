/*
 *   Copyright 2026 Spicule Ltd
 *   Apache License, Version 2.0.
 */
package bi.saiku.ossie.sql.internal;

import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;
import org.apache.calcite.rel.RelNode;
import org.apache.calcite.rel.RelVisitor;
import org.apache.calcite.rel.core.TableModify;
import org.apache.calcite.runtime.Hook;
import org.apache.calcite.schema.Table;

/**
 * Refuses INSERT, UPDATE, DELETE and MERGE into the tables of an Ossie connection: the source
 * tables of the hidden warehouse sub-schema ({@link WarehouseTable}) and the model's dataset,
 * metric and relationship tables. Calcite's JDBC adapter would otherwise push a modification of a
 * warehouse table down to the warehouse.
 *
 * <p>The check runs on every statement Calcite converts, through the global {@link Hook#CONVERTED},
 * and acts only on a modification whose target is one of those tables, so it changes nothing for
 * other Calcite connections in the same JVM.
 */
final class ReadOnlyTables {

    /** Ends the message of a refused modification of the warehouse sub-schema. */
    static final String WAREHOUSE_READ_ONLY = "the Ossie warehouse sub-schema is read-only";

    /** Ends the message of a refused modification of a model table. */
    static final String MODEL_READ_ONLY = "Ossie model tables are read-only";

    private static final AtomicBoolean INSTALLED = new AtomicBoolean();

    private ReadOnlyTables() {}

    /** Registers the check once per JVM. */
    static void install() {
        if (!INSTALLED.compareAndSet(false, true)) return;
        Hook.CONVERTED.add((Consumer<Object>) rel -> {
            if (rel instanceof RelNode node) check(node);
        });
    }

    /** Throws when {@code rel} modifies a table of an Ossie connection. */
    static void check(RelNode rel) {
        new RelVisitor() {
            @Override
            public void visit(RelNode node, int ordinal, RelNode parent) {
                if (node instanceof TableModify modify) refuse(modify);
                super.visit(node, ordinal, parent);
            }
        }.go(rel);
    }

    private static void refuse(TableModify modify) {
        Table table = modify.getTable().unwrap(Table.class);
        if (!(table instanceof WarehouseTable
                || table instanceof OssieDatasetTable
                || table instanceof OssieMetricViewTable
                || table instanceof OssieRelationshipViewTable)) {
            return;
        }
        List<String> name = modify.getTable().getQualifiedName();
        String reason = isWarehouseSchema(name.get(0)) ? WAREHOUSE_READ_ONLY : MODEL_READ_ONLY;
        throw new UnsupportedOperationException(
                "Cannot run " + modify.getOperation() + " on " + String.join(".", name) + ": " + reason);
    }

    /** Whether {@code schema} is named as {@link OssieConnections#warehouseSchemaName} names one. */
    private static boolean isWarehouseSchema(String schema) {
        return schema.startsWith("__") && schema.endsWith("_jdbc");
    }
}
