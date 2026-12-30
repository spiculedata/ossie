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
    private final Map<String, Map<String, Integer>> fractionDigits = new ConcurrentHashMap<>();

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
     * The fractional second digits the warehouse stores for each time and timestamp column of
     * {@code table}, read once per table; an empty map when they cannot be read, so every such
     * column is treated as holding more than milliseconds ({@link MillisecondTruncation}).
     */
    private Map<String, Integer> fractionDigits(TranslatableTable table) {
        if (!(table instanceof JdbcTable jdbcTable) || engine == TargetEngine.DUCKDB) return Map.of();
        String key = jdbcTable.jdbcCatalogName + "." + jdbcTable.jdbcSchemaName + "." + jdbcTable.jdbcTableName;
        return fractionDigits.computeIfAbsent(key, k -> readFractionDigits(jdbcTable));
    }

    private Map<String, Integer> readFractionDigits(JdbcTable table) {
        Map<String, Integer> digits = new HashMap<>();
        try (Connection connection = getDataSource().getConnection();
                ResultSet columns = connection
                        .getMetaData()
                        .getColumns(table.jdbcCatalogName, table.jdbcSchemaName, table.jdbcTableName, null)) {
            while (columns.next()) {
                int type = columns.getInt("DATA_TYPE");
                if (type != Types.TIMESTAMP && type != Types.TIME) continue;
                digits.put(columns.getString("COLUMN_NAME"), fractionDigits(columns, type));
            }
        } catch (SQLException e) {
            return Map.of();
        }
        return Map.copyOf(digits);
    }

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
                    ? new WarehouseTable(jdbcTable, requiresOssieTypeSystem, engine, fractionDigits(jdbcTable))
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
