/*
 *   Copyright 2026 Spicule Ltd
 *   Apache License, Version 2.0.
 */
package bi.saiku.ossie.sql.internal;

import bi.saiku.ossie.OssieVersions;
import bi.saiku.ossie.model.Dataset;
import bi.saiku.ossie.model.Metric;
import bi.saiku.ossie.model.Relationship;
import bi.saiku.ossie.model.SemanticModel;
import bi.saiku.ossie.sql.OssieSql2026Rewriter.TargetEngine;
import com.google.common.base.Suppliers;
import com.google.common.collect.ImmutableMap;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.function.Supplier;
import org.apache.calcite.adapter.jdbc.JdbcSchema;
import org.apache.calcite.schema.Schema;
import org.apache.calcite.schema.SchemaPlus;
import org.apache.calcite.schema.Table;
import org.apache.calcite.schema.impl.AbstractSchema;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Calcite {@link Schema} projection of one Ossie {@link SemanticModel}.
 *
 * <p>Three kinds of tables land here:
 *
 * <ul>
 *   <li><b>Datasets</b> — one Calcite {@link Table} per Ossie dataset. When JDBC is wired, this
 *       delegates directly to the underlying {@link org.apache.calcite.adapter.jdbc.JdbcSchema}
 *       so SELECT / WHERE / GROUP BY / JOIN push down to the warehouse as native SQL. Without
 *       JDBC (schema-only mode), a placeholder {@link OssieDatasetTable} keeps introspection
 *       working but scans return zero rows.
 *   <li><b>Metrics</b> — one {@link OssieMetricViewTable} per Ossie metric that carries an
 *       OSSIE_SQL_2026 or ANSI_SQL dialect (chosen by {@link PortableExpressions}). Users write {@code SELECT * FROM SALES.TOTAL_REVENUE} to get the
 *       scalar aggregate over its home dataset. MDX-only metrics (calculated members) skip;
 *       they live in Mondrian, not on the SQL surface.
 *   <li><b>Join views</b> — one {@link OssieRelationshipViewTable} per Ossie {@code
 *       relationship}, named {@code <from>_JOIN_<to>}. Materialises the JOIN predicate from
 *       the YAML so users can query pre-joined data with a single {@code SELECT}.
 * </ul>
 *
 * <p>Auto-injected joins via a proper Calcite planner rule (so users can write {@code SELECT c.x,
 * SUM(o.y) FROM ORDERS o, CUSTOMERS c} without any JOIN clause and have the predicate injected
 * from Ossie relationships) is the next follow-up on the parent epic.
 */
public class OssieSchema extends AbstractSchema {

    private static final Logger log = LoggerFactory.getLogger(OssieSchema.class);

    private final SemanticModel model;
    private final JdbcSchema jdbcSchema;
    /** Name of the hidden sub-schema attached to the root that holds our JdbcSchema — needed to
     *  qualify the SELECT emitted for each Ossie dataset view. Null when no JDBC is wired. */
    private final String jdbcSubSchemaName;

    /** Warehouse that portable (OSSIE_SQL_2026) metric expressions are rewritten for. */
    private final TargetEngine engine;

    /** The Ossie document's version; decides which expressions are portable. */
    private final String documentVersion;

    /** Schema name Calcite hands us at registration time (from the connect model). Used to
     *  qualify identifiers in metric-view SQL so the parser resolves them across schemas.
     *  Falls back to the Ossie model name (usually the same). */
    private volatile String selfSchemaName;

    /**
     * Registry of live OssieSchema instances keyed by the name Calcite registered them under.
     * Populated by {@link OssieSchemaFactory#create} via {@link #register}. Consulted by
     * {@link OssieAutoJoinRule} when it needs to identify whether a TableScan is Ossie-backed —
     * {@code RelOptTable.unwrap(OssieSchema.class)} doesn't work because our datasets surface as
     * {@link JdbcSchema}-owned tables, so the direct unwrap path finds JdbcSchema not OssieSchema.
     * A name-based registry is the pragmatic fallback.
     *
     * <p>Static state is unfortunate but acceptable: Calcite's own JdbcSchema uses similar
     * process-wide caches. Multiple factories creating a schema with the same name → last-wins
     * (config error the user needs to fix upstream).
     */
    private static final java.util.concurrent.ConcurrentMap<String, OssieSchema> REGISTRY =
            new java.util.concurrent.ConcurrentHashMap<>();

    /** Resolves {@code 0.3.0.dev0} field names; null for legacy documents. */
    private final FieldNameResolver resolver;

    /** Each source table resolved once against the warehouse; null when no JDBC is wired. */
    private final SourceTables sourceTables;

    /** Built on first use, after {@link #bindSchemaName}, and then reused for this schema's life. */
    private final Supplier<Map<String, Table>> tableMap = Suppliers.memoize(this::buildTableMap);

    public OssieSchema(SemanticModel model, JdbcSchema jdbcSchema, String jdbcSubSchemaName) {
        this(model, jdbcSchema, jdbcSubSchemaName, null, TargetEngine.OTHER);
    }

    /**
     * @param documentVersion the Ossie document's {@code version}; {@code 0.3.0.dev0} and later
     *     turn on upstream field-name resolution for relationship keys and metric views
     * @param engine warehouse that portable metric expressions are rewritten for
     */
    public OssieSchema(
            SemanticModel model,
            JdbcSchema jdbcSchema,
            String jdbcSubSchemaName,
            String documentVersion,
            TargetEngine engine) {
        this.model = model;
        this.jdbcSchema = jdbcSchema;
        this.jdbcSubSchemaName = jdbcSubSchemaName;
        this.engine = engine == null ? TargetEngine.OTHER : engine;
        this.documentVersion = documentVersion;
        this.sourceTables = jdbcSchema == null ? null : new SourceTables(jdbcSchema);
        this.resolver = OssieVersions.usesFieldNameResolution(documentVersion)
                ? new FieldNameResolver(model, this.engine)
                : null;
    }

    /** Called by {@link OssieSchemaFactory} immediately after construction. Also registers this
     *  schema in the process-wide registry so {@link OssieAutoJoinRule} can look it up by name. */
    void bindSchemaName(String name) {
        this.selfSchemaName = name;
        REGISTRY.put(name, this);
    }

    /** Look up a registered OssieSchema by the name it was registered under. Used by
     *  {@link OssieAutoJoinRule} to identify Ossie-backed TableScans without unwrapping through
     *  {@link JdbcSchema}. Returns null when no OssieSchema is registered under {@code name}. */
    static OssieSchema lookupRegistered(String name) {
        return REGISTRY.get(name);
    }

    public SemanticModel model() {
        return model;
    }

    /**
     * The warehouse columns one side of a relationship joins on. Legacy documents name columns in
     * {@code from_columns} / {@code to_columns}; from {@code 0.3.0.dev0} they name fields, each
     * mapped to the source column its expression reads.
     *
     * @throws IllegalArgumentException when a key field is undeclared or a computed expression
     */
    List<String> joinKeyColumns(Relationship rel, String datasetName, List<String> keys) {
        if (resolver == null) return keys;
        List<String> columns = new ArrayList<>();
        for (String key : keys) {
            try {
                columns.add(resolver.keyColumn(datasetName, key));
            } catch (IllegalArgumentException e) {
                throw new IllegalArgumentException(
                        "Ossie relationship '" + rel.getName() + "' cannot be auto-joined: " + e.getMessage(), e);
            }
        }
        return List.copyOf(columns);
    }

    /**
     * The schema's tables, built once: Calcite asks for this map on every table and name lookup,
     * and each build would otherwise resolve every source table against the warehouse again.
     */
    @Override
    protected Map<String, Table> getTableMap() {
        return tableMap.get();
    }

    private Map<String, Table> buildTableMap() {
        // Deterministic linked map so SHOW TABLES / information_schema output is stable across
        // restarts (BI tools cache introspection results by dataset name).
        //
        // Structure of what we register:
        //  1. One table per Ossie dataset — the underlying JdbcTable when a warehouse is wired
        //     (a MissingSourceTable that fails queries when the warehouse lacks the source), or an
        //     OssieDatasetTable placeholder in schema-only mode.
        //  2. One view per Ossie metric — an OssieMetricViewTable whose SQL is
        //     "SELECT <expression> AS <metric_name> FROM <schema>.<home_dataset>", the expression
        //     being the rewritten OSSIE_SQL_2026 entry or else the verbatim ANSI_SQL one.
        //     Users write 'SELECT * FROM <schema>.<metric>' to get the aggregate over the whole
        //     home dataset; downstream slices add per-dimension grouping via relationship-aware
        //     rewrites. Metrics with only an MDX dialect are skipped — those live in Mondrian,
        //     not in this SQL surface.
        //
        // Name collisions between metrics and datasets are broken in favour of the dataset (the
        // Mondrian exporter's conventions keep them distinct — this is a safety net rather than
        // an expected case).
        Map<String, Table> tables = new LinkedHashMap<>();
        for (Dataset dataset : model.getDatasets()) {
            tables.put(dataset.getName(), datasetTable(dataset));
        }
        for (Metric metric : model.getMetrics()) {
            if (tables.containsKey(metric.getName())) continue;
            OssieMetricViewTable view = buildMetricView(metric);
            if (view != null) tables.put(metric.getName(), view);
        }
        // Register one pre-joined view per Ossie relationship. Named `<from>_JOIN_<to>`.
        // Users get a flat rowtype of both underlying tables' columns and Calcite pushes the
        // JOIN down to the warehouse — no runtime overhead over writing JOIN ... ON ... by hand.
        // Skips relationships whose from/to don't resolve to registered datasets (defensive,
        // should never happen for a well-formed Ossie doc).
        for (Relationship rel : model.getRelationships()) {
            String viewName = joinViewName(rel);
            if (tables.containsKey(viewName)) continue;
            OssieRelationshipViewTable view = buildJoinView(rel);
            if (view != null) tables.put(viewName, view);
        }
        return ImmutableMap.copyOf(tables);
    }

    /**
     * The table behind a dataset. Schema-only mode (no JDBC) registers a placeholder synthesised
     * from the Ossie fields so introspection works; with a warehouse wired, a source table it
     * doesn't have is reported when a query reads the dataset, never replaced by empty data.
     */
    private Table datasetTable(Dataset dataset) {
        if (sourceTables == null) return new OssieDatasetTable(dataset, null);
        String sourceTable = DatasetSources.tableName(dataset);
        Table table = sourceTables.find(sourceTable);
        return table != null ? table : new MissingSourceTable(dataset.getName(), sourceTable);
    }

    /** The warehouse table named {@code sourceTable}; null when it's missing or no JDBC is wired. */
    private Table sourceTable(String sourceTable) {
        return sourceTables == null ? null : sourceTables.find(sourceTable);
    }

    /** Public for the schema-only mode too — kept short so it never collides with a dataset. */
    static String joinViewName(Relationship rel) {
        return rel.getFrom() + "_JOIN_" + rel.getTo();
    }

    /**
     * Build a pre-joined view for an Ossie relationship. Returns null when either side doesn't
     * resolve to a registered dataset or the relationship has zero join columns.
     */
    private OssieRelationshipViewTable buildJoinView(Relationship rel) {
        if (rel.getFrom() == null || rel.getTo() == null) return null;
        if (rel.getFromColumns().isEmpty() || rel.getToColumns().isEmpty()) return null;
        if (rel.getFromColumns().size() != rel.getToColumns().size()) return null;
        Dataset fromDs = findDataset(rel.getFrom());
        Dataset toDs = findDataset(rel.getTo());
        if (fromDs == null || toDs == null) return null;
        String effectiveSchemaName = selfSchemaName != null ? selfSchemaName : model.getName();
        String fromSource = DatasetSources.tableName(fromDs);
        String toSource = DatasetSources.tableName(toDs);
        if (resolver != null) {
            String viewSql = resolvedJoinViewSql(rel, fromDs, toDs, effectiveSchemaName);
            if (viewSql == null) return null;
            return new OssieRelationshipViewTable(
                    joinViewName(rel), viewSql, List.of(effectiveSchemaName), this::sourceTable, fromSource, toSource);
        }
        // Build "a.<col> = b.<col> AND ..." predicate.
        StringBuilder predicate = new StringBuilder();
        for (int i = 0; i < rel.getFromColumns().size(); i++) {
            if (i > 0) predicate.append(" AND ");
            predicate.append("a.\"").append(rel.getFromColumns().get(i)).append("\" = ");
            predicate.append("b.\"").append(rel.getToColumns().get(i)).append("\"");
        }
        String viewSql = "SELECT * FROM \"" + effectiveSchemaName + "\".\"" + fromDs.getName() + "\" a "
                + "JOIN \"" + effectiveSchemaName + "\".\"" + toDs.getName() + "\" b "
                + "ON " + predicate;
        return new OssieRelationshipViewTable(
                joinViewName(rel), viewSql, List.of(effectiveSchemaName), this::sourceTable, fromSource, toSource);
    }

    /**
     * Join-view SQL for a {@code 0.3.0.dev0} relationship, joining on the source column each key
     * field reads (the same mapping {@link OssieAutoJoinRule} uses). Returns null, skipping the
     * view with a warning, for a self-relationship or an undeclared or computed key field.
     */
    private String resolvedJoinViewSql(Relationship rel, Dataset fromDs, Dataset toDs, String schemaName) {
        if (fromDs.getName().equalsIgnoreCase(toDs.getName())) return null;
        List<String> fromKeys;
        List<String> toKeys;
        try {
            fromKeys = joinKeyColumns(rel, fromDs.getName(), rel.getFromColumns());
            toKeys = joinKeyColumns(rel, toDs.getName(), rel.getToColumns());
        } catch (IllegalArgumentException e) {
            log.warn("Skipping join view {}: {}", joinViewName(rel), e.getMessage());
            return null;
        }
        List<String> conjuncts = new ArrayList<>();
        for (int i = 0; i < fromKeys.size(); i++) {
            conjuncts.add(SqlQuoting.quote(fromDs.getName()) + "." + SqlQuoting.quote(fromKeys.get(i)) + " = "
                    + SqlQuoting.quote(toDs.getName()) + "." + SqlQuoting.quote(toKeys.get(i)));
        }
        return "SELECT * FROM " + qualifiedTable(schemaName, fromDs) + " JOIN " + qualifiedTable(schemaName, toDs)
                + " ON " + String.join(" AND ", conjuncts);
    }

    private static String qualifiedTable(String schemaName, Dataset ds) {
        return SqlQuoting.quote(schemaName) + "." + SqlQuoting.quote(ds.getName()) + " AS "
                + SqlQuoting.quote(ds.getName());
    }

    private Dataset findDataset(String name) {
        for (Dataset d : model.getDatasets()) {
            if (d.getName().equals(name)) return d;
        }
        return null;
    }

    /**
     * Build an {@link OssieMetricViewTable} for a metric. Returns null when the metric has neither
     * an OSSIE_SQL_2026 nor an ANSI_SQL dialect (MDX-only calculated members — they live in
     * Mondrian, not here), when its portable expression cannot be rewritten for this engine (logged;
     * a shelf query on it fails with the rewriter's message), or when the model has zero datasets
     * (nowhere to aggregate against).
     */
    private OssieMetricViewTable buildMetricView(Metric metric) {
        if (resolver != null) return buildResolvedMetricView(metric);
        PortableExpressions.Choice choice = PortableExpressions.choose(metric.getExpression(), documentVersion);
        if (choice == null) return null;
        String expressionSql;
        try {
            expressionSql = PortableExpressions.engineSql(choice, engine);
        } catch (IllegalArgumentException e) {
            log.warn("No SQL view for Ossie metric '{}': {}", metric.getName(), e.getMessage());
            return null;
        }
        String homeDataset = pickHomeDataset(choice.text());
        if (homeDataset == null) return null;
        return metricView(metric, expressionSql, List.of(homeDataset));
    }

    /**
     * Metric view for a {@code 0.3.0.dev0} model metric: its resolved expression over every
     * dataset it references (joined by {@link OssieAutoJoinRule}). A metric that doesn't resolve
     * is skipped with a warning rather than failing every connection; querying it through the
     * engine reports the resolution error.
     */
    private OssieMetricViewTable buildResolvedMetricView(Metric metric) {
        ShelfExpressions.ResolvedSql resolved;
        try {
            resolved = resolver.modelMetric(metric);
        } catch (IllegalArgumentException e) {
            log.warn("Skipping metric view for Ossie metric '{}': {}", metric.getName(), e.getMessage());
            return null;
        }
        List<String> datasets = resolved.datasets();
        if (datasets.isEmpty() && !model.getDatasets().isEmpty()) {
            datasets = List.of(model.getDatasets().get(0).getName());
        }
        return datasets.isEmpty() ? null : metricView(metric, resolved.sql(), datasets);
    }

    private OssieMetricViewTable metricView(Metric metric, String expressionSql, List<String> datasets) {
        String effectiveSchemaName = selfSchemaName != null ? selfSchemaName : model.getName();
        // Quote identifiers so mixed-case names (Pharma Rx, TOTAL_REVENUE) survive Calcite's
        // parser without being lower-cased to unresolvable names.
        List<String> from = new ArrayList<>();
        for (String ds : datasets) from.add(SqlQuoting.quote(effectiveSchemaName) + "." + SqlQuoting.quote(ds));
        String viewSql = "SELECT " + expressionSql + " AS " + SqlQuoting.quote(metric.getName()) + " FROM "
                + String.join(", ", from);
        // The home dataset's underlying table lets the metric view resolve column types via the
        // JdbcSchema's rowType.
        Dataset home = findDataset(datasets.get(0));
        String homeSource = home == null ? null : DatasetSources.tableName(home);
        return new OssieMetricViewTable(
                metric, viewSql, List.of(effectiveSchemaName), this::sourceTable, homeSource, expressionSql);
    }

    /**
     * Best-effort resolution of a metric's home dataset from its expression text. Scans for a
     * dataset name appearing as {@code <ds>.column}, {@code FROM <ds>}, or the bare dataset
     * name; returns the first match. Falls back to the first dataset in the model when the
     * expression is opaque (e.g. a literal or a scalar function with no column reference).
     * Returns null only if the model has zero datasets — in which case there's nothing to
     * aggregate over and the caller should skip the metric.
     */
    private String pickHomeDataset(String expressionText) {
        String lower = expressionText.toLowerCase(Locale.ROOT);
        for (Dataset d : model.getDatasets()) {
            String needle = d.getName().toLowerCase(Locale.ROOT);
            if (lower.contains(needle + ".") || lower.contains("from " + needle) || lower.equals(needle)) {
                return d.getName();
            }
        }
        return model.getDatasets().isEmpty() ? null : model.getDatasets().get(0).getName();
    }

    /**
     * Sub-schemas: we don't publish any today. Reserved for a future world where a single Ossie
     * document produces one Calcite sub-schema per semantic model, addressable by connect
     * operand.
     */
    @Override
    protected Map<String, Schema> getSubSchemaMap() {
        return ImmutableMap.of();
    }

    /** Signal to Calcite that this schema is safe to expose via {@code SchemaPlus.add(…)}. */
    @Override
    public boolean isMutable() {
        return false;
    }

    /**
     * Helper for tests that want the built schema without going through the JDBC connect path.
     * Wraps the schema in a Calcite {@link SchemaPlus} rooted under a caller-provided parent.
     */
    public SchemaPlus attachTo(SchemaPlus parent, String name) {
        return parent.add(name, this);
    }
}
