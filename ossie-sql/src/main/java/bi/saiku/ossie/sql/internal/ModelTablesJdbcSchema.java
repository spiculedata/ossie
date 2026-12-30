/*
 *   Copyright 2026 Spicule Ltd
 *   Apache License, Version 2.0.
 */
package bi.saiku.ossie.sql.internal;

import bi.saiku.ossie.model.Dataset;
import bi.saiku.ossie.model.SemanticModel;
import bi.saiku.ossie.sql.OssieSql2026Rewriter.TargetEngine;
import java.sql.Connection;
import java.sql.DatabaseMetaData;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Types;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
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
import org.apache.calcite.sql.type.SqlTypeName;

/**
 * The hidden warehouse sub-schema ({@code __<model>_jdbc}) the Ossie datasets read from,
 * restricted to the source tables those datasets name. Datasets, metric views and relationship
 * views only ever read their own sources, so they work unchanged; raw SQL over a connection
 * reaches the warehouse only through the model's tables, never other tables of the same
 * catalog and schema. Names match ignoring case, as dataset sources do.
 *
 * <p>A dataset source with a schema qualifier ({@code schema.table}, {@code catalog.schema.table},
 * or a structured identifier) is read from that schema: its table comes from a {@link JdbcSchema}
 * of that catalog and schema, whose tables Calcite names fully qualified in the SQL it pushes down.
 * On MySQL and MariaDB, whose schemas are databases (JDBC catalogs), a single qualifier names the
 * catalog. The qualifier matches the warehouse's catalog and schema names ignoring case; when it
 * matches none the table is missing ({@link MissingSourceTable}), never read from the default
 * schema. One table name read from two schemas is rejected, as the hidden schema names tables by
 * their table name alone.
 */
public final class ModelTablesJdbcSchema extends JdbcSchema {

    /** Lower-cased source table name to its schema qualifier (empty for the default schema). */
    private final Map<String, List<String>> modelTables;

    private final JdbcConvention convention;
    private final boolean qualifierNamesCatalog;
    private final ConcurrentMap<List<String>, Optional<JdbcSchema>> qualifiedSchemas = new ConcurrentHashMap<>();
    private final TargetEngine engine;

    /** Declared DECIMAL column types of the warehouse's tables, read once per table. */
    private final WarehouseDecimals.Cache declaredDecimals = new WarehouseDecimals.Cache();

    private final Map<List<String>, Map<String, SqlTypeName>> unsignedColumns = new ConcurrentHashMap<>();
    private final Map<List<String>, UntypedColumns> untypedColumns = new ConcurrentHashMap<>();
    private final Map<List<String>, MillisecondTruncation.TemporalColumns> temporalColumns = new ConcurrentHashMap<>();
    private final Lookup<Table> tables = new ModelTablesLookup();

    private ModelTablesJdbcSchema(
            DataSource dataSource,
            SqlDialect dialect,
            JdbcConvention convention,
            Map<String, List<String>> modelTables,
            boolean qualifierNamesCatalog,
            TargetEngine engine) {
        super(dataSource, dialect, convention, null, null);
        this.modelTables = modelTables;
        this.convention = convention;
        this.qualifierNamesCatalog = qualifierNamesCatalog;
        this.engine = engine;
    }

    /**
     * The hidden sub-schema named {@code name} under {@code parentSchema} (Calcite only uses the
     * parent to address the sub-schema from generated code), reading through {@code dataSource}
     * with {@code dialect}, exposing the source tables of {@code model}'s datasets as {@link
     * WarehouseTable}s.
     *
     * @param documentVersion the Ossie document's {@code version} (the tables of every version are
     *     read only on connections with {@link OssieTypeSystem}, see {@link WarehouseTable})
     * @param engine the warehouse, which decides how character columns are exposed ({@link
     *     WarehouseTable}) and, on DuckDB, the types of unsigned columns
     *     ({@link DuckDbUnsignedColumns})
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
        JdbcConvention convention = JdbcConvention.of(dialect, expression, conventionName(name));
        return new ModelTablesJdbcSchema(
                dataSource, dialect, convention, sourceTables(model), engine == TargetEngine.MYSQL, engine);
    }

    /**
     * {@code schemaName} as a convention name. Calcite puts it in the names of planner rules, which
     * may not hold an apostrophe or many other characters; the hash keeps two such names apart.
     */
    private static String conventionName(String schemaName) {
        String safe = schemaName.replaceAll("[^A-Za-z0-9_]", "_");
        return safe.equals(schemaName) ? safe : safe + "_" + Integer.toHexString(schemaName.hashCode());
    }

    /**
     * The lower-cased source table names of the model's datasets, each with its schema qualifier.
     *
     * @throws IllegalArgumentException when two datasets read tables of one name from different
     *     schemas
     */
    private static Map<String, List<String>> sourceTables(SemanticModel model) {
        Map<String, List<String>> tables = new LinkedHashMap<>();
        Map<String, String> readers = new LinkedHashMap<>();
        for (Dataset dataset : model.getDatasets()) {
            String table = fold(DatasetSources.tableName(dataset));
            List<String> qualifier = DatasetSources.qualifier(dataset);
            List<String> earlier = tables.putIfAbsent(table, qualifier);
            readers.putIfAbsent(table, dataset.getName());
            if (earlier != null && !sameQualifier(earlier, qualifier)) {
                throw new IllegalArgumentException("Ossie datasets '" + readers.get(table) + "' and '"
                        + dataset.getName() + "' read tables named '" + DatasetSources.tableName(dataset)
                        + "' from different schemas (" + display(earlier) + " and " + display(qualifier)
                        + "); ossie-sql reads one table of a name per model");
            }
        }
        return Collections.unmodifiableMap(tables);
    }

    private static boolean sameQualifier(List<String> a, List<String> b) {
        return a.stream()
                .map(ModelTablesJdbcSchema::fold)
                .toList()
                .equals(b.stream().map(ModelTablesJdbcSchema::fold).toList());
    }

    private static String display(List<String> qualifier) {
        return qualifier.isEmpty() ? "the default schema" : "'" + String.join(".", qualifier) + "'";
    }

    /** The warehouse schema a source qualifier names, or empty when the warehouse has none. */
    private Optional<JdbcSchema> qualifiedSchema(List<String> qualifier) {
        return qualifiedSchemas.computeIfAbsent(qualifier, this::resolveQualifier);
    }

    private Optional<JdbcSchema> resolveQualifier(List<String> qualifier) {
        try (Connection c = getDataSource().getConnection()) {
            DatabaseMetaData md = c.getMetaData();
            String catalog = null;
            String schema = null;
            if (qualifier.size() == 1 && qualifierNamesCatalog) {
                catalog = match(md.getCatalogs(), "TABLE_CAT", qualifier.get(0));
                if (catalog == null) return Optional.empty();
            } else if (qualifier.size() == 1) {
                schema = match(md.getSchemas(), "TABLE_SCHEM", qualifier.get(0));
                if (schema == null) return Optional.empty();
            } else if (qualifier.size() == 2) {
                catalog = match(md.getCatalogs(), "TABLE_CAT", qualifier.get(0));
                schema = catalog == null ? null : match(md.getSchemas(catalog, null), "TABLE_SCHEM", qualifier.get(1));
                if (schema == null) return Optional.empty();
            } else {
                return Optional.empty();
            }
            return Optional.of(new JdbcSchema(getDataSource(), dialect, convention, catalog, schema));
        } catch (SQLException e) {
            throw new IllegalStateException(
                    "Failed to look up warehouse schema '" + String.join(".", qualifier) + "': " + e.getMessage(), e);
        }
    }

    /**
     * The value of {@code column} in {@code rows} equal to {@code name}, else the one equal to it
     * ignoring case, else null.
     *
     * @throws IllegalStateException when there is no exact match and several match ignoring case
     *     (schemas {@code s2} and {@code "S2"} for {@code S2x}): reading either would be a guess
     */
    private static String match(ResultSet rows, String column, String name) throws SQLException {
        List<String> ignoringCase = new ArrayList<>();
        try (rows) {
            while (rows.next()) {
                String value = rows.getString(column);
                if (name.equals(value)) return value;
                if (name.equalsIgnoreCase(value) && !ignoringCase.contains(value)) ignoringCase.add(value);
            }
        }
        if (ignoringCase.size() > 1) {
            throw new IllegalStateException("Ossie source qualifier '" + name + "' matches the warehouse schemas "
                    + ignoringCase + " ignoring case and none exactly; write the schema name with its exact case");
        }
        return ignoringCase.isEmpty() ? null : ignoringCase.get(0);
    }

    /** The tables of the schema that the model reads {@code qualifier}'s tables from; null if none. */
    private Lookup<Table> warehouseTables(List<String> qualifier) {
        if (qualifier.isEmpty()) return ModelTablesJdbcSchema.super.tables();
        return qualifiedSchema(qualifier).map(JdbcSchema::tables).orElse(null);
    }

    private static String fold(String name) {
        return name.toLowerCase(Locale.ROOT);
    }

    private boolean isModelTable(String name) {
        return name != null && modelTables.containsKey(fold(name));
    }

    /** The {@link UntypedColumns} of {@code table}, read once per table. */
    private UntypedColumns untypedColumns(TranslatableTable table) {
        if (!UntypedColumns.typesColumnsOf(engine) || !(table instanceof JdbcTable jdbcTable)) {
            return UntypedColumns.NONE;
        }
        List<String> key =
                java.util.Arrays.asList(jdbcTable.jdbcCatalogName, jdbcTable.jdbcSchemaName, jdbcTable.jdbcTableName);
        return untypedColumns.computeIfAbsent(key, k -> UntypedColumns.of(getDataSource(), jdbcTable, engine));
    }

    /**
     * The time and timestamp columns of {@code table} ({@link MillisecondTruncation.TemporalColumns}),
     * read once per table; none when they cannot be read, so every column Calcite types as TIME or
     * TIMESTAMP is treated as holding more than milliseconds.
     */
    private MillisecondTruncation.TemporalColumns temporalColumns(TranslatableTable table) {
        if (!(table instanceof JdbcTable jdbcTable)) return MillisecondTruncation.TemporalColumns.NONE;
        List<String> key =
                java.util.Arrays.asList(jdbcTable.jdbcCatalogName, jdbcTable.jdbcSchemaName, jdbcTable.jdbcTableName);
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
            Lookup<Table> warehouse = warehouseTables(modelTables.get(fold(name)));
            Table table = warehouse == null ? null : warehouse.get(name);
            if (!(table instanceof TranslatableTable jdbcTable)) return table;
            Map<String, SqlTypeName> columnTypes = engine == TargetEngine.DUCKDB && table instanceof JdbcTable t
                    ? unsignedColumns.computeIfAbsent(
                            java.util.Arrays.asList(t.jdbcCatalogName, t.jdbcSchemaName, fold(t.jdbcTableName)),
                            k -> DuckDbUnsignedColumns.of(getDataSource(), t))
                    : Map.of();
            return new WarehouseTable(
                    jdbcTable,
                    engine,
                    columnTypes,
                    declaredDecimals,
                    untypedColumns(jdbcTable),
                    temporalColumns(jdbcTable));
        }

        @Override
        public Set<String> getNames(LikePattern pattern) {
            Set<String> names = new LinkedHashSet<>();
            for (List<String> qualifier : new LinkedHashSet<>(modelTables.values())) {
                Lookup<Table> warehouse = warehouseTables(qualifier);
                if (warehouse == null) continue;
                for (String name : warehouse.getNames(pattern)) {
                    if (isModelTable(name) && sameQualifier(modelTables.get(fold(name)), qualifier)) names.add(name);
                }
            }
            return Collections.unmodifiableSet(names);
        }
    }
}
