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
import java.sql.SQLException;
import java.sql.Statement;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

/**
 * The raw-SQL surface over a {@code 0.3.0.dev0} document: metric views and relationship join
 * views use resolved field expressions, and a relationship keyed on a computed field fails with
 * a clear message instead of joining on a column that doesn't exist.
 */
class CurrentDocumentSqlSurfaceTest {

    private static Path warehouseDir;
    private static String jdbcUrl;

    @BeforeAll
    static void seedH2() throws Exception {
        warehouseDir = Files.createTempDirectory("ossie-current-sql-");
        jdbcUrl = "jdbc:h2:" + warehouseDir.resolve("orders").toAbsolutePath() + ";MODE=PostgreSQL;AUTO_SERVER=TRUE";
        try (Connection conn = java.sql.DriverManager.getConnection(jdbcUrl, "sa", "");
                Statement st = conn.createStatement()) {
            st.execute("CREATE TABLE DIM_CUSTOMERS (ID INT PRIMARY KEY, COUNTRY VARCHAR(2))");
            st.execute("CREATE TABLE FCT_ORDERS (ID INT PRIMARY KEY, CUSTOMER_ID INT, ORDER_TOTAL DECIMAL(10,2))");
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

    @Test
    void modelMetricViewSelectsTheResolvedExpression() throws Exception {
        try (var engine = engine(CurrentDocumentEngineTest.MODEL)) {
            OssieResult r = engine.executeSql("SELECT * FROM \"revenue_cents\"");
            assertEquals(
                    0,
                    new BigDecimal("79400")
                            .compareTo(new BigDecimal(
                                    r.getRecords().get(0).get("revenue_cents").toString())));
        }
    }

    @Test
    void relationshipJoinViewJoinsOnKeyFields() throws Exception {
        try (var engine = engine(CurrentDocumentEngineTest.MODEL)) {
            OssieResult r = engine.executeSql("SELECT COUNT(*) AS \"n\" FROM \"orders_JOIN_customers\"");
            assertEquals(8L, ((Number) r.getRecords().get(0).get("n")).longValue());
        }
    }

    @Test
    void aComputedRelationshipKeyIsReportedWhenJoining() throws Exception {
        String yaml = CurrentDocumentEngineTest.MODEL.replace(
                "{name: customer_ref, expression: {sql: CUSTOMER_ID}}",
                "{name: customer_ref, expression: {sql: CUSTOMER_ID + 0}}");
        try (var engine = engine(yaml)) {
            OssieQuery query = OssieQuery.builder()
                    .model("Orders")
                    .factDataset("orders")
                    .rows("customers", "country")
                    .values("revenue")
                    .build();
            // The shelf query's explicit join reads the key's source column when it is compiled.
            IllegalArgumentException e = assertThrows(IllegalArgumentException.class, () -> engine.compile(query));
            assertTrue(causeChain(e).contains("customer_ref"), causeChain(e));
            assertTrue(causeChain(e).contains("computed"), causeChain(e));
        }
    }

    @Test
    void anUnknownFieldInADatasetMetricIsRejected() throws Exception {
        String yaml = CurrentDocumentEngineTest.MODEL.replace("SUM(amount)", "SUM(ORDER_TOTAL)");
        try (var engine = engine(yaml)) {
            OssieQuery query = OssieQuery.builder()
                    .model("Orders")
                    .factDataset("orders")
                    .values("orders.total_amount")
                    .build();
            IllegalArgumentException e = assertThrows(IllegalArgumentException.class, () -> engine.compile(query));
            assertTrue(e.getMessage().contains("source.ORDER_TOTAL"), e.getMessage());
        }
    }

    @Test
    void anUndeclaredShelfFieldIsRejected() throws Exception {
        try (var engine = engine(CurrentDocumentEngineTest.MODEL)) {
            OssieQuery query = OssieQuery.builder()
                    .model("Orders")
                    .factDataset("orders")
                    .rows("customers", "COUNTRY_CODE")
                    .values("revenue")
                    .build();
            IllegalArgumentException e = assertThrows(IllegalArgumentException.class, () -> engine.compile(query));
            assertTrue(e.getMessage().contains("COUNTRY_CODE"), e.getMessage());
        }
    }

    @Test
    void shelfDatasetNamesAreMatchedCaseInsensitively() throws Exception {
        try (var engine = engine(CurrentDocumentEngineTest.MODEL)) {
            OssieQuery query = OssieQuery.builder()
                    .model("Orders")
                    .factDataset("Orders")
                    .rows("Customers", "country")
                    .values("revenue")
                    .build();
            OssieResult r = engine.execute(query);
            assertEquals(3, r.getRowCount(), r.getGeneratedSql());
            assertTrue(r.getGeneratedSql().contains("FROM \"orders\" LEFT JOIN \"customers\""), r.getGeneratedSql());
        }
    }

    @Test
    void aComputedRelationshipKeyHasNoJoinView() throws Exception {
        String yaml = CurrentDocumentEngineTest.MODEL.replace(
                "{name: customer_ref, expression: {sql: CUSTOMER_ID}}",
                "{name: customer_ref, expression: {sql: CUSTOMER_ID + 0}}");
        try (var engine = engine(yaml)) {
            SQLException e = assertThrows(
                    SQLException.class, () -> engine.executeSql("SELECT COUNT(*) FROM \"orders_JOIN_customers\""));
            assertTrue(causeChain(e).contains("orders_JOIN_customers"), causeChain(e));
        }
    }

    @Test
    void aMetricViewOverDatasetsWithNoJoinPathIsNotRegistered() throws Exception {
        try (var engine = engine(CurrentDocumentEngineTest.NO_RELATIONSHIPS)) {
            SQLException e =
                    assertThrows(SQLException.class, () -> engine.executeSql("SELECT * FROM \"revenue_per_customer\""));
            assertTrue(causeChain(e).contains("revenue_per_customer"), causeChain(e));
            // Single-dataset metric views are unaffected.
            assertEquals(1, engine.executeSql("SELECT * FROM \"revenue\"").getRowCount());
        }
    }

    @Test
    void aMetricViewWithOnlyNonPortableDialectsIsNotRegistered() throws Exception {
        String yaml = CurrentDocumentEngineTest.MODEL.replace(
                "- {name: revenue, expression: {sql: SUM(orders.amount)}}",
                "- name: revenue\n  expression:\n"
                        + "    nonportable_dialects: [{dialect: ANSI_SQL, expression: 'SUM(orders.amount)'}]");
        try (var engine = engine(yaml)) {
            assertThrows(SQLException.class, () -> engine.executeSql("SELECT * FROM \"revenue\""));
        }
    }

    private static String causeChain(Throwable t) {
        StringBuilder sb = new StringBuilder();
        for (Throwable c = t; c != null; c = c.getCause())
            sb.append(c.getMessage()).append(" | ");
        return sb.toString();
    }
}
