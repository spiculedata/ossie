/*
 *   Copyright 2026 Spicule Ltd
 *   Apache License, Version 2.0.
 */
package bi.saiku.ossie.sql;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.Statement;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

/**
 * End-to-end integration test — runs an OssieEngine over an in-process H2 warehouse seeded with
 * the orders fixture. Proves the whole stack (YAML → Calcite adapter → auto-join rule → JDBC
 * result) is wired correctly against a real database with real data.
 */
class OssieEngineTest {

    private static Path warehouseDir;
    private static String jdbcUrl;

    private static final String ORDERS_YAML =
            """
            version: 0.2.0.dev0
            semantic_model:
            - name: Orders
              description: "Orders demo — three datasets joined by customer_id."
              datasets:
              - name: orders
                source: FCT_ORDERS
                primary_key: [ID]
                fields:
                - name: id
                  expression:
                    dialects:
                    - dialect: ANSI_SQL
                      expression: ID
                - name: customer_id
                  expression:
                    dialects:
                    - dialect: ANSI_SQL
                      expression: CUSTOMER_ID
                - name: ordered_at
                  expression:
                    dialects:
                    - dialect: ANSI_SQL
                      expression: ORDERED_AT
              - name: customers
                source: DIM_CUSTOMERS
                primary_key: [ID]
                fields:
                - name: id
                  expression:
                    dialects:
                    - dialect: ANSI_SQL
                      expression: ID
                - name: customer_country
                  label: Country
                  expression:
                    dialects:
                    - dialect: ANSI_SQL
                      expression: COUNTRY
              metrics:
              - name: total_revenue
                aggregation_kind: sum
                expression:
                  dialects:
                  - dialect: ANSI_SQL
                    expression: SUM("orders"."ORDER_TOTAL")
              - name: order_count
                aggregation_kind: count
                expression:
                  dialects:
                  - dialect: ANSI_SQL
                    expression: COUNT(*)
              - name: avg_order_value
                aggregation_kind: ratio
                expression:
                  dialects:
                  - dialect: ANSI_SQL
                    expression: (SUM("orders"."ORDER_TOTAL")) / NULLIF(COUNT(*), 0)
              relationships:
              - name: orders_to_customers
                from: orders
                to: customers
                from_columns: [CUSTOMER_ID]
                to_columns: [ID]
            """;

    @BeforeAll
    static void seedH2() throws Exception {
        warehouseDir = Files.createTempDirectory("ossie-engine-it-");
        jdbcUrl = "jdbc:h2:" + warehouseDir.resolve("orders").toAbsolutePath() + ";MODE=PostgreSQL;AUTO_SERVER=TRUE";
        try (Connection conn = java.sql.DriverManager.getConnection(jdbcUrl, "sa", "");
                Statement st = conn.createStatement()) {
            st.execute(
                    "CREATE TABLE DIM_CUSTOMERS (ID INT PRIMARY KEY, COUNTRY VARCHAR(2), CUSTOMER_TYPE VARCHAR(16))");
            st.execute(
                    "CREATE TABLE FCT_ORDERS (ID INT PRIMARY KEY, CUSTOMER_ID INT, ORDERED_AT VARCHAR(10), ORDER_TOTAL DECIMAL(10,2))");
            st.execute("CREATE TABLE DIM_COUNTRIES (CODE VARCHAR(2) PRIMARY KEY, NAME VARCHAR(32))");
            st.execute(
                    "INSERT INTO DIM_COUNTRIES VALUES ('US','United States'),('GB','United Kingdom'),('DE','Germany')");
            st.execute(
                    "INSERT INTO DIM_CUSTOMERS VALUES (1,'US','individual'),(2,'US','business'),(3,'GB','individual'),(4,'DE','business')");
            st.execute(
                    "INSERT INTO FCT_ORDERS VALUES (1,1,'2024-07-05',42.50),(2,2,'2024-07-12',155.00),(3,3,'2024-07-19',18.75),(4,4,'2024-07-26',220.00),(5,1,'2024-08-02',36.00),(6,2,'2024-08-16',175.75),(7,3,'2024-09-01',51.00),(8,4,'2024-09-08',95.00)");
        }
    }

    @AfterAll
    static void teardown() throws IOException {
        try (var walk = Files.walk(warehouseDir)) {
            walk.sorted(java.util.Comparator.reverseOrder()).map(Path::toFile).forEach(java.io.File::delete);
        }
    }

    private OssieEngine openEngine() throws IOException {
        return OssieEngine.builder()
                .semanticModelYaml(ORDERS_YAML)
                .model("Orders")
                .jdbcUrl(jdbcUrl)
                .credentials("sa", "")
                .build();
    }

    @Test
    void simpleAggregationExecutes() throws Exception {
        try (var engine = openEngine()) {
            var q = OssieQuery.builder()
                    .model("Orders")
                    .factDataset("orders")
                    .values("total_revenue")
                    .values("order_count")
                    .build();
            OssieResult r = engine.execute(q);
            assertEquals(1, r.getRowCount(), "one aggregate row");
            var row = r.getRecords().get(0);
            assertNotNull(row.get("total_revenue"));
            assertNotNull(row.get("order_count"));
            // 42.50 + 155.00 + 18.75 + 220.00 + 36.00 + 175.75 + 51.00 + 95.00 = 794.00
            assertEquals(
                    0,
                    java.math.BigDecimal.valueOf(794.00)
                            .compareTo(new java.math.BigDecimal(
                                    row.get("total_revenue").toString())));
            assertEquals(8L, ((Number) row.get("order_count")).longValue());
        }
    }

    @Test
    void crossDatasetJoinAutoResolves() throws Exception {
        try (var engine = openEngine()) {
            var q = OssieQuery.builder()
                    .model("Orders")
                    .factDataset("orders")
                    .rows("customers", "customer_country")
                    .values("total_revenue")
                    .sortByMetric("total_revenue", "DESC")
                    .build();
            OssieResult r = engine.execute(q);
            assertEquals(3, r.getRowCount(), "3 distinct countries in the fixture");
            // First row is highest-revenue country. From the seed: DE=$315, US=$409.25, GB=$69.75.
            // US has the largest total revenue.
            var top = r.getRecords().get(0);
            assertEquals("US", top.get("customers.customer_country"));
        }
    }

    @Test
    void ratioMetricComposesInline() throws Exception {
        try (var engine = openEngine()) {
            var q = OssieQuery.builder()
                    .model("Orders")
                    .factDataset("orders")
                    .rows("customers", "customer_country")
                    .values("avg_order_value")
                    .build();
            OssieResult r = engine.execute(q);
            assertEquals(3, r.getRowCount());
            // avg_order_value expression is (SUM/NULLIF(COUNT,0)), non-null for every country.
            for (var row : r.getRecords()) assertNotNull(row.get("avg_order_value"));
        }
    }

    @Test
    void filterFieldRewriteHandlesLabelledColumn() throws Exception {
        try (var engine = openEngine()) {
            var q = OssieQuery.builder()
                    .model("Orders")
                    .factDataset("orders")
                    .rows("customers", "customer_country")
                    .values("total_revenue")
                    .filter("customers", "customer_country", "IN", java.util.List.of("US", "GB"))
                    .build();
            OssieResult r = engine.execute(q);
            assertEquals(2, r.getRowCount());
            // DE excluded by IN filter — sanity check.
            for (var row : r.getRecords()) {
                String country = (String) row.get("customers.customer_country");
                assertTrue(country.equals("US") || country.equals("GB"), "IN filter should have excluded " + country);
            }
        }
    }

    @Test
    void compilePreviewsSqlWithoutHittingWarehouse() throws Exception {
        try (var engine = openEngine()) {
            String sql = engine.compile(OssieQuery.builder()
                    .model("Orders")
                    .factDataset("orders")
                    .rows("customers", "customer_country")
                    .values("total_revenue")
                    .build());
            assertTrue(sql.contains("SELECT"));
            assertTrue(sql.contains("\"customers\".\"COUNTRY\""));
            assertTrue(sql.contains("SUM"));
        }
    }

    @Test
    void rawSqlPassthroughWorks() throws Exception {
        // The engine's connection speaks Calcite JDBC — any SQL that references the Ossie
        // datasets works. This is the "any BI tool" surface.
        try (var engine = openEngine()) {
            OssieResult r = engine.executeSql("SELECT \"customers\".\"COUNTRY\", COUNT(*) AS n "
                    + "FROM \"customers\", \"orders\" GROUP BY \"customers\".\"COUNTRY\" ORDER BY n DESC");
            assertEquals(3, r.getRowCount());
        }
    }

    @Test
    void openConnectionYieldsUsableJdbcHandle() throws Exception {
        try (var engine = openEngine();
                Connection conn = engine.openConnection();
                Statement stmt = conn.createStatement();
                var rs = stmt.executeQuery("SELECT COUNT(*) FROM \"orders\"")) {
            assertTrue(rs.next());
            assertEquals(8, rs.getInt(1));
        }
    }

    @Test
    void unknownMetricNamesThrowClearly() throws Exception {
        try (var engine = openEngine()) {
            var q = OssieQuery.builder()
                    .model("Orders")
                    .factDataset("orders")
                    .values("nonexistent_metric")
                    .build();
            IllegalArgumentException ex = org.junit.jupiter.api.Assertions.assertThrows(
                    IllegalArgumentException.class, () -> engine.compile(q));
            assertTrue(ex.getMessage().contains("nonexistent_metric"), "message should name the offending metric");
            assertTrue(ex.getMessage().contains("Orders"), "message should name the semantic model");
        }
    }

    @Test
    void queryResultCarriesGeneratedSql() throws Exception {
        try (var engine = openEngine()) {
            OssieResult r = engine.execute(OssieQuery.builder()
                    .model("Orders")
                    .factDataset("orders")
                    .values("order_count")
                    .build());
            assertNotNull(r.getGeneratedSql());
            assertTrue(r.getGeneratedSql().contains("COUNT(*)"));
        }
    }

    @Test
    void wellFormedColumnDescriptors() throws Exception {
        try (var engine = openEngine()) {
            OssieResult r = engine.execute(OssieQuery.builder()
                    .model("Orders")
                    .factDataset("orders")
                    .rows("customers", "customer_country")
                    .values("total_revenue")
                    .build());
            assertEquals(2, r.getColumns().size());
            assertEquals("customers.customer_country", r.getColumns().get(0).getKey());
            assertEquals("dimension", r.getColumns().get(0).getType());
            assertEquals("total_revenue", r.getColumns().get(1).getKey());
            assertEquals("metric", r.getColumns().get(1).getType());
        }
    }

    @Test
    void autoJoinKeepsSameNamedColumnsOnTheirOwnSide() throws Exception {
        // Both tables have an ID column; the rewritten join must read customers.ID, not orders.ID.
        try (var engine = openEngine()) {
            OssieResult r = engine.executeSql("SELECT c.\"ID\" AS cid, COUNT(*) AS n FROM \"orders\" o, \"customers\" c"
                    + " WHERE c.\"COUNTRY\" = 'US' GROUP BY c.\"ID\" ORDER BY c.\"ID\"");
            assertEquals(2, r.getRowCount(), r.getRecords().toString());
            assertEquals(1, ((Number) r.getRecords().get(0).get("CID")).intValue());
            assertEquals(2, ((Number) r.getRecords().get(0).get("N")).intValue());
            assertEquals(2, ((Number) r.getRecords().get(1).get("CID")).intValue());
            assertEquals(2, ((Number) r.getRecords().get(1).get("N")).intValue());
        }
    }

    @Test
    void legacyDocumentsWithoutAJoinPathAreRejectedOnTheShelf() throws Exception {
        String yaml = ORDERS_YAML.substring(0, ORDERS_YAML.indexOf("  relationships:"));
        try (var engine = OssieEngine.builder()
                .semanticModelYaml(yaml)
                .model("Orders")
                .jdbcUrl(jdbcUrl)
                .credentials("sa", "")
                .build()) {
            OssieQuery query = OssieQuery.builder()
                    .model("Orders")
                    .factDataset("orders")
                    .rows("customers", "customer_country")
                    .values("total_revenue")
                    .build();
            // Running it would cross join orders and customers and repeat every row.
            OssieJoinPathException e = assertThrows(OssieJoinPathException.class, () -> engine.compile(query));
            assertTrue(e.getMessage().contains("customers"), e.getMessage());
        }
    }

    @Test
    void legacyDocumentsWithACycleOfRelationshipsAreRejected() throws Exception {
        String yaml = ORDERS_YAML
                .replace(
                        "  metrics:\n  - name: total_revenue",
                        """
                          - name: countries
                            source: DIM_COUNTRIES
                            fields:
                            - name: code
                              expression:
                                dialects: [{dialect: ANSI_SQL, expression: CODE}]
                            - name: country_name
                              expression:
                                dialects: [{dialect: ANSI_SQL, expression: NAME}]
                          metrics:
                        """
                                + "  - name: total_revenue")
                .replace(
                        "  relationships:\n",
                        """
                          relationships:
                          - {name: customers_to_countries, from: customers, to: countries,
                             from_columns: [COUNTRY], to_columns: [CODE]}
                          - {name: orders_to_countries, from: orders, to: countries,
                             from_columns: [ORDERED_AT], to_columns: [CODE]}
                        """);
        try (var engine = OssieEngine.builder()
                .semanticModelYaml(yaml)
                .model("Orders")
                .jdbcUrl(jdbcUrl)
                .credentials("sa", "")
                .build()) {
            OssieQuery query = OssieQuery.builder()
                    .model("Orders")
                    .factDataset("orders")
                    .rows("customers", "customer_country")
                    .rows("countries", "country_name")
                    .values("total_revenue")
                    .build();
            // A triangle of relationships: no single join path, so the query is rejected rather
            // than run with a cross join.
            OssieJoinPathException e = assertThrows(OssieJoinPathException.class, () -> engine.execute(query));
            assertTrue(
                    e.getMessage().contains("E_AMBIGUOUS_PATH")
                            && e.getMessage().contains("countries"),
                    e.getMessage());
        }
    }
}
