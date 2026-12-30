/*
 *   Copyright 2026 Spicule Ltd
 *   Apache License, Version 2.0.
 */
package bi.saiku.ossie.sql.internal;

import bi.saiku.ossie.sql.OssieSql2026Rewriter.TargetEngine;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.apache.calcite.adapter.jdbc.JdbcTable;
import org.apache.calcite.config.CalciteConnectionConfig;
import org.apache.calcite.plan.RelOptTable;
import org.apache.calcite.rel.RelNode;
import org.apache.calcite.rel.logical.LogicalProject;
import org.apache.calcite.rel.type.RelDataType;
import org.apache.calcite.rel.type.RelDataTypeFactory;
import org.apache.calcite.rel.type.RelDataTypeField;
import org.apache.calcite.rex.RexBuilder;
import org.apache.calcite.rex.RexNode;
import org.apache.calcite.schema.Schema;
import org.apache.calcite.schema.Statistic;
import org.apache.calcite.schema.TranslatableTable;
import org.apache.calcite.schema.Wrapper;
import org.apache.calcite.sql.SqlCall;
import org.apache.calcite.sql.SqlNode;
import org.apache.calcite.sql.type.SqlTypeName;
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
 *
 * <p>On MySQL and MariaDB ({@link #exposesCharAsVarchar}) a fixed-width {@code CHAR(n)} column is
 * exposed as {@code VARCHAR(n)}. Calcite compares a {@code CHAR(n)} column with string literals
 * padded with spaces to {@code n} characters ({@code c IN ('EAST    ')}). MySQL returns CHAR values
 * without trailing spaces and its default collations (utf8mb4_0900_*) compare trailing spaces, so
 * such a filter matched no rows. As {@code VARCHAR(n)}, literals reach MySQL as written and it
 * applies its own {@code CHAR} rules, as in SQL run on it directly; values come back without
 * trailing spaces, as MySQL returns them. Other warehouses keep {@code CHAR}, whose padded
 * literals they compare as {@code CHAR}: Postgres and H2 ignore trailing spaces there, and H2
 * would not match an IN list of unpadded values with a {@code CHAR} column at all.
 *
 * <p>DECIMAL columns keep the precision the warehouse declares, up to the connection's limit
 * ({@link WarehouseDecimals}). A query that reads a column the connection cannot type exactly fails
 * while it is planned ({@link #toRel}, {@link UntypedGuard}); other queries over the table run as
 * before.
 */
final class WarehouseTable implements TranslatableTable, Wrapper {

    private final TranslatableTable table;
    private final boolean requiresOssieTypeSystem;
    private final boolean charAsVarchar;
    private final boolean castsClampDecimals;
    private final WarehouseDecimals.Cache declaredDecimals;

    /**
     * @param table the warehouse's JDBC table
     * @param requiresOssieTypeSystem whether the document needs {@link OssieTypeSystem} on the
     *     connection ({@code 0.3.0.dev0})
     * @param charAsVarchar whether {@code CHAR(n)} columns are exposed as {@code VARCHAR(n)}
     * @param castsClampDecimals whether the warehouse's {@code CAST} to a narrower DECIMAL clamps
     *     the value instead of failing ({@link #castsClampDecimals(TargetEngine)})
     * @param declaredDecimals the schema's cache of declared DECIMAL column types
     */
    WarehouseTable(
            TranslatableTable table,
            boolean requiresOssieTypeSystem,
            boolean charAsVarchar,
            boolean castsClampDecimals,
            WarehouseDecimals.Cache declaredDecimals) {
        this.table = table;
        this.requiresOssieTypeSystem = requiresOssieTypeSystem;
        this.charAsVarchar = charAsVarchar;
        this.castsClampDecimals = castsClampDecimals;
        this.declaredDecimals = declaredDecimals;
    }

    /** Whether {@code engine}'s {@code CAST} to a narrower DECIMAL clamps instead of failing (MySQL). */
    static boolean castsClampDecimals(TargetEngine engine) {
        return engine == TargetEngine.MYSQL;
    }

    /** Whether tables of {@code engine} expose {@code CHAR(n)} columns as {@code VARCHAR(n)}. */
    static boolean exposesCharAsVarchar(TargetEngine engine) {
        return engine == TargetEngine.MYSQL;
    }

    @Override
    public RelDataType getRowType(RelDataTypeFactory typeFactory) {
        if (requiresOssieTypeSystem && !OssieTypeSystem.derivesTypesOf(typeFactory)) {
            throw new IllegalStateException("This Ossie 0.3.0.dev0 document needs the Calcite connection property "
                    + OssieSchemaFactory.TYPE_SYSTEM_PROPERTY + "=" + OssieSchemaFactory.TYPE_SYSTEM
                    + " (see OssieSchemaFactory.connectionProperties); without it AVG and DECIMAL results would"
                    + " differ from OssieEngine's");
        }
        RelDataType rowType;
        try {
            rowType = table.getRowType(typeFactory);
        } catch (RuntimeException e) {
            // Calcite 1.41 itself rejects a DECIMAL column without a precision
            if (table instanceof JdbcTable jdbcTable) {
                throw WarehouseDecimals.explain(e, jdbcTable, typeFactory, declaredDecimals);
            }
            throw e;
        }
        if (table instanceof JdbcTable jdbcTable) {
            rowType = WarehouseDecimals.exact(rowType, jdbcTable, typeFactory, castsClampDecimals, declaredDecimals);
        }
        return charAsVarchar ? withCharAsVarchar(rowType, typeFactory) : rowType;
    }

    private static RelDataType withCharAsVarchar(RelDataType rowType, RelDataTypeFactory typeFactory) {
        if (rowType.getFieldList().stream().noneMatch(f -> isChar(f.getType()))) return rowType;
        RelDataTypeFactory.Builder builder = typeFactory.builder();
        for (RelDataTypeField field : rowType.getFieldList()) {
            RelDataType type = field.getType();
            builder.add(field.getName(), isChar(type) ? varchar(type, typeFactory) : type);
        }
        return builder.build();
    }

    private static boolean isChar(RelDataType type) {
        return type.getSqlTypeName() == SqlTypeName.CHAR;
    }

    /** {@code VARCHAR} of the same length, character set, collation and nullability as {@code type}. */
    private static RelDataType varchar(RelDataType type, RelDataTypeFactory typeFactory) {
        RelDataType varchar = typeFactory.createSqlType(SqlTypeName.VARCHAR, type.getPrecision());
        if (type.getCharset() != null && type.getCollation() != null) {
            varchar = typeFactory.createTypeWithCharsetAndCollation(varchar, type.getCharset(), type.getCollation());
        }
        return typeFactory.createTypeWithNullability(varchar, type.isNullable());
    }

    /**
     * The warehouse table's scan, with each column the connection cannot type exactly projected
     * through {@link UntypedGuard}: a query that reads such a column fails while it is planned, with
     * an error naming the column, and Calcite trims the projection away from queries that do not.
     */
    @Override
    public RelNode toRel(RelOptTable.ToRelContext context, RelOptTable relOptTable) {
        RelNode scan = table.toRel(context, relOptTable);
        if (!(table instanceof JdbcTable jdbcTable)) return scan;
        RelDataType rowType = scan.getRowType();
        Map<String, String> untyped = WarehouseDecimals.untyped(
                rowType, jdbcTable, scan.getCluster().getTypeFactory(), castsClampDecimals, declaredDecimals);
        if (untyped.isEmpty()) return scan;
        RexBuilder rexBuilder = scan.getCluster().getRexBuilder();
        List<RexNode> projects = new ArrayList<>();
        for (RelDataTypeField field : rowType.getFieldList()) {
            RexNode column = rexBuilder.makeInputRef(scan, field.getIndex());
            String failure = untyped.get(field.getName());
            projects.add(failure == null ? column : UntypedGuard.guard(rexBuilder, column, failure));
        }
        return LogicalProject.create(scan, List.of(), projects, rowType.getFieldNames(), Set.of());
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
