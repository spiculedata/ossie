/*
 *   Copyright 2026 Spicule Ltd
 *   Apache License, Version 2.0.
 */
package bi.saiku.ossie.sql;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.math.BigDecimal;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.Statement;
import java.util.Map;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

/**
 * The engine over a {@code 0.3.0.dev0} document: keys, relationships and metric expressions name
 * dataset fields (upstream #486), model-scoped metrics qualify them as {@code dataset.field},
 * dataset-scoped metrics use unqualified fields and {@code source.column}, and a model metric may
 * evaluate a dataset metric with {@code AGG(dataset.metric)}. Field names deliberately differ from
 * the warehouse column names, so a resolver that read them as columns would fail.
 */
class CurrentDocumentEngineTest {

    private static Path warehouseDir;
    private static String jdbcUrl;

    static final String MODEL =
            """
            version: 0.3.0.dev0
            name: Orders
            datasets:
            - name: orders
              source: {kind: table, identifier: [FCT_ORDERS]}
              primary_key: [order_id]
              fields:
              - {name: order_id, expression: {sql: ID}}
              - {name: customer_ref, expression: {sql: CUSTOMER_ID}}
              - {name: amount, expression: {sql: ORDER_TOTAL}}
              - {name: amount_cents, expression: {sql: ORDER_TOTAL * 100}}
              metrics:
              - {name: total_amount, expression: {sql: SUM(amount)}}
              - {name: order_count, expression: {sql: COUNT(order_id)}}
              - {name: max_raw_total, expression: {sql: MAX(source.ORDER_TOTAL)}}
            - name: customers
              source: DIM_CUSTOMERS
              primary_key: [customer_key]
              fields:
              - {name: customer_key, expression: {sql: ID}}
              - {name: country, expression: {sql: COUNTRY}}
              - {name: country_lower, expression: {sql: LOWER(COUNTRY)}}
              metrics:
              - {name: customer_count, expression: {sql: COUNT(customer_key)}}
            relationships:
            - name: orders_to_customers
              from: orders
              to: customers
              from_columns: [customer_ref]
              to_columns: [customer_key]
              cardinality: ManyToOne
            metrics:
            - {name: revenue, expression: {sql: SUM(orders.amount)}}
            - {name: revenue_cents, expression: {sql: SUM(orders.amount_cents)}}
            - name: revenue_per_customer
              expression: {sql: AGG(orders.total_amount) / COUNT(DISTINCT customers.customer_key)}
            - {name: customer_total, expression: {sql: AGG(customers.customer_count)}}
            """;

    /** {@link #MODEL} without its relationships block: orders and customers have no join path. */
    static final String NO_RELATIONSHIPS =
            MODEL.substring(0, MODEL.indexOf("relationships:")) + MODEL.substring(MODEL.indexOf("\nmetrics:") + 1);

    /** {@link #MODEL} plus a countries dataset reached from orders only through customers. */
    static final String SNOWFLAKE = MODEL.replace(
            "relationships:\n",
            """
                    - name: countries
                      source: DIM_COUNTRIES
                      primary_key: [code]
                      fields:
                      - {name: code, expression: {sql: CODE}}
                      - {name: country_name, expression: {sql: NAME}}
                    relationships:
                    - {name: customers_to_countries, from: customers, to: countries, from_columns: [country],
                       to_columns: [code], cardinality: ManyToOne}
                    """);

    @BeforeAll
    static void seedH2() throws Exception {
        warehouseDir = Files.createTempDirectory("ossie-current-doc-");
        jdbcUrl = "jdbc:h2:" + warehouseDir.resolve("orders").toAbsolutePath() + ";MODE=PostgreSQL;AUTO_SERVER=TRUE";
        try (Connection conn = java.sql.DriverManager.getConnection(jdbcUrl, "sa", "");
                Statement st = conn.createStatement()) {
            st.execute("CREATE TABLE DIM_CUSTOMERS (ID INT PRIMARY KEY, COUNTRY VARCHAR(2))");
            st.execute("CREATE TABLE FCT_ORDERS (ID INT PRIMARY KEY, CUSTOMER_ID INT, ORDER_TOTAL DECIMAL(10,2))");
            st.execute("CREATE TABLE DIM_COUNTRIES (CODE VARCHAR(2) PRIMARY KEY, NAME VARCHAR(32))");
            st.execute("INSERT INTO DIM_COUNTRIES VALUES ('US','United States'),('GB','United Kingdom'),"
                    + "('DE','Germany')");
            st.execute("INSERT INTO DIM_CUSTOMERS VALUES (1,'US'),(2,'US'),(3,'GB'),(4,'DE')");
            st.execute("INSERT INTO FCT_ORDERS VALUES (1,1,42.50),(2,2,155.00),(3,3,18.75),(4,4,220.00),"
                    + "(5,1,36.00),(6,2,175.75),(7,3,51.00),(8,4,95.00)");
        }
    }

    @AfterAll
    static void teardown() throws IOException {
        try (var walk = Files.walk(warehouseDir)) {
            walk.sorted(java.util.Comparator.reverseOrder()).map(Path::toFile).forEach(java.io.File::delete);
        }
    }

    private static OssieEngine engine(String yaml) throws IOException {
        return OssieEngine.builder()
                .semanticModelYaml(yaml)
                .jdbcUrl(jdbcUrl)
                .credentials("sa", "")
                .build();
    }

    private static OssieQuery.Builder query() {
        return OssieQuery.builder().model("Orders").factDataset("orders");
    }

    private static BigDecimal decimal(Object v) {
        return new BigDecimal(v.toString());
    }

    @Test
    void modelMetricResolvesQualifiedFieldReferences() throws Exception {
        try (var engine = engine(MODEL)) {
            var row = engine.execute(
                            query().values("revenue").values("revenue_cents").build())
                    .getRecords()
                    .get(0);
            assertEquals(0, new BigDecimal("794.00").compareTo(decimal(row.get("revenue"))));
            assertEquals(0, new BigDecimal("79400").compareTo(decimal(row.get("revenue_cents"))));
        }
    }

    @Test
    void relationshipJoinsOnFieldsNotColumns() throws Exception {
        try (var engine = engine(MODEL)) {
            OssieResult r = engine.execute(query().rows("customers", "country")
                    .values("revenue")
                    .sortByMetric("revenue", "DESC")
                    .build());
            assertEquals(3, r.getRowCount());
            assertEquals("US", r.getRecords().get(0).get("customers.country"));
            assertEquals(
                    0,
                    new BigDecimal("409.25")
                            .compareTo(decimal(r.getRecords().get(0).get("revenue"))));
        }
    }

    @Test
    void computedFieldsGroupAndFilter() throws Exception {
        try (var engine = engine(MODEL)) {
            OssieResult r = engine.execute(query().rows("customers", "country_lower")
                    .values("revenue")
                    .filter("customers", "country_lower", "EQ", "gb")
                    .build());
            assertEquals(1, r.getRowCount(), r.getGeneratedSql());
            assertEquals("gb", r.getRecords().get(0).get("customers.country_lower"));
            assertEquals(
                    0,
                    new BigDecimal("69.75")
                            .compareTo(decimal(r.getRecords().get(0).get("revenue"))));
        }
    }

    @Test
    void datasetScopedMetricsResolveFieldsAndSourceColumns() throws Exception {
        try (var engine = engine(MODEL)) {
            OssieResult r = engine.execute(query().values("orders.total_amount")
                    .values("orders.order_count")
                    .values("orders.max_raw_total")
                    .build());
            Map<String, Object> row = r.getRecords().get(0);
            assertEquals(0, new BigDecimal("794.00").compareTo(decimal(row.get("orders.total_amount"))));
            assertEquals(8L, ((Number) row.get("orders.order_count")).longValue());
            assertEquals(0, new BigDecimal("220.00").compareTo(decimal(row.get("orders.max_raw_total"))));
            assertTrue(
                    r.getColumns().stream().allMatch(c -> c.getType().equals("metric")),
                    r.getColumns().toString());
        }
    }

    @Test
    void modelMetricEvaluatesADatasetMetricWithAgg() throws Exception {
        try (var engine = engine(MODEL)) {
            OssieResult r = engine.execute(query().rows("customers", "country")
                    .values("revenue_per_customer")
                    .filter("customers", "country", "EQ", "US")
                    .build());
            // US: (42.50 + 36.00 + 155.00 + 175.75) / 2 customers
            assertEquals(
                    0,
                    new BigDecimal("204.625")
                            .compareTo(decimal(r.getRecords().get(0).get("revenue_per_customer"))),
                    r.getGeneratedSql());
        }
    }

    @Test
    void unqualifiedFieldInAModelMetricIsRejected() throws Exception {
        String yaml = MODEL.replace("SUM(orders.amount)}", "SUM(amount)}");
        try (var engine = engine(yaml)) {
            IllegalArgumentException e = assertThrows(
                    IllegalArgumentException.class,
                    () -> engine.compile(query().values("revenue").build()));
            assertTrue(e.getMessage().contains("dataset.field"), e.getMessage());
        }
    }

    @Test
    void sourceColumnInAModelMetricIsRejected() throws Exception {
        String yaml = MODEL.replace("SUM(orders.amount)}", "SUM(orders.ORDER_TOTAL)}");
        try (var engine = engine(yaml)) {
            IllegalArgumentException e = assertThrows(
                    IllegalArgumentException.class,
                    () -> engine.compile(query().values("revenue").build()));
            assertTrue(e.getMessage().contains("ORDER_TOTAL"), e.getMessage());
        }
    }

    @Test
    void aggOfASourceMeasureIsRejectedBecauseSourcesAreNotMeasureRelations() throws Exception {
        String yaml = MODEL.replace("MAX(source.ORDER_TOTAL)", "AGG(source.ORDER_TOTAL)");
        try (var engine = engine(yaml)) {
            IllegalArgumentException e = assertThrows(
                    IllegalArgumentException.class,
                    () -> engine.compile(query().values("orders.max_raw_total").build()));
            assertTrue(e.getMessage().contains("measure"), e.getMessage());
        }
    }

    @Test
    void anUnsupportedSourceKindIsRejected() {
        String yaml = MODEL.replace("source: DIM_CUSTOMERS", "source: {kind: query, sql: select 1}");
        IllegalArgumentException e = assertThrows(IllegalArgumentException.class, () -> engine(yaml));
        assertTrue(e.getMessage().contains("query"), e.getMessage());
    }

    @Test
    void portableSqlWinsOverAnAnsiDialectEntry() throws Exception {
        String yaml = MODEL.replace(
                "- {name: revenue, expression: {sql: SUM(orders.amount)}}",
                "- name: revenue\n  expression:\n    sql: SUM(orders.amount)\n"
                        + "    nonportable_dialects: [{dialect: ANSI_SQL, expression: 'COUNT(*)'}]");
        try (var engine = engine(yaml)) {
            String sql = engine.compile(query().values("revenue").build());
            assertTrue(sql.contains("SUM"), sql);
        }
    }

    @Test
    void compiledSqlUsesFieldExpressions() throws Exception {
        try (var engine = engine(MODEL)) {
            String sql = engine.compile(
                    query().rows("customers", "country").values("revenue").build());
            assertTrue(sql.contains("\"customers\".\"COUNTRY\""), sql);
            assertTrue(sql.contains("\"orders\".\"ORDER_TOTAL\""), sql);
            // Wide-table lowering (Section 5.4): the home dataset (its rows numbered, to count each
            // once per group) LEFT JOINs the dimension dataset on the source columns of the
            // relationship's key fields.
            assertTrue(
                    sql.contains(
                            "AS \"orders\" LEFT JOIN \"customers\" ON \"orders\".\"CUSTOMER_ID\" = \"customers\".\"ID\""),
                    sql);
        }
    }

    @Test
    void datasetsWithNoJoinPathAreRejectedInsteadOfCrossJoined() throws Exception {
        try (var engine = engine(NO_RELATIONSHIPS)) {
            OssieJoinPathException e = assertThrows(
                    OssieJoinPathException.class,
                    () -> engine.execute(query().rows("customers", "country")
                            .values("revenue")
                            .build()));
            assertTrue(e.getMessage().contains("orders"), e.getMessage());
            assertTrue(e.getMessage().contains("customers"), e.getMessage());
        }
    }

    @Test
    void aModelMetricOverUnconnectedDatasetsNeedsAPathOnlyToItsDimensions() throws Exception {
        try (var engine = engine(NO_RELATIONSHIPS)) {
            // Without dimensions each component is evaluated over its own home dataset, so no path
            // is needed (wide_table_semantics.md Sections 5.2, 5.3, Appendix B.4): 794.00 / 4.
            OssieResult r =
                    engine.execute(query().values("revenue_per_customer").build());
            assertEquals(
                    0,
                    new BigDecimal("198.5")
                            .compareTo(decimal(r.getRecords().get(0).get("revenue_per_customer"))),
                    r.getGeneratedSql());
            // A dimension the orders component cannot reach is rejected.
            OssieJoinPathException e = assertThrows(
                    OssieJoinPathException.class,
                    () -> engine.compile(query().rows("customers", "country")
                            .values("revenue_per_customer")
                            .build()));
            assertTrue(e.getMessage().contains("revenue_per_customer"), e.getMessage());
            assertEquals("E_NO_PATH", e.getCode(), e.getMessage());
        }
    }

    @Test
    void anIntermediateDatasetIsJoinedToReachADistantOne() throws Exception {
        try (var engine = engine(SNOWFLAKE)) {
            OssieResult r = engine.execute(query().rows("countries", "country_name")
                    .values("revenue")
                    .sortByMetric("revenue", "DESC")
                    .build());
            assertEquals(3, r.getRowCount(), r.getGeneratedSql());
            assertEquals("United States", r.getRecords().get(0).get("countries.country_name"), r.getGeneratedSql());
            assertEquals(
                    0,
                    new BigDecimal("409.25")
                            .compareTo(decimal(r.getRecords().get(0).get("revenue"))),
                    r.getGeneratedSql());
            assertTrue(r.getGeneratedSql().contains("\"customers\""), r.getGeneratedSql());
        }
    }

    @Test
    void aShelfFieldOnTheManySideOfAnAggregatedDatasetIsRejectedAsFanOut() throws Exception {
        try (var engine = engine(MODEL)) {
            IllegalArgumentException e = assertThrows(
                    IllegalArgumentException.class,
                    () -> engine.compile(query().rows("orders", "order_id")
                            .values("customer_total")
                            .build()));
            assertTrue(e.getMessage().contains("fan out"), e.getMessage());
            assertTrue(e.getMessage().contains("orders"), e.getMessage());
            // Without the many side in the query it is allowed.
            engine.compile(OssieQuery.builder()
                    .model("Orders")
                    .factDataset("customers")
                    .rows("customers", "country")
                    .values("customer_total")
                    .build());
        }
    }

    @Test
    void anExpressionWithOnlyNonPortableDialectsIsRejected() throws Exception {
        String yaml = MODEL.replace(
                "- {name: revenue, expression: {sql: SUM(orders.amount)}}",
                "- name: revenue\n  expression:\n"
                        + "    nonportable_dialects: [{dialect: ANSI_SQL, expression: 'SUM(orders.amount)'}]");
        try (var engine = engine(yaml)) {
            IllegalArgumentException e = assertThrows(
                    IllegalArgumentException.class,
                    () -> engine.compile(query().values("revenue").build()));
            assertTrue(e.getMessage().contains("no portable sql"), e.getMessage());
            assertTrue(e.getMessage().contains("opaque"), e.getMessage());
        }
    }
}
