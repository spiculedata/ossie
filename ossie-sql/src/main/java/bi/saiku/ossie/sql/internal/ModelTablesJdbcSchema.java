/*
 *   Copyright 2026 Spicule Ltd
 *   Apache License, Version 2.0.
 */
package bi.saiku.ossie.sql.internal;

import bi.saiku.ossie.model.SemanticModel;
import bi.saiku.ossie.sql.OssieSql2026Rewriter.TargetEngine;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Types;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.stream.Collectors;
import javax.sql.DataSource;
import org.apache.calcite.adapter.jdbc.JdbcConvention;
import org.apache.calcite.adapter.jdbc.JdbcSchema;
import org.apache.calcite.adapter.jdbc.JdbcTable;
import org.apache.calcite.linq4j.tree.Expression;
import org.apache.calcite.schema.SchemaPlus;
import org.apache.calcite.schema.Schemas;
import org.apache.calcite.schema.Table;
import org.apache.calcite.schema.TranslatableTable;
import org.apache.calcite.schema.lookup.IgnoreCaseLookup;
import org.apache.calcite.schema.lookup.LikePattern;
import org.apache.calcite.schema.lookup.Lookup;
import org.apache.calcite.sql.SqlDialect;

/**
 * The hidden warehouse sub-schema ({@code __<model>_jdbc}) the Ossie datasets read from,
 * restricted to the source tables those datasets name. Datasets, metric views and relationship
 * views only ever read their own sources, so they work unchanged; raw SQL over a connection
 * reaches the warehouse only through the model's tables, never other tables of the same
 * catalog and schema. Names match ignoring case, as dataset sources do.
 */
public final class ModelTablesJdbcSchema extends JdbcSchema {

    private final Set<String> modelTables;
    private final boolean requiresOssieTypeSystem;
    private final TargetEngine engine;
    private final Lookup<Table> tables = new ModelTablesLookup();
    private final Map<String, MillisecondTruncation.TemporalColumns> temporalColumns = new ConcurrentHashMap<>();

    private ModelTablesJdbcSchema(
            DataSource dataSource,
            SqlDialect dialect,
            JdbcConvention convention,
            Set<String> modelTables,
            boolean requiresOssieTypeSystem,
            TargetEngine engine) {
        super(dataSource, dialect, convention, null, null);
        this.modelTables = modelTables;
        this.requiresOssieTypeSystem = requiresOssieTypeSystem;
        this.engine = engine;
    }

    /**
     * The hidden sub-schema named {@code name} under {@code parentSchema} (Calcite only uses the
     * parent to address the sub-schema from generated code), reading through {@code dataSource}
     * with {@code dialect}, exposing the source tables of {@code model}'s datasets as {@link
     * WarehouseTable}s.
     *
     * @param documentVersion the Ossie document's {@code version}; a {@code 0.3.0.dev0} document's
     *     tables are read only on connections with {@link OssieTypeSystem}
     * @param engine the warehouse, which decides how {@code CHAR} and timestamp columns are exposed
     *     ({@link WarehouseTable})
     */
    public static ModelTablesJdbcSchema create(
            SchemaPlus parentSchema,
            String name,
            DataSource dataSource,
            SqlDialect dialect,
            SemanticModel model,
            String documentVersion,
            TargetEngine engine) {
        Expression expression = Schemas.subSchemaExpression(parentSchema, name, JdbcSchema.class);
        JdbcConvention convention = JdbcConvention.of(dialect, expression, name);
        return new ModelTablesJdbcSchema(
                dataSource,
                dialect,
                convention,
                sourceTables(model),
                PortableExpressions.usesOssieSemantics(documentVersion),
                engine);
    }

    /** The lower-cased source table names of the model's datasets. */
    private static Set<String> sourceTables(SemanticModel model) {
        return model.getDatasets().stream()
                .map(DatasetSources::tableName)
                .map(ModelTablesJdbcSchema::fold)
                .collect(Collectors.toCollection(LinkedHashSet::new));
    }

    private static String fold(String name) {
        return name.toLowerCase(Locale.ROOT);
    }

    private boolean isModelTable(String name) {
        return name != null && modelTables.contains(fold(name));
    }

    /**
     * The time and timestamp columns of {@code table} ({@link MillisecondTruncation.TemporalColumns}),
     * read once per table; none when they cannot be read, so every column Calcite types as TIME or
     * TIMESTAMP is treated as holding more than milliseconds.
     */
    private MillisecondTruncation.TemporalColumns temporalColumns(TranslatableTable table) {
        if (!(table instanceof JdbcTable jdbcTable)) return MillisecondTruncation.TemporalColumns.NONE;
        String key = jdbcTable.jdbcCatalogName + "." + jdbcTable.jdbcSchemaName + "." + jdbcTable.jdbcTableName;
        return temporalColumns.computeIfAbsent(key, k -> readTemporalColumns(jdbcTable));
    }

    private MillisecondTruncation.TemporalColumns readTemporalColumns(JdbcTable table) {
        Map<String, Integer> digits = new HashMap<>();
        Map<String, Boolean> untyped = new HashMap<>();
        try (Connection connection = getDataSource().getConnection();
                ResultSet columns = connection
                        .getMetaData()
                        .getColumns(table.jdbcCatalogName, table.jdbcSchemaName, table.jdbcTableName, null)) {
            while (columns.next()) {
                String name = columns.getString("COLUMN_NAME");
                int type = columns.getInt("DATA_TYPE");
                // DuckDB reports no fractional digits for its microsecond TIMESTAMP and TIME.
                if ((type == Types.TIMESTAMP || type == Types.TIME) && engine != TargetEngine.DUCKDB) {
                    digits.put(name, fractionDigits(columns, type));
                }
                Integer untypedDigits = untypedFractionDigits(columns, type);
                if (untypedDigits != null && untypedDigits > MillisecondTruncation.MAX_DIGITS) {
                    untyped.put(name, type == Types.TIME_WITH_TIMEZONE);
                }
            }
        } catch (SQLException e) {
            return MillisecondTruncation.TemporalColumns.NONE;
        }
        return new MillisecondTruncation.TemporalColumns(Map.copyOf(digits), Map.copyOf(untyped));
    }

    /**
     * The fractional second digits of a time or timestamp column that Calcite types as ANY: one
     * with a time zone (H2 reports its digits; DuckDB's hold microseconds) or DuckDB's
     * TIMESTAMP_NS; null for any other column.
     */
    private static Integer untypedFractionDigits(ResultSet column, int type) throws SQLException {
        if (type == Types.TIMESTAMP_WITH_TIMEZONE || type == Types.TIME_WITH_TIMEZONE) {
            int decimalDigits = column.getInt("DECIMAL_DIGITS");
            return column.wasNull() ? MICROSECOND_DIGITS : decimalDigits;
        }
        String typeName = column.getString("TYPE_NAME");
        return type == Types.JAVA_OBJECT && "TIMESTAMP_NS".equalsIgnoreCase(typeName) ? NANOSECOND_DIGITS : null;
    }

    private static final int MICROSECOND_DIGITS = 6;
    private static final int NANOSECOND_DIGITS = 9;

    /**
     * A column's fractional second digits: DECIMAL_DIGITS where the driver reports it (Postgres,
     * H2); otherwise from COLUMN_SIZE, the width of {@code yyyy-MM-dd HH:mm:ss.fff} or {@code
     * HH:mm:ss.fff} (MySQL Connector/J).
     */
    private static int fractionDigits(ResultSet column, int type) throws SQLException {
        int decimalDigits = column.getInt("DECIMAL_DIGITS");
        if (!column.wasNull()) return decimalDigits;
        int width = column.getInt("COLUMN_SIZE");
        int wholeSeconds = type == Types.TIMESTAMP ? TIMESTAMP_SECONDS_WIDTH : TIME_SECONDS_WIDTH;
        return width > wholeSeconds ? width - wholeSeconds - 1 : 0;
    }

    /** Width of {@code yyyy-MM-dd HH:mm:ss}. */
    private static final int TIMESTAMP_SECONDS_WIDTH = 19;

    /** Width of {@code HH:mm:ss}. */
    private static final int TIME_SECONDS_WIDTH = 8;

    @Override
    public Lookup<Table> tables() {
        return tables;
    }

    /** The warehouse lookup, filtered to the model's source tables. */
    private final class ModelTablesLookup extends IgnoreCaseLookup<Table> {
        @Override
        public Table get(String name) {
            if (!isModelTable(name)) return null;
            Table table = ModelTablesJdbcSchema.super.tables().get(name);
            return table instanceof TranslatableTable jdbcTable
                    ? new WarehouseTable(jdbcTable, requiresOssieTypeSystem, engine, temporalColumns(jdbcTable))
                    : table;
        }

        @Override
        public Set<String> getNames(LikePattern pattern) {
            return ModelTablesJdbcSchema.super.tables().getNames(pattern).stream()
                    .filter(ModelTablesJdbcSchema.this::isModelTable)
                    .collect(Collectors.toUnmodifiableSet());
        }
    }
}
