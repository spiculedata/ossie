/*
 *   Copyright 2026 Spicule Ltd
 *   Apache License, Version 2.0.
 */
package bi.saiku.ossie.sql.internal;

import bi.saiku.ossie.sql.OssieSql2026Rewriter.TargetEngine;
import java.util.Map;
import org.apache.calcite.config.CalciteConnectionConfig;
import org.apache.calcite.plan.RelOptTable;
import org.apache.calcite.rel.RelNode;
import org.apache.calcite.rel.type.RelDataType;
import org.apache.calcite.rel.type.RelDataTypeFactory;
import org.apache.calcite.rel.type.RelDataTypeField;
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
 * <p>A column the JDBC adapter types as {@code ANY} is given its type where it is known exactly
 * ({@link UntypedColumns}): MySQL's {@code TEXT} as {@code VARCHAR}, MySQL's
 * {@code DECIMAL UNSIGNED} as {@code DECIMAL}. The uses of a column that stays {@code ANY} are
 * checked by {@link UntypedColumnUses}.
 */
final class WarehouseTable implements TranslatableTable, Wrapper {

    private final TranslatableTable table;
    private final boolean requiresOssieTypeSystem;
    private final boolean charAsVarchar;
    private final Map<String, SqlTypeName> columnTypes;
    private final UntypedColumns untypedColumns;

    /**
     * @param table the warehouse's JDBC table
     * @param requiresOssieTypeSystem whether the document needs {@link OssieTypeSystem} on the
     *     connection ({@code 0.3.0.dev0})
     * @param charAsVarchar whether {@code CHAR(n)} columns are exposed as {@code VARCHAR(n)}
     * @param columnTypes the type of each column (by name) that the JDBC table reads as {@code ANY}
     *     but whose type is known ({@link DuckDbUnsignedColumns})
     * @param untypedColumns the known types of the columns the JDBC table types as {@code ANY},
     *     and the warehouse's names of its column types
     */
    WarehouseTable(
            TranslatableTable table,
            boolean requiresOssieTypeSystem,
            boolean charAsVarchar,
            Map<String, SqlTypeName> columnTypes,
            UntypedColumns untypedColumns) {
        this.table = table;
        this.requiresOssieTypeSystem = requiresOssieTypeSystem;
        this.charAsVarchar = charAsVarchar;
        this.columnTypes = columnTypes;
        this.untypedColumns = untypedColumns;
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
        RelDataType rowType = withKnownTypes(withColumnTypes(table.getRowType(typeFactory), typeFactory), typeFactory);
        return charAsVarchar ? withCharAsVarchar(rowType, typeFactory) : rowType;
    }

    /** {@code rowType} with each {@code ANY} column that {@link #columnTypes} names given its type. */
    private RelDataType withColumnTypes(RelDataType rowType, RelDataTypeFactory typeFactory) {
        if (columnTypes.isEmpty()) return rowType;
        RelDataTypeFactory.Builder builder = typeFactory.builder();
        for (RelDataTypeField field : rowType.getFieldList()) {
            RelDataType type = field.getType();
            SqlTypeName known = columnTypes.get(field.getName());
            if (known != null && type.getSqlTypeName() == SqlTypeName.ANY) {
                type = typeFactory.createTypeWithNullability(typeFactory.createSqlType(known), type.isNullable());
            }
            builder.add(field.getName(), type);
        }
        return builder.build();
    }

    /** {@code rowType} with each {@code ANY} column whose type is known given it. */
    private RelDataType withKnownTypes(RelDataType rowType, RelDataTypeFactory typeFactory) {
        if (!untypedColumns.hasKnownTypes()) return rowType;
        RelDataTypeFactory.Builder builder = typeFactory.builder();
        for (RelDataTypeField field : rowType.getFieldList()) {
            RelDataType type = field.getType();
            RelDataType known = type.getSqlTypeName() == SqlTypeName.ANY
                    ? untypedColumns.typeOf(field.getName(), type, typeFactory)
                    : null;
            builder.add(field.getName(), known != null ? known : type);
        }
        return builder.build();
    }

    /** The warehouse's name for {@code column}'s type, or null when it is not known. */
    @Nullable
    String warehouseTypeName(String column) {
        return untypedColumns.typeName(column);
    }

    /** The warehouse this table is read from, as far as its untyped columns are concerned. */
    TargetEngine warehouseEngine() {
        return untypedColumns.engine();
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
