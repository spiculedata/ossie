/*
 *   Copyright 2026 Spicule Ltd
 *   Apache License, Version 2.0.
 */
package bi.saiku.ossie.sql;

import bi.saiku.ossie.OssieDocumentChecks;
import bi.saiku.ossie.OssieWarning;
import bi.saiku.ossie.OssieYamlReader;
import bi.saiku.ossie.model.OssieDocument;
import bi.saiku.ossie.model.SemanticModel;
import bi.saiku.ossie.sql.internal.DatasetSources;
import bi.saiku.ossie.sql.internal.FilterParameters;
import bi.saiku.ossie.sql.internal.OssieConnections;
import bi.saiku.ossie.sql.internal.OssieSchemaFactory;
import bi.saiku.ossie.sql.internal.OssieShelfSqlTranslator;
import bi.saiku.ossie.sql.internal.RelationshipKeys;
import java.io.IOException;
import java.io.Reader;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.ResultSetMetaData;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Properties;
import java.util.Set;
import java.util.function.Predicate;
import java.util.stream.Collectors;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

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

    private static final Logger log = LoggerFactory.getLogger(OssieEngine.class);

    /** SQLSTATE of a function or operator that does not exist. */
    private static final String UNDEFINED_FUNCTION = "42883";

    private final OssieDocument document;
    private final SemanticModel semantic;
    private final String jdbcUrl;
    private final Properties jdbcProperties;
    private final OssieShelfSqlTranslator translator;
    /** The engine's warehouse connection pool and the schemas its connections share. */
    private final OssieConnections connections;

    private OssieEngine(Builder b) {
        this.document = Objects.requireNonNull(b.document, "semanticModel is required");
        checkDocument(document);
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
        RelationshipKeys.requirePaired(resolved);
        this.semantic = resolved;
        this.jdbcUrl = Objects.requireNonNull(b.jdbcUrl, "jdbcUrl is required");
        this.jdbcProperties = new Properties();
        if (b.jdbcUsername != null) this.jdbcProperties.setProperty("user", b.jdbcUsername);
        if (b.jdbcPassword != null) this.jdbcProperties.setProperty("password", b.jdbcPassword);
        if (b.extraJdbcProperties != null) this.jdbcProperties.putAll(b.extraJdbcProperties);
        this.translator = new OssieShelfSqlTranslator(OssieSql2026Rewriter.TargetEngine.fromJdbcUrl(jdbcUrl));

        this.connections =
                new OssieConnections(resolved, document.getVersion(), jdbcUrl, b.jdbcUsername, b.jdbcPassword);
    }

    /**
     * Apply the reader's document checks ({@link OssieDocumentChecks#checkBuiltDocument}), so a
     * document built in code meets the same rules as one read from YAML. Problems that are only
     * warnings (legacy documents) are logged at WARN, unless the reader already recorded them as read
     * warnings of the document.
     *
     * @throws IllegalArgumentException when the document breaks a rule it must meet
     */
    private static void checkDocument(OssieDocument doc) {
        List<OssieWarning> problems;
        try {
            problems = OssieDocumentChecks.checkBuiltDocument(doc);
        } catch (IOException e) {
            throw new IllegalArgumentException(e.getMessage(), e);
        }
        for (OssieWarning w : problems) {
            if (!doc.getReadWarnings().contains(w)) log.warn("Ossie document: {}", w);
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
        try {
            return execute(query, value -> false);
        } catch (SQLException e) {
            if (!isUndefinedOperator(e)) throw e;
            // A Postgres ENUM column does not compare with a bound text value, only with a literal.
            // The bounds of a range stay bound: Calcite would compare two literals in its own order.
            Set<String> bounds = rangeBounds(query);
            return execute(query, value -> !bounds.contains(value));
        }
    }

    private OssieResult execute(OssieQuery query, Predicate<String> asLiterals) throws SQLException {
        String sql = compile(query);
        long start = System.currentTimeMillis();
        try (Connection conn = openConnection();
                PreparedStatement stmt = FilterParameters.prepare(
                        conn,
                        values -> translator.withFilterValues(values).translate(query, semantic, document.getVersion()),
                        asLiterals);
                ResultSet rs = stmt.executeQuery()) {
            return materialise(sql, rs, System.currentTimeMillis() - start, metricKeys(query));
        }
    }

    /** Whether the warehouse failed the query with Postgres's "operator does not exist". */
    private static boolean isUndefinedOperator(SQLException e) {
        Throwable cause = e;
        for (int depth = 0; cause != null && depth < 20; depth++, cause = cause.getCause()) {
            if (cause instanceof SQLException sql && UNDEFINED_FUNCTION.equals(sql.getSQLState())) return true;
        }
        return false;
    }

    /** The values of filters that together bound one field on both sides. */
    private static Set<String> rangeBounds(OssieQuery query) {
        Map<List<String>, List<String>> byField = new HashMap<>();
        for (OssieQuery.FilterExpr f : query.getFilters()) {
            String op = f.getOp() == null ? "EQ" : f.getOp().toUpperCase(Locale.ROOT);
            List<String> bounds =
                    switch (op) {
                        case "LT", "LTE", "GT", "GTE" -> Collections.singletonList(f.getValue());
                        case "BETWEEN" -> f.getValues();
                        default -> List.of();
                    };
            byField.computeIfAbsent(Arrays.asList(f.getDataset(), f.getField()), k -> new ArrayList<>())
                    .addAll(bounds == null ? List.of() : bounds);
        }
        Set<String> all = new HashSet<>();
        byField.values().stream().filter(bounds -> bounds.size() > 1).forEach(all::addAll);
        return all;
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
     * <p>Beside the model's schema, the hidden sub-schema {@code __<model>_jdbc} holds the
     * warehouse source tables the model's datasets read — only those. Connections share the
     * engine's warehouse connection pool and its catalog metadata, which is read once per engine
     * (build a new engine to see warehouse schema changes).
     *
     * <p>Caller closes the connection.
     *
     * @throws SQLException when the engine is closed or the warehouse can't be reached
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
        // overflows nor loses scale, and an AVG of an integer that keeps its fraction (see
        // OssieTypeSystem), for documents of every version. The same properties a connection over
        // OssieSchemaFactory needs.
        props.putAll(OssieSchemaFactory.connectionProperties(document.getVersion()));
        return connections.connect(props);
    }

    public OssieDocument getDocument() {
        return document;
    }

    public SemanticModel getSemanticModel() {
        return semantic;
    }

    /**
     * Release the engine's warehouse connections: closes its connection pool (idle connections
     * at once, borrowed ones as they are returned). Connections opened earlier fail once they need
     * the warehouse again; {@link #openConnection()} and the query methods fail afterwards.
     */
    @Override
    public void close() {
        try {
            connections.close();
        } catch (SQLException e) {
            throw new IllegalStateException("Failed to close the warehouse connection pool: " + e.getMessage(), e);
        }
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
