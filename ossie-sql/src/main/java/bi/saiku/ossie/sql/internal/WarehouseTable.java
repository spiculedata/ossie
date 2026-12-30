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
 * <p>The table is read only on a connection whose type system derives types as {@link
 * OssieTypeSystem} does, whatever the document's version. {@link bi.saiku.ossie.sql.OssieEngine}
 * connections always have it; a connection opened over {@link OssieSchemaFactory} has it only when
 * opened with {@link OssieSchemaFactory#connectionProperties}. Without it, {@code AVG} of an integer
 * column would be truncated or rounded to an integer depending on the warehouse (Postgres and H2
 * truncate, MySQL and DuckDB round), so such a query fails with a message naming the property
 * instead.
 *
 * <p>On MySQL and MariaDB a fixed-width {@code CHAR(n)} column is
 * exposed as {@code VARCHAR(n)}. Calcite compares a {@code CHAR(n)} column with string literals
 * padded with spaces to {@code n} characters ({@code c IN ('EAST    ')}). MySQL returns CHAR values
 * without trailing spaces and its default collations (utf8mb4_0900_*) compare trailing spaces, so
 * such a filter matched no rows. As {@code VARCHAR(n)}, literals reach MySQL as written and it
 * applies its own {@code CHAR} rules, as in SQL run on it directly; values come back without
 * trailing spaces, as MySQL returns them. Other warehouses keep {@code CHAR}, whose padded
 * literals they compare as {@code CHAR}: Postgres and H2 ignore trailing spaces there, and H2
 * would not match an IN list of unpadded values with a {@code CHAR} column at all.
 *
 * <p>On DuckDB a {@code VARCHAR} column is exposed as {@code VARCHAR} of the type system's longest
 * length, whatever length the driver reports. DuckDB has no VARCHAR lengths (a column declared
 * {@code VARCHAR(3)} keeps {@code 'abcd'}) and its driver reports 0, which Calcite read as {@code
 * VARCHAR(0)}: it then compared the column with a literal of length n as {@code CAST(col AS
 * VARCHAR(n))}, a cast that a truncating cast ({@link VarcharLength}) would turn into a wrong
 * answer, and an explicit {@code CAST(col AS VARCHAR(n))} looked like no truncation. With no length
 * at all, Calcite types the literals of a range as padded {@code CHAR} ({@code v >= 'a '}) and
 * drops a shortening cast nested in another. With the longest length, literals stay as written and
 * no cast is added to compare the column.
 *
 * <p>DECIMAL columns keep the precision the warehouse declares, up to the connection's limit
 * ({@link WarehouseDecimals}). A query that reads a column the connection cannot type exactly fails
 * while it is planned ({@link #toRel}, {@link UntypedGuard}); other queries over the table run as
 * before.
 *
 * <p>A column the JDBC adapter types as {@code ANY} is given its type where it is known exactly
 * ({@link UntypedColumns}): MySQL's {@code TEXT} as {@code VARCHAR}, MySQL's
 * {@code DECIMAL UNSIGNED} as {@code DECIMAL}. The uses of a column that stays {@code ANY} are
 * checked by {@link UntypedColumnUses}.
 *
 * <p>On H2, DuckDB, Postgres and MySQL / MariaDB a time or timestamp column that can hold more
 * than milliseconds is read as {@code FLOOR(col TO MILLISECOND)} ({@link MillisecondTruncation}),
 * pushed down with the scan. Calcite holds times and timestamps in milliseconds; read at full
 * precision, the warehouse compared, grouped and joined microseconds while Calcite returned and
 * compared milliseconds, so a returned value did not always filter back to its row.
 */
final class WarehouseTable implements TranslatableTable, Wrapper {

    private final TranslatableTable table;
    private final TargetEngine engine;
    private final Map<String, SqlTypeName> columnTypes;
    private final WarehouseDecimals.Cache declaredDecimals;
    private final UntypedColumns untypedColumns;
    private final MillisecondTruncation.TemporalColumns temporalColumns;

    /**
     * @param table the warehouse's JDBC table
     * @param engine the warehouse, which decides how character columns are exposed
     * @param columnTypes the type of each column (by name) that the JDBC table reads as {@code ANY}
     *     but whose type is known ({@link DuckDbUnsignedColumns})
     * @param declaredDecimals the schema's cache of declared DECIMAL column types
     * @param untypedColumns the known types of the columns the JDBC table types as {@code ANY},
     *     and the warehouse's names of its column types
     * @param temporalColumns the fractional second digits of the table's time and timestamp columns;
     *     one that holds more than milliseconds is read truncated to them ({@link
     *     MillisecondTruncation})
     */
    WarehouseTable(
            TranslatableTable table,
            TargetEngine engine,
            Map<String, SqlTypeName> columnTypes,
            WarehouseDecimals.Cache declaredDecimals,
            UntypedColumns untypedColumns,
            MillisecondTruncation.TemporalColumns temporalColumns) {
        this.table = table;
        this.engine = engine;
        this.columnTypes = columnTypes;
        this.declaredDecimals = declaredDecimals;
        this.untypedColumns = untypedColumns;
        this.temporalColumns = temporalColumns;
    }

    @Override
    public RelDataType getRowType(RelDataTypeFactory typeFactory) {
        if (!OssieTypeSystem.derivesTypesOf(typeFactory)) {
            throw new IllegalStateException("An Ossie document needs the Calcite connection property "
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
            rowType = WarehouseDecimals.exact(rowType, jdbcTable, typeFactory, declaredDecimals);
        }
        rowType =
                UnsignedColumns.signed(withKnownTypes(withColumnTypes(rowType, typeFactory), typeFactory), typeFactory);
        if (widensTemporalPrecision(engine)) rowType = withWidestTemporalPrecision(rowType, typeFactory);
        return withVarchars(rowType, typeFactory);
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
        if (!untypedColumns.hasOwnTypes()) return rowType;
        RelDataTypeFactory.Builder builder = typeFactory.builder();
        for (RelDataTypeField field : rowType.getFieldList()) {
            RelDataType type = field.getType();
            RelDataType known = type.getSqlTypeName() == SqlTypeName.ANY
                    ? untypedColumns.typeOf(field.getName(), type, typeFactory)
                    : null;
            if (untypedColumns.isMistyped(field.getName())) {
                known = typeFactory.createTypeWithNullability(
                        typeFactory.createSqlType(SqlTypeName.ANY), type.isNullable());
            }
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

    /** {@code rowType} with the character columns {@link #isRetyped} names exposed as {@link #varchar}. */
    private RelDataType withVarchars(RelDataType rowType, RelDataTypeFactory typeFactory) {
        if (rowType.getFieldList().stream().noneMatch(f -> isRetyped(f.getType()))) return rowType;
        RelDataTypeFactory.Builder builder = typeFactory.builder();
        for (RelDataTypeField field : rowType.getFieldList()) {
            RelDataType type = field.getType();
            builder.add(field.getName(), isRetyped(type) ? varchar(type, typeFactory) : type);
        }
        return builder.build();
    }

    /**
     * Whether a column of {@code type} is exposed as another {@code VARCHAR}: a {@code CHAR(n)}
     * column on MySQL, a {@code VARCHAR} column on DuckDB.
     */
    private boolean isRetyped(RelDataType type) {
        return switch (engine) {
            case MYSQL -> type.getSqlTypeName() == SqlTypeName.CHAR;
            case DUCKDB -> type.getSqlTypeName() == SqlTypeName.VARCHAR;
            default -> false;
        };
    }

    /**
     * {@code VARCHAR} of the same character set, collation and nullability as {@code type}: of the
     * same length on MySQL, of the longest length on DuckDB.
     */
    private RelDataType varchar(RelDataType type, RelDataTypeFactory typeFactory) {
        RelDataType varchar = engine == TargetEngine.DUCKDB
                ? typeFactory.createSqlType(
                        SqlTypeName.VARCHAR, typeFactory.getTypeSystem().getMaxPrecision(SqlTypeName.VARCHAR))
                : typeFactory.createSqlType(SqlTypeName.VARCHAR, type.getPrecision());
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
        if (table instanceof JdbcTable jdbcTable) scan = guarded(scan, jdbcTable);
        return engine != TargetEngine.OTHER ? MillisecondTruncation.truncatedScan(scan, engine, temporalColumns) : scan;
    }

    /** {@code scan} with each column the connection cannot type exactly behind its {@link UntypedGuard}. */
    private RelNode guarded(RelNode scan, JdbcTable jdbcTable) {
        RelDataType rowType = scan.getRowType();
        Map<String, String> untyped =
                WarehouseDecimals.untyped(rowType, jdbcTable, scan.getCluster().getTypeFactory(), declaredDecimals);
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
