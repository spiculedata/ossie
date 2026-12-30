/*
 *   Copyright 2026 Spicule Ltd
 *   Apache License, Version 2.0.
 */
package bi.saiku.ossie.sql.internal;

import bi.saiku.ossie.sql.OssieSql2026Rewriter.TargetEngine;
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
 * <p>On H2, DuckDB, Postgres and MySQL / MariaDB a time or timestamp column that can hold more
 * than milliseconds is read as {@code FLOOR(col TO MILLISECOND)} ({@link MillisecondTruncation}),
 * pushed down with the scan. Calcite holds times and timestamps in milliseconds; read at full
 * precision, the warehouse compared, grouped and joined microseconds while Calcite returned and
 * compared milliseconds, so a returned value did not always filter back to its row.
 */
final class WarehouseTable implements TranslatableTable, Wrapper {

    private final TranslatableTable table;
    private final boolean requiresOssieTypeSystem;
    private final boolean charAsVarchar;
    private final boolean widensTemporalPrecision;
    private final boolean truncatesToMilliseconds;
    private final TargetEngine engine;
    private final MillisecondTruncation.TemporalColumns temporalColumns;

    /**
     * @param table the warehouse's JDBC table
     * @param requiresOssieTypeSystem whether the document needs {@link OssieTypeSystem} on the
     *     connection ({@code 0.3.0.dev0})
     * @param engine the warehouse, which decides whether {@code CHAR(n)} columns are exposed as
     *     {@code VARCHAR(n)} ({@link #exposesCharAsVarchar}) and whether timestamp and time
     *     precisions are widened ({@link #widensTemporalPrecision})
     * @param temporalColumns the fractional second digits of the table's time and timestamp
     *     columns; one that holds more than milliseconds is read truncated to them ({@link
     *     MillisecondTruncation})
     */
    WarehouseTable(
            TranslatableTable table,
            boolean requiresOssieTypeSystem,
            TargetEngine engine,
            MillisecondTruncation.TemporalColumns temporalColumns) {
        this.table = table;
        this.requiresOssieTypeSystem = requiresOssieTypeSystem;
        this.charAsVarchar = exposesCharAsVarchar(engine);
        this.widensTemporalPrecision = widensTemporalPrecision(engine);
        this.truncatesToMilliseconds = engine != TargetEngine.OTHER;
        this.engine = engine;
        this.temporalColumns = temporalColumns;
    }

    /**
     * Whether {@code TIMESTAMP} and {@code TIME} columns of {@code engine} are exposed with the
     * connection's largest precision (milliseconds, in Calcite's type systems).
     *
     * <p>DuckDB's JDBC driver reports no fractional digits for its microsecond {@code TIMESTAMP},
     * and MySQL Connector/J reports none for {@code DATETIME(6)} or {@code TIME(6)}, so Calcite types
     * such a column as {@code TIMESTAMP(0)}. Compared with a literal that has milliseconds, the
     * column was then cast up: on DuckDB to {@code TIMESTAMP(3)}, which truncates the stored
     * microseconds ({@code ts = TIMESTAMP '... .123'} also matched {@code .123456}), and on MySQL to
     * {@code DATETIME}, which rounds them to whole seconds (no row matched). With the column at
     * Calcite's largest precision the literal is compared with the stored value as it is. Postgres
     * and H2 report the column's fractional digits.
     */
    static boolean widensTemporalPrecision(TargetEngine engine) {
        return engine == TargetEngine.DUCKDB || engine == TargetEngine.MYSQL;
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
        RelDataType rowType = table.getRowType(typeFactory);
        if (widensTemporalPrecision) rowType = withWidestTemporalPrecision(rowType, typeFactory);
        return charAsVarchar ? withCharAsVarchar(rowType, typeFactory) : rowType;
    }

    private static RelDataType withWidestTemporalPrecision(RelDataType rowType, RelDataTypeFactory typeFactory) {
        if (rowType.getFieldList().stream().noneMatch(f -> isNarrowTemporal(f.getType(), typeFactory))) {
            return rowType;
        }
        RelDataTypeFactory.Builder builder = typeFactory.builder();
        for (RelDataTypeField field : rowType.getFieldList()) {
            RelDataType type = field.getType();
            builder.add(field.getName(), isNarrowTemporal(type, typeFactory) ? widest(type, typeFactory) : type);
        }
        return builder.build();
    }

    /** A {@code TIMESTAMP} or {@code TIME} column below the type system's largest precision. */
    private static boolean isNarrowTemporal(RelDataType type, RelDataTypeFactory typeFactory) {
        SqlTypeName name = type.getSqlTypeName();
        if (name != SqlTypeName.TIMESTAMP && name != SqlTypeName.TIME) return false;
        return type.getPrecision() < typeFactory.getTypeSystem().getMaxPrecision(name);
    }

    private static RelDataType widest(RelDataType type, RelDataTypeFactory typeFactory) {
        SqlTypeName name = type.getSqlTypeName();
        RelDataType widest =
                typeFactory.createSqlType(name, typeFactory.getTypeSystem().getMaxPrecision(name));
        return typeFactory.createTypeWithNullability(widest, type.isNullable());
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
        RelNode scan = table.toRel(context, relOptTable);
        return truncatesToMilliseconds ? MillisecondTruncation.truncatedScan(scan, engine, temporalColumns) : scan;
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
