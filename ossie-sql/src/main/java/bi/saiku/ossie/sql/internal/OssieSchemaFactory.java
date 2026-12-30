/*
 *   Copyright 2026 Spicule Ltd
 *   Apache License, Version 2.0.
 */
package bi.saiku.ossie.sql.internal;

import bi.saiku.ossie.OssieYamlReader;
import bi.saiku.ossie.model.OssieDocument;
import bi.saiku.ossie.sql.OssieSql2026Rewriter.TargetEngine;
import java.io.IOException;
import java.nio.file.Path;
import java.util.Map;
import java.util.Properties;
import javax.sql.DataSource;
import org.apache.calcite.adapter.jdbc.JdbcSchema;
import org.apache.calcite.schema.Schema;
import org.apache.calcite.schema.SchemaFactory;
import org.apache.calcite.schema.SchemaPlus;
import org.apache.calcite.sql.SqlDialectFactory;

/**
 * Calcite entry point for the Ossie semantic layer.
 *
 * <p>Instantiated by Calcite when a JDBC connect URL references this class through a JSON model
 * file — see the Calcite adapter docs. Typical connect model:
 *
 * <pre>{@code
 * {
 *   "version": "1.0",
 *   "defaultSchema": "SALES",
 *   "schemas": [
 *     {
 *       "name": "SALES",
 *       "type": "custom",
 *       "factory": "org.saiku.sql.adapter.OssieSchemaFactory",
 *       "operand": {
 *         "ossieYaml": "/path/to/schema.ossie.yaml",
 *         "modelName": "Sales",
 *         "jdbcUrl": "jdbc:postgresql://localhost:5432/warehouse",
 *         "jdbcUser": "app",
 *         "jdbcPassword": "..."
 *       }
 *     }
 *   ]
 * }
 * }</pre>
 *
 * <p>Operand keys:
 *
 * <ul>
 *   <li>{@code ossieYaml} (required) — path to the Ossie YAML file.
 *   <li>{@code modelName} (optional) — which {@code semantic_model[]} entry to expose when the
 *       document carries multiple; defaults to the first one.
 *   <li>{@code jdbcUrl} / {@code jdbcUser} / {@code jdbcPassword} (optional but strongly
 *       encouraged) — where the actual data lives. There is no operand for warehouse driver
 *       properties (the counterpart of {@link bi.saiku.ossie.sql.OssieEngine.Builder#jdbcProperties}):
 *       put driver settings, such as a default schema or SSL options, in {@code jdbcUrl}.
 *       Without them, the Ossie datasets surface as
 *       queryable virtual tables with no rows — useful only for schema-introspection tests.
 * </ul>
 *
 * <p>Connection properties: the Calcite connection must be opened with {@link
 * #connectionProperties} ({@code typeSystem=bi.saiku.ossie.sql.internal.OssieTypeSystem#INSTANCE}),
 * the type system {@link bi.saiku.ossie.sql.OssieEngine#openConnection()} uses, for a document of
 * any version (legacy {@code 0.1.x} and {@code 0.2.0.dev0} documents too, so {@code AVG} of an
 * integer keeps its fraction); queries that read the model fail without it ({@link
 * WarehouseTable}).
 */
public class OssieSchemaFactory implements SchemaFactory {

    static {
        // Install the auto-join GLOBALLY ahead of every Calcite statement's program
        // (OssieAutoJoinRule.installPlannerHook). It leaves queries that read no Ossie dataset
        // unchanged, so it is safe to install globally.
        //
        // Timing: this static block runs when Calcite first loads OssieSchemaFactory (via
        // Class.forName reflection driven by the connect model's "factory" operand), which
        // happens BEFORE the first query is prepared. So the hook is already installed by the
        // time the first query needs it.
        OssieAutoJoinRule.installPlannerHook();
        ReadOnlyTables.install();
        UntypedGuard.install();
        ExactComparisons.install();
        UntypedColumnUses.install();
        ParameterFit.install();
        InListConversion.install();
        LiteralTimeTruncation.install();
        SubMillisecondLiterals.install();
        RowValueInRewrite.install();
        SubQueryFilters.install();
    }

    public static final String OP_OSSIE_YAML = "ossieYaml";

    /**
     * Inline OSI YAML string. Alternative to {@link #OP_OSSIE_YAML} when the document is already
     * in memory, so a Calcite model can carry it without a separate YAML file.
     */
    public static final String OP_OSSIE_YAML_INLINE = "ossieDocumentInline";

    public static final String OP_MODEL_NAME = "modelName";
    public static final String OP_JDBC_URL = "jdbcUrl";
    public static final String OP_JDBC_USER = "jdbcUser";
    public static final String OP_JDBC_PASSWORD = "jdbcPassword";

    /** Calcite connection property that names the connection's type system. */
    public static final String TYPE_SYSTEM_PROPERTY = "typeSystem";

    /** The {@value #TYPE_SYSTEM_PROPERTY} a connection over this factory needs. */
    public static final String TYPE_SYSTEM = "bi.saiku.ossie.sql.internal.OssieTypeSystem#INSTANCE";

    /**
     * The Calcite connection properties a connection over this factory needs for a document of
     * {@code documentVersion}, beyond the model: {@value #TYPE_SYSTEM_PROPERTY}={@value
     * #TYPE_SYSTEM}, for every version (legacy documents too, since 0.2.0). Calcite fixes a
     * connection's type system when it opens the connection, before it reads the model, so the
     * factory cannot set it; pass these with the connect properties or append them to the URL as
     * {@code ;typeSystem=...}.
     *
     * @return a new, modifiable set of properties
     */
    public static Properties connectionProperties(String documentVersion) {
        Properties props = new Properties();
        props.setProperty(TYPE_SYSTEM_PROPERTY, TYPE_SYSTEM);
        return props;
    }

    @Override
    public Schema create(SchemaPlus parentSchema, String name, Map<String, Object> operand) {
        String ossieYaml = (String) operand.get(OP_OSSIE_YAML);
        String ossieYamlInline = (String) operand.get(OP_OSSIE_YAML_INLINE);
        if (ossieYaml == null && ossieYamlInline == null) {
            throw new IllegalArgumentException("OssieSchemaFactory: one of '" + OP_OSSIE_YAML + "' (file path) or '"
                    + OP_OSSIE_YAML_INLINE + "' (inline YAML) is required");
        }
        String modelName = (String) operand.get(OP_MODEL_NAME);
        String jdbcUrl = (String) operand.get(OP_JDBC_URL);
        String jdbcUser = (String) operand.get(OP_JDBC_USER);
        String jdbcPassword = (String) operand.get(OP_JDBC_PASSWORD);

        OssieDocument doc;
        try {
            doc = ossieYamlInline != null
                    ? new OssieYamlReader().readString(ossieYamlInline)
                    : new OssieYamlReader().read(Path.of(ossieYaml));
        } catch (IOException e) {
            String source = ossieYamlInline != null ? "(inline document)" : ossieYaml;
            throw new RuntimeException(
                    "OssieSchemaFactory: failed to read Ossie YAML at " + source + ": " + e.getMessage(), e);
        }

        var models = doc.getEffectiveSemanticModels();
        String source = ossieYamlInline != null ? "(inline document)" : ossieYaml;
        if (models.isEmpty()) {
            throw new IllegalStateException("OssieSchemaFactory: Ossie document at " + source
                    + " has zero semantic models — check the exporter didn't skip every cube");
        }
        var chosen = models.get(0);
        if (modelName != null) {
            chosen = models.stream()
                    .filter(m -> modelName.equals(m.getName()))
                    .findFirst()
                    .orElseThrow(() -> new IllegalStateException("OssieSchemaFactory: no semantic model named '"
                            + modelName + "' in " + source + "; available: "
                            + models.stream().map(m -> m.getName()).toList()));
        }
        ModelChecks.requireUsable(chosen, doc.getVersion());
        DatasetSources.requireSupported(chosen);
        RelationshipKeys.requirePaired(chosen);
        // Attach the JDBC warehouse as a hidden sub-schema of parentSchema. Calcite's JdbcSchema
        // constructor requires a SchemaPlus with a real parent (it walks up via
        // getParentSchema() during query planning); passing null causes NPE the moment the
        // planner touches the schema, hence the sub-schema attach trick used by other adapters.
        JdbcSchema jdbc = null;
        String hiddenName = null;
        if (jdbcUrl != null && !jdbcUrl.isBlank()) {
            DataSource ds = WarehouseDatetimeBinds.wrap(DuckDbTimestampTzReads.wrapIfDuckDb(
                    JdbcSchema.dataSource(jdbcUrl, null, jdbcUser, jdbcPassword), jdbcUrl));
            hiddenName = OssieConnections.warehouseSchemaName(name);
            // Pick the pushdown SQL dialect. Calcite's default factory can't identify DuckDB
            // (reached here via the Quack wire driver, jdbc:quack:), so it falls back to a dialect
            // that unparses string casts as `CAST(x AS VARCHAR(n) CHARACTER SET "ISO-8859-1")` —
            // valid ANSI, but DuckDB rejects the CHARACTER SET clause, so every query carrying a
            // text-column filter fails at execution. DuckDB is Postgres-compatible on the wire and
            // Calcite's Postgres dialect omits the charset, so force it for quack/duckdb URLs and
            // leave every other warehouse on the default auto-detection.
            // OssieSqlDialects keeps that and describes DuckDB's native NULL ordering (and, for a
            // 0.3.0.dev0 document, H2's) so Calcite emits explicit NULLS FIRST/LAST where Ossie's
            // default placement differs; for a 0.3.0.dev0 document (all OSSIE_SQL_2026) it also
            // allows the 38-digit DECIMAL casts that true division needs.
            SqlDialectFactory dialectFactory = OssieSqlDialects.forJdbcUrl(jdbcUrl, doc.getVersion());
            // Register the JdbcSchema directly under the root using SchemaPlus.add so Calcite's
            // planner can find it by name when resolving ViewTable SQL that references it. Note
            // the JdbcSchema is registered with parent=null via SchemaPlus.add — Calcite fills
            // in the parent reference when it installs the sub-schema. It exposes only the
            // source tables of the model's datasets.
            jdbc = ModelTablesJdbcSchema.create(
                    parentSchema,
                    hiddenName,
                    ds,
                    JdbcSchema.createDialect(dialectFactory, ds),
                    chosen,
                    doc.getVersion(),
                    TargetEngine.fromJdbcUrl(jdbcUrl));
            parentSchema.add(hiddenName, jdbc);
        }
        OssieSchema schema =
                new OssieSchema(chosen, jdbc, hiddenName, doc.getVersion(), TargetEngine.fromJdbcUrl(jdbcUrl));
        // Metric-view SQL qualifies dataset references as "<name>"."<dataset>" so Calcite's
        // parser resolves them across schemas. The factory's own name arg is the authoritative
        // source — Calcite hasn't installed the sub-schema yet at this point, so we can't read
        // it from parentSchema.
        schema.bindSchemaName(name);
        return schema;
    }
}
