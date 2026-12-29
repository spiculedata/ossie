/*
 *   Copyright 2026 Spicule Ltd
 *   Apache License, Version 2.0.
 */
package bi.saiku.ossie.sql;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.math.BigDecimal;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.Statement;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

/**
 * A {@code 0.3.0.dev0} document's {@code expression.sql} is OSSIE_SQL_2026: after field names are
 * resolved, the expression is evaluated with Ossie semantics on the warehouse, whichever way it is
 * reached (shelf metric, computed field, metric view through raw SQL). Integer columns divided with
 * {@code /} give a true quotient, not a truncated one.
 */
class CurrentDocumentSemanticsTest {

    private static final String MODEL =
            """
            version: 0.3.0.dev0
            name: Orders
            datasets:
            - name: orders
              source: FCT_ORDERS
              primary_key: [order_id]
              fields:
              - {name: order_id, expression: {sql: ID}}
              - {name: half_id, expression: {sql: ID / 2}}
              - {name: rounded_share, expression: {sql: 'ROUND(ID / 3, 1)'}}
              - {name: status, expression: {sql: STATUS}}
              - {name: days_open, expression: {sql: "DATEDIFF(month, DATE '2026-01-31', DATE '2026-03-01')"}}
              metrics:
              - {name: id_total, expression: {sql: SUM(order_id)}}
            metrics:
            - {name: avg_order_id, expression: {sql: SUM(orders.order_id) / COUNT(orders.order_id)}}
            - {name: avg_via_agg, expression: {sql: AGG(orders.id_total) / COUNT(orders.order_id)}}
            """;

    private static Path warehouseDir;
    private static String jdbcUrl;

    @BeforeAll
    static void seedH2() throws Exception {
        warehouseDir = Files.createTempDirectory("ossie-current-semantics-");
        jdbcUrl = "jdbc:h2:" + warehouseDir.resolve("orders").toAbsolutePath() + ";MODE=PostgreSQL;AUTO_SERVER=TRUE";
        try (Connection conn = DriverManager.getConnection(jdbcUrl, "sa", "");
                Statement st = conn.createStatement()) {
            st.execute("CREATE TABLE FCT_ORDERS (ID INT PRIMARY KEY, STATUS VARCHAR(8))");
            st.execute("INSERT INTO FCT_ORDERS VALUES (1,'open'),(2,'open'),(3,'shipped'),(4,'shipped'),"
                    + "(5,'open'),(6,'open'),(7,'shipped'),(8,'open')");
        }
    }

    @AfterAll
    static void teardown() throws IOException {
        try (var walk = Files.walk(warehouseDir)) {
            walk.sorted(java.util.Comparator.reverseOrder()).map(Path::toFile).forEach(java.io.File::delete);
        }
    }

    private static OssieEngine engine() throws IOException {
        return OssieEngine.builder()
                .semanticModelYaml(MODEL)
                .jdbcUrl(jdbcUrl)
                .credentials("sa", "")
                .build();
    }

    private static BigDecimal decimal(Object v) {
        return new BigDecimal(v.toString());
    }

    @Test
    void modelMetricDividesIntegersWithTrueDivision() throws Exception {
        try (var engine = engine()) {
            OssieResult r = engine.execute(OssieQuery.builder()
                    .factDataset("orders")
                    .values("avg_order_id")
                    .values("avg_via_agg")
                    .build());
            var row = r.getRecords().get(0);
            assertEquals(0, new BigDecimal("4.5").compareTo(decimal(row.get("avg_order_id"))), r.getGeneratedSql());
            assertEquals(0, new BigDecimal("4.5").compareTo(decimal(row.get("avg_via_agg"))), r.getGeneratedSql());
        }
    }

    @Test
    void computedFieldDividesIntegersWithTrueDivision() throws Exception {
        try (var engine = engine()) {
            OssieResult r = engine.execute(OssieQuery.builder()
                    .factDataset("orders")
                    .rows("orders", "half_id")
                    .rows("orders", "rounded_share")
                    .filter("orders", "order_id", "EQ", "1")
                    .build());
            var row = r.getRecords().get(0);
            assertEquals(0, new BigDecimal("0.5").compareTo(decimal(row.get("orders.half_id"))), r.getGeneratedSql());
            assertEquals(
                    0, new BigDecimal("0.3").compareTo(decimal(row.get("orders.rounded_share"))), r.getGeneratedSql());
        }
    }

    @Test
    void metricViewReachedThroughRawSqlHasOssieSemantics() throws Exception {
        try (var engine = engine()) {
            OssieResult r = engine.executeSql("SELECT * FROM \"Orders\".\"avg_order_id\"");
            Object value = r.getRecords().get(0).values().iterator().next();
            assertEquals(0, new BigDecimal("4.5").compareTo(decimal(value)), String.valueOf(value));
        }
    }

    @Test
    void compiledSqlCarriesTheRewrite() throws Exception {
        try (var engine = engine()) {
            String sql = engine.compile(OssieQuery.builder()
                    .factDataset("orders")
                    .values("avg_order_id")
                    .build());
            assertTrue(sql.contains("* 1.0"), sql);
        }
    }

    @Test
    void datediffWithABarePartResolvesAndCountsBoundaries() throws Exception {
        try (var engine = engine()) {
            OssieResult r = engine.execute(OssieQuery.builder()
                    .factDataset("orders")
                    .rows("orders", "days_open")
                    .filter("orders", "order_id", "EQ", "3")
                    .build());
            assertTrue(!r.getGeneratedSql().contains("DATEDIFF"), r.getGeneratedSql());
            assertEquals(2L, ((Number) r.getRecords().get(0).get("orders.days_open")).longValue());
        }
    }
}
