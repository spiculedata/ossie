/*
 *   Copyright 2026 Spicule Ltd
 *   Apache License, Version 2.0.
 */
package bi.saiku.ossie.sql;

import bi.saiku.ossie.OssieYamlReader;
import bi.saiku.ossie.model.OssieDocument;
import bi.saiku.ossie.model.SemanticModel;
import bi.saiku.ossie.sql.internal.DatasetSources;
import bi.saiku.ossie.sql.internal.FilterParameters;
import bi.saiku.ossie.sql.internal.OssieShelfSqlTranslator;
import bi.saiku.ossie.sql.internal.OssieTypeSystem;
import bi.saiku.ossie.sql.internal.PortableExpressions;
import com.fasterxml.jackson.core.util.DefaultPrettyPrinter;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.io.Reader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.ResultSetMetaData;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Properties;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * Execute {@link OssieQuery} shelf-state queries — or raw SQL — against an OSI semantic model
 * hosted on any JDBC warehouse. Thin, opinionated wrapper around the ossie-sql Calcite adapter.
 *
 * <p>Typical use:
 *
 * <pre>{@code
 * try (var engine = OssieEngine.builder()
 *         .semanticModel(Path.of("orders.ossie.yaml"))
 *         .jdbcUrl("jdbc:postgresql://warehouse:5432/analytics")
 *         .credentials("saiku_reader", "***")
 *         .build()) {
 *
 *     var query = OssieQuery.builder()
 *         .model("Orders")
 *         .factDataset("orders")
 *         .rows("customers", "customer_country")
 *         .values("total_revenue")
 *         .sortByMetric("total_revenue", "DESC")
 *         .limit(10)
 *         .build();
 *
 *     var result = engine.execute(query);
 *     result.getRecords().forEach(System.out::println);
 * }
 * }</pre>
 *
 * <p>The engine also exposes {@link #openConnection()} — a {@link Connection} that speaks JDBC
 * with the Ossie datasets registered as virtual Calcite schemas / tables. That lets any tool that
 * already speaks JDBC (a BI editor, an ORM, an LLM code path) query the same semantic model
 * without going through the shelf-state builder.
 *
 * <p>The engine is safe to reuse across threads for {@link #execute} and {@link #compile}. Each
 * call to {@link #openConnection()} returns a fresh short-lived JDBC connection.
 */
public final class OssieEngine implements AutoCloseable {

    private final OssieDocument document;
    private final SemanticModel semantic;
    private final String jdbcUrl;
    private final Properties jdbcProperties;
    private final OssieShelfSqlTranslator translator;
    private final Path calciteModelFile;
    /** True for a 0.3.0.dev0 document, whose expressions all get OSSIE_SQL_2026 semantics. */
    private final boolean usesOssieSemantics;

    private OssieEngine(Builder b) {
        this.document = Objects.requireNonNull(b.document, "semanticModel is required");
        SemanticModel resolved = null;
        for (SemanticModel m : document.getEffectiveSemanticModels()) {
            if (b.modelName == null || b.modelName.equalsIgnoreCase(m.getName())) {
                resolved = m;
                break;
            }
        }
        if (resolved == null) {
            throw new IllegalArgumentException(
                    "No semantic model named '" + b.modelName + "' in the Ossie document. Available: "
                            + document.getEffectiveSemanticModels().stream()
                                    .map(SemanticModel::getName)
                                    .toList());
        }
        DatasetSources.requireSupported(resolved);
        this.semantic = resolved;
        this.usesOssieSemantics = PortableExpressions.usesOssieSemantics(document.getVersion());
        this.jdbcUrl = Objects.requireNonNull(b.jdbcUrl, "jdbcUrl is required");
        this.jdbcProperties = new Properties();
        if (b.jdbcUsername != null) this.jdbcProperties.setProperty("user", b.jdbcUsername);
        if (b.jdbcPassword != null) this.jdbcProperties.setProperty("password", b.jdbcPassword);
        if (b.extraJdbcProperties != null) this.jdbcProperties.putAll(b.extraJdbcProperties);
        this.translator = new OssieShelfSqlTranslator(OssieSql2026Rewriter.TargetEngine.fromJdbcUrl(jdbcUrl));

        try {
            this.calciteModelFile = writeCalciteModelFile();
        } catch (IOException e) {
            throw new IllegalStateException("Failed to materialise Calcite model JSON: " + e.getMessage(), e);
        }
    }

    /**
     * Compile a shelf-state query to SQL without executing it, for previews and auditing. The
     * returned SQL is readable and runnable: it is what {@link #execute(OssieQuery)} runs, except
     * that every filter value appears as a string literal (quotes doubled), which Calcite converts
     * to the type of the column it is compared with.
     *
     * <p>{@link #execute(OssieQuery)} does not run this text as is: it passes filter values on
     * character columns as bind parameters and writes the others as literals of the column's type
     * (see {@link FilterParameters}).
     */
    public String compile(OssieQuery query) {
        return translator.translate(query, semantic, document.getVersion());
    }

    /**
     * Execute a shelf-state query and return typed records. Opens a fresh JDBC connection for
     * the duration of the call; closes it before returning. Filter values on character columns
     * are bound as parameters, so they reach the warehouse unchanged; {@link
     * OssieResult#getGeneratedSql()} carries the {@link #compile(OssieQuery)} preview.
     */
    public OssieResult execute(OssieQuery query) throws SQLException {
        String sql = compile(query);
        long start = System.currentTimeMillis();
        try (Connection conn = openConnection();
                PreparedStatement stmt = FilterParameters.prepare(conn, values -> translator
                        .withFilterValues(values)
                        .translate(query, semantic, document.getVersion()));
                ResultSet rs = stmt.executeQuery()) {
            return materialise(sql, rs, System.currentTimeMillis() - start, metricKeys(query));
        }
    }

    /**
     * Execute an arbitrary SQL string against the same Calcite connection. Useful for tools that
     * want to author their own SQL (agent LLMs that write joins directly, BI query editors,
     * dbt-style ELT that treats the semantic model as a source).
     */
    public OssieResult executeSql(String sql) throws SQLException {
        long start = System.currentTimeMillis();
        try (Connection conn = openConnection();
                PreparedStatement stmt = conn.prepareStatement(sql);
                ResultSet rs = stmt.executeQuery()) {
            return materialise(sql, rs, System.currentTimeMillis() - start, Set.of());
        }
    }

    /**
     * Open a fresh JDBC connection over the Ossie model. The returned connection speaks
     * Calcite JDBC — datasets appear as virtual tables under the default schema, metrics as
     * virtual view tables, and relationships get auto-joined at plan time. Suitable for any tool
     * that speaks JDBC.
     *
     * <p>Caller closes the connection.
     */
    public Connection openConnection() throws SQLException {
        try {
            Class.forName("org.apache.calcite.jdbc.Driver");
        } catch (ClassNotFoundException e) {
            throw new SQLException(
                    "Calcite JDBC driver not on the classpath. Add org.apache.calcite:calcite-core to your build.", e);
        }
        Properties props = new Properties();
        props.putAll(jdbcProperties);
        // caseSensitive=false lets our double-quoted identifiers resolve to warehouse columns
        // regardless of the operator's chosen case in the YAML.
        props.setProperty("caseSensitive", "false");
        // 38-digit DECIMALs, so OSSIE_SQL_2026 true division of wide integers and decimals neither
        // overflows nor loses scale (see OssieTypeSystem). Legacy documents keep Calcite's default.
        if (usesOssieSemantics) props.setProperty("typeSystem", OssieTypeSystem.class.getName() + "#INSTANCE");
        // schemaFactory-provided models get discovered via `model` connection property.
        String calciteUrl = "jdbc:calcite:model=" + calciteModelFile.toAbsolutePath();
        return DriverManager.getConnection(calciteUrl, props);
    }

    public OssieDocument getDocument() {
        return document;
    }

    public SemanticModel getSemanticModel() {
        return semantic;
    }

    @Override
    public void close() {
        try {
            Files.deleteIfExists(calciteModelFile);
        } catch (IOException ignore) {
            // Best-effort cleanup; the temp file will get GC'd by the OS eventually.
        }
    }

    /**
     * Write the Calcite {@code model.json} descriptor that points at our SchemaFactory + carries
     * the warehouse JDBC URL through as an operand. Reused for every connection this engine
     * hands out.
     */
    private Path writeCalciteModelFile() throws IOException {
        ObjectMapper json = new ObjectMapper();
        Map<String, Object> root = new LinkedHashMap<>();
        root.put("version", "1.0");
        root.put("defaultSchema", semantic.getName());

        Map<String, Object> schema = new LinkedHashMap<>();
        schema.put("name", semantic.getName());
        schema.put("type", "custom");
        schema.put("factory", "bi.saiku.ossie.sql.internal.OssieSchemaFactory");

        Map<String, Object> operand = new LinkedHashMap<>();
        operand.put("jdbcUrl", jdbcUrl);
        if (jdbcProperties.getProperty("user") != null) {
            operand.put("jdbcUser", jdbcProperties.getProperty("user"));
        }
        if (jdbcProperties.getProperty("password") != null) {
            operand.put("jdbcPassword", jdbcProperties.getProperty("password"));
        }
        operand.put("modelName", semantic.getName());
        // Inline the Ossie YAML — the factory reads it back through OssieYamlReader on schema
        // registration. Keeps the engine usable when the source YAML came from an in-memory string
        // rather than a filesystem path.
        operand.put("ossieDocumentInline", new bi.saiku.ossie.OssieYamlWriter().writeAsString(document));

        schema.put("operand", operand);
        root.put("schemas", List.of(schema));

        Path tmp = Files.createTempFile("ossie-calcite-model-", ".json");
        try (var out = Files.newBufferedWriter(tmp)) {
            json.writer(new DefaultPrettyPrinter()).writeValue(out, root);
        }
        return tmp;
    }

    /** Result keys of a query's values: metrics, even when named {@code dataset.metric}. */
    private static Set<String> metricKeys(OssieQuery query) {
        return query.getValues().stream().map(OssieQuery.MetricRef::getMetric).collect(Collectors.toUnmodifiableSet());
    }

    private OssieResult materialise(String sql, ResultSet rs, long runtimeMs, Set<String> metricKeys)
            throws SQLException {
        ResultSetMetaData md = rs.getMetaData();
        int n = md.getColumnCount();
        List<OssieResult.Column> columns = new ArrayList<>();
        String[] keys = new String[n];
        for (int i = 1; i <= n; i++) {
            String key = md.getColumnLabel(i);
            keys[i - 1] = key;
            String type = metricKeys.contains(key) || !key.contains(".") ? "metric" : "dimension";
            columns.add(new OssieResult.Column(key, type, md.getColumnTypeName(i)));
        }
        List<Map<String, Object>> records = new ArrayList<>();
        while (rs.next()) {
            Map<String, Object> row = new LinkedHashMap<>();
            for (int i = 1; i <= n; i++) row.put(keys[i - 1], rs.getObject(i));
            records.add(row);
        }
        return new OssieResult(sql, columns, records, runtimeMs);
    }

    public static Builder builder() {
        return new Builder();
    }

    /**
     * Fluent construction. At minimum you must supply a semantic model (as an
     * {@link OssieDocument}, a path to a YAML file, or an inline YAML string) and a JDBC URL for
     * the warehouse the Ossie datasets are backed by. Credentials are optional and pass through
     * to the JDBC driver via standard {@code user} / {@code password} properties.
     */
    public static final class Builder {
        private OssieDocument document;
        private String modelName;
        private String jdbcUrl;
        private String jdbcUsername;
        private String jdbcPassword;
        private Properties extraJdbcProperties;

        public Builder semanticModel(OssieDocument doc) {
            this.document = doc;
            return this;
        }

        public Builder semanticModel(Path yamlOrJson) throws IOException {
            this.document = new OssieYamlReader().read(yamlOrJson);
            return this;
        }

        public Builder semanticModel(Reader reader) throws IOException {
            this.document = new OssieYamlReader().read(reader);
            return this;
        }

        public Builder semanticModelYaml(String yamlText) throws IOException {
            this.document = new OssieYamlReader().readString(yamlText);
            return this;
        }

        /**
         * Select a specific semantic model by name when the OSI document declares more than one.
         * When omitted, the first model is used.
         */
        public Builder model(String name) {
            this.modelName = name == null ? null : name.toLowerCase(Locale.ROOT);
            return this;
        }

        public Builder jdbcUrl(String url) {
            this.jdbcUrl = url;
            return this;
        }

        public Builder credentials(String user, String password) {
            this.jdbcUsername = user;
            this.jdbcPassword = password;
            return this;
        }

        /**
         * Extra JDBC properties passed to the warehouse driver. Merged with any credentials set
         * via {@link #credentials}.
         */
        public Builder jdbcProperties(Properties props) {
            this.extraJdbcProperties = props;
            return this;
        }

        public OssieEngine build() {
            return new OssieEngine(this);
        }
    }
}
