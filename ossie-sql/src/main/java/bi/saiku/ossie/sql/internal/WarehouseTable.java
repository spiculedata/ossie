/*
 *   Copyright 2026 Spicule Ltd
 *   Apache License, Version 2.0.
 */
package bi.saiku.ossie.sql.internal;

import org.apache.calcite.config.CalciteConnectionConfig;
import org.apache.calcite.plan.RelOptTable;
import org.apache.calcite.rel.RelNode;
import org.apache.calcite.rel.type.RelDataType;
import org.apache.calcite.rel.type.RelDataTypeFactory;
import org.apache.calcite.schema.Schema;
import org.apache.calcite.schema.Statistic;
import org.apache.calcite.schema.TranslatableTable;
import org.apache.calcite.schema.Wrapper;
import org.apache.calcite.sql.SqlCall;
import org.apache.calcite.sql.SqlNode;
import org.checkerframework.checker.nullness.qual.Nullable;

/**
 * A source table of the model as the hidden warehouse sub-schema ({@link ModelTablesJdbcSchema})
 * exposes it: the warehouse's JDBC table, which every dataset, metric view, relationship view and
 * raw SQL query over the model reads.
 *
 * <p>For a {@code 0.3.0.dev0} document the table is read only on a connection whose type system
 * derives types as {@link OssieTypeSystem} does. {@link bi.saiku.ossie.sql.OssieEngine} connections
 * always have it; a connection opened over {@link OssieSchemaFactory} has it only when opened with
 * {@link OssieSchemaFactory#connectionProperties}. Without it, {@code AVG} of an integer column
 * would be truncated or rounded to an integer depending on the warehouse, so such a query fails
 * with a message naming the property instead.
 */
final class WarehouseTable implements TranslatableTable, Wrapper {

    private final TranslatableTable table;
    private final boolean requiresOssieTypeSystem;

    /**
     * @param table the warehouse's JDBC table
     * @param requiresOssieTypeSystem whether the document needs {@link OssieTypeSystem} on the
     *     connection ({@code 0.3.0.dev0})
     */
    WarehouseTable(TranslatableTable table, boolean requiresOssieTypeSystem) {
        this.table = table;
        this.requiresOssieTypeSystem = requiresOssieTypeSystem;
    }

    @Override
    public RelDataType getRowType(RelDataTypeFactory typeFactory) {
        if (requiresOssieTypeSystem && !OssieTypeSystem.derivesTypesOf(typeFactory)) {
            throw new IllegalStateException("This Ossie 0.3.0.dev0 document needs the Calcite connection property "
                    + OssieSchemaFactory.TYPE_SYSTEM_PROPERTY + "=" + OssieSchemaFactory.TYPE_SYSTEM
                    + " (see OssieSchemaFactory.connectionProperties); without it AVG and DECIMAL results would"
                    + " differ from OssieEngine's");
        }
        return table.getRowType(typeFactory);
    }

    @Override
    public RelNode toRel(RelOptTable.ToRelContext context, RelOptTable relOptTable) {
        return table.toRel(context, relOptTable);
    }

    @Override
    public Statistic getStatistic() {
        return table.getStatistic();
    }

    @Override
    public Schema.TableType getJdbcTableType() {
        return table.getJdbcTableType();
    }

    @Override
    public boolean isRolledUp(String column) {
        return table.isRolledUp(column);
    }

    @Override
    public boolean rolledUpColumnValidInsideAgg(
            String column, SqlCall call, @Nullable SqlNode parent, @Nullable CalciteConnectionConfig config) {
        return table.rolledUpColumnValidInsideAgg(column, call, parent, config);
    }

    @Override
    public <C extends Object> @Nullable C unwrap(Class<C> aClass) {
        if (aClass.isInstance(this)) return aClass.cast(this);
        return table instanceof Wrapper wrapper ? wrapper.unwrap(aClass) : null;
    }

    @Override
    public String toString() {
        return "WarehouseTable{" + table + "}";
    }
}
