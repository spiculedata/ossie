/*
 *   Copyright 2026 Spicule Ltd
 *   Apache License, Version 2.0.
 */
package bi.saiku.ossie.sql;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Two engines in one JVM whose models share a name but join on different keys must each plan
 * with their own relationships, however their connections interleave.
 */
class EngineIsolationTest {

    @TempDir
    static Path dir;

    private static String jdbcUrl;

    private static final String MODEL =
            """
            version: 0.3.0.dev0
            name: Shop
            datasets:
            - name: orders
              source: ORDERS
              primary_key: [order_id]
              fields:
              - {name: order_id, expression: {sql: "ID"}}
              - {name: customer_id, expression: {sql: "CUSTOMER_ID"}}
              - {name: qty, expression: {sql: "QTY"}}
              - {name: amount, expression: {sql: "AMOUNT"}}
            - name: customers
              source: CUSTOMERS
              primary_key: [customer_id]
              fields:
              - {name: customer_id, expression: {sql: "ID"}}
              - {name: region, expression: {sql: "REGION"}}
            relationships:
            - {name: o_c, from: orders, to: customers, from_columns: [customer_id], to_columns: [customer_id]}
            metrics:
            - {name: revenue, expression: {sql: SUM(orders.amount)}}
            """;

    /** Same model name, but orders join customers on qty instead of customer_id. */
    private static final String MODEL_JOINING_ON_QTY =
            MODEL.replace("from_columns: [customer_id], to_columns", "from_columns: [qty], to_columns");

    private static final String BY_REGION = "SELECT c.\"REGION\", SUM(o.\"AMOUNT\") FROM \"orders\" o, \"customers\" c"
            + " GROUP BY c.\"REGION\" ORDER BY c.\"REGION\"";

    @BeforeAll
    static void seed() throws Exception {
        jdbcUrl = "jdbc:h2:" + Files.createDirectories(dir.resolve("isolation")).resolve("db") + ";AUTO_SERVER=TRUE";
        try (Connection c = DriverManager.getConnection(jdbcUrl, "sa", "");
                Statement st = c.createStatement()) {
            st.execute("CREATE TABLE CUSTOMERS (ID INT PRIMARY KEY, REGION VARCHAR(8))");
            st.execute("CREATE TABLE ORDERS (ID INT PRIMARY KEY, CUSTOMER_ID INT, QTY INT, AMOUNT INT)");
            st.execute("INSERT INTO CUSTOMERS VALUES (1, 'EAST'), (2, 'WEST'), (3, 'NORTH')");
            // customer_id and qty point at different customers, so the two keys give different totals.
            st.execute("INSERT INTO ORDERS VALUES (1, 1, 3, 100), (2, 1, 2, 50), (3, 2, 3, 200)");
        }
    }

    private static OssieEngine engine(String yaml) throws Exception {
        return OssieEngine.builder()
                .semanticModelYaml(yaml)
                .jdbcUrl(jdbcUrl)
                .credentials("sa", "")
                .build();
    }

    private static List<String> rows(Connection conn, String sql) throws Exception {
        List<String> rows = new ArrayList<>();
        try (Statement st = conn.createStatement();
                ResultSet rs = st.executeQuery(sql)) {
            while (rs.next()) rows.add(rs.getString(1) + "=" + rs.getLong(2));
        }
        return rows;
    }

    @Test
    void connectionKeepsItsOwnRelationshipsAfterAnotherEngineWithTheSameModelNameConnects() throws Exception {
        try (OssieEngine a = engine(MODEL);
                OssieEngine b = engine(MODEL_JOINING_ON_QTY);
                Connection ca = a.openConnection();
                Connection cb = b.openConnection()) {
            assertEquals(List.of("EAST=150", "WEST=200"), rows(ca, BY_REGION));
            assertEquals(List.of("NORTH=300", "WEST=50"), rows(cb, BY_REGION));
        }
    }

    @Test
    void shelfQueriesOfTwoEnginesWithTheSameModelNameDoNotCrossWire() throws Exception {
        OssieQuery byRegion = OssieQuery.builder()
                .factDataset("orders")
                .rows("customers", "region")
                .values("revenue")
                .sortByField("customers", "region", "ASC")
                .build();
        try (OssieEngine a = engine(MODEL);
                OssieEngine b = engine(MODEL_JOINING_ON_QTY);
                Connection ca = a.openConnection();
                Connection cb = b.openConnection()) {
            assertEquals(List.of("EAST=150", "WEST=200"), rows(ca, a.compile(byRegion)));
            assertEquals(List.of("NORTH=300", "WEST=50"), rows(cb, b.compile(byRegion)));
        }
    }
}
