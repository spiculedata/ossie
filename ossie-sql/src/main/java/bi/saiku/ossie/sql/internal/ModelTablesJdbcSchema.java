/*
 *   Copyright 2026 Spicule Ltd
 *   Apache License, Version 2.0.
 */
package bi.saiku.ossie.sql.internal;

import bi.saiku.ossie.model.SemanticModel;
import bi.saiku.ossie.sql.OssieSql2026Rewriter.TargetEngine;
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
import org.apache.calcite.sql.type.SqlTypeName;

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
    private final boolean charAsVarchar;
    private final boolean typesUnsignedColumns;
    private final Map<String, Map<String, SqlTypeName>> unsignedColumns = new ConcurrentHashMap<>();
    private final TargetEngine engine;
    private final Map<String, UntypedColumns> untypedColumns = new ConcurrentHashMap<>();
    private final Lookup<Table> tables = new ModelTablesLookup();

    private ModelTablesJdbcSchema(
            DataSource dataSource,
            SqlDialect dialect,
            JdbcConvention convention,
            Set<String> modelTables,
            boolean requiresOssieTypeSystem,
            boolean charAsVarchar,
            boolean typesUnsignedColumns,
            TargetEngine engine) {
        super(dataSource, dialect, convention, null, null);
        this.modelTables = modelTables;
        this.requiresOssieTypeSystem = requiresOssieTypeSystem;
        this.charAsVarchar = charAsVarchar;
        this.typesUnsignedColumns = typesUnsignedColumns;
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
     * @param engine the warehouse, which decides how {@code CHAR} columns are exposed ({@link
     *     WarehouseTable#exposesCharAsVarchar}), on DuckDB the types of unsigned columns ({@link
     *     DuckDbUnsignedColumns}), and whether the types of columns the JDBC adapter types as {@code
     *     ANY} are read ({@link UntypedColumns})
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
                WarehouseTable.exposesCharAsVarchar(engine),
                engine == TargetEngine.DUCKDB,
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

    /** The {@link UntypedColumns} of {@code table}, read once per table. */
    private UntypedColumns untypedColumns(TranslatableTable table) {
        if (!UntypedColumns.typesColumnsOf(engine) || !(table instanceof JdbcTable jdbcTable)) {
            return UntypedColumns.NONE;
        }
        String key = jdbcTable.jdbcCatalogName + "." + jdbcTable.jdbcSchemaName + "." + jdbcTable.jdbcTableName;
        return untypedColumns.computeIfAbsent(key, k -> UntypedColumns.of(getDataSource(), jdbcTable, engine));
    }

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
            if (!(table instanceof TranslatableTable jdbcTable)) return table;
            Map<String, SqlTypeName> columnTypes = typesUnsignedColumns && table instanceof JdbcTable t
                    ? unsignedColumns.computeIfAbsent(
                            fold(t.jdbcTableName), k -> DuckDbUnsignedColumns.of(getDataSource(), t))
                    : Map.of();
            return new WarehouseTable(
                    jdbcTable, requiresOssieTypeSystem, charAsVarchar, columnTypes, untypedColumns(jdbcTable));
        }

        @Override
        public Set<String> getNames(LikePattern pattern) {
            return ModelTablesJdbcSchema.super.tables().getNames(pattern).stream()
                    .filter(ModelTablesJdbcSchema.this::isModelTable)
                    .collect(Collectors.toUnmodifiableSet());
        }
    }
}
