/*
 *   Copyright 2026 Spicule Ltd
 *   Apache License, Version 2.0.
 */
package bi.saiku.ossie.sql;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import bi.saiku.ossie.sql.internal.OssieSchemaFactory;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import org.apache.calcite.jdbc.CalciteSchema;
import org.apache.calcite.schema.SchemaPlus;
import org.apache.calcite.schema.lookup.LikePattern;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * What an engine holds on the warehouse: one connection pool, catalog metadata read once and
 * reused across its connections, both released by {@link OssieEngine#close()}; and through its
 * hidden warehouse sub-schema only the source tables its model's datasets read.
 */
class EngineLifecycleTest {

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
              fields:
              - {name: id, expression: {sql: "ID"}}
              - {name: customer_id, expression: {sql: "CUSTOMER_ID"}}
              - {name: amount, expression: {sql: "AMOUNT"}}
            - name: customers
              source: CUSTOMERS
              fields:
              - {name: id, expression: {sql: "ID"}}
              - {name: region, expression: {sql: "REGION"}}
            relationships:
            - {name: o_c, from: orders, to: customers, from_columns: [customer_id], to_columns: [id]}
            metrics:
            - {name: revenue, expression: {sql: SUM(orders.amount)}}
            """;

    private static final OssieQuery REVENUE_BY_REGION = OssieQuery.builder()
            .factDataset("orders")
            .rows("customers", "region")
            .values("revenue")
            .sortByField("customers", "region", "ASC")
            .build();

    private static final String EXPECTED =
            "[{customers.region=EAST, revenue=150}, {customers.region=WEST, revenue=200}]";

    @BeforeAll
    static void seed() throws Exception {
        jdbcUrl = "jdbc:h2:" + Files.createDirectories(dir.resolve("lifecycle")).resolve("db") + ";AUTO_SERVER=TRUE";
        try (Connection c = DriverManager.getConnection(jdbcUrl, "sa", "");
                Statement st = c.createStatement()) {
            st.execute("CREATE TABLE CUSTOMERS (ID INT PRIMARY KEY, REGION VARCHAR(8))");
            st.execute("CREATE TABLE ORDERS (ID INT PRIMARY KEY, CUSTOMER_ID INT, AMOUNT INT)");
            st.execute("CREATE TABLE UNMODELLED (ID INT PRIMARY KEY)");
            st.execute("INSERT INTO CUSTOMERS VALUES (1, 'EAST'), (2, 'WEST')");
            st.execute("INSERT INTO ORDERS VALUES (1, 1, 100), (2, 1, 50), (3, 2, 200)");
            st.execute("INSERT INTO UNMODELLED VALUES (1)");
        }
    }

    @BeforeEach
    void resetCounters() {
        CatalogCallCounter.reset();
    }

    private static OssieEngine engine(String url) throws Exception {
        return OssieEngine.builder()
                .semanticModelYaml(MODEL)
                .jdbcUrl(url)
                .credentials("sa", "")
                .build();
    }

    @Test
    void repeatedQueriesOnOneEngineReuseTheCatalogMetadata() throws Exception {
        try (OssieEngine e = engine(CatalogCallCounter.wrap(jdbcUrl))) {
            assertEquals(EXPECTED, e.execute(REVENUE_BY_REGION).getRecords().toString());
            CatalogCallCounter.reset();
            for (int i = 0; i < 5; i++) {
                assertEquals(EXPECTED, e.execute(REVENUE_BY_REGION).getRecords().toString());
            }
            e.executeSql("SELECT COUNT(*) FROM \"orders\"");
            assertEquals(0, CatalogCallCounter.catalogCalls(), "catalog calls after the first query");
        }
    }

    @Test
    void closeReleasesEveryWarehouseConnectionTheEngineOpened() throws Exception {
        try (OssieEngine e = engine(CatalogCallCounter.wrap(jdbcUrl))) {
            e.execute(REVENUE_BY_REGION);
            try (Connection held = e.openConnection()) {
                held.createStatement()
                        .executeQuery("SELECT COUNT(*) FROM \"customers\"")
                        .close();
            }
            assertTrue(CatalogCallCounter.OPENED.get() > 0, "the engine should have reached the warehouse");
        }
        assertEquals(
                CatalogCallCounter.OPENED.get(), CatalogCallCounter.CLOSED.get(), "warehouse connections left open");
    }

    @Test
    void closedEngineRefusesNewConnections() throws Exception {
        OssieEngine e = engine(jdbcUrl);
        e.execute(REVENUE_BY_REGION);
        e.close();
        SQLException error = assertThrows(SQLException.class, e::openConnection);
        assertTrue(error.getMessage().contains("closed"), error.getMessage());
    }

    @Test
    void concurrentQueriesOnOneEngineStayCorrect() throws Exception {
        try (OssieEngine e = engine(jdbcUrl)) {
            ExecutorService pool = Executors.newFixedThreadPool(8);
            try {
                List<Future<String>> results = new ArrayList<>();
                for (int i = 0; i < 32; i++) {
                    results.add(pool.submit(
                            () -> e.execute(REVENUE_BY_REGION).getRecords().toString()));
                }
                for (Future<String> r : results) assertEquals(EXPECTED, r.get());
            } finally {
                pool.shutdown();
            }
        }
    }

    @Test
    void hiddenWarehouseSchemaListsOnlyTheModelsSourceTables() throws Exception {
        try (OssieEngine e = engine(jdbcUrl);
                Connection c = e.openConnection()) {
            assertEquals(Set.of("CUSTOMERS", "ORDERS"), tableNames(c, "__Shop_jdbc"));
            assertEquals(
                    List.of(Map.of("N", 3L)),
                    e.executeSql("SELECT COUNT(*) AS n FROM \"__Shop_jdbc\".\"ORDERS\"")
                            .getRecords());
            SQLException error = assertThrows(
                    SQLException.class, () -> e.executeSql("SELECT COUNT(*) FROM \"__Shop_jdbc\".\"UNMODELLED\""));
            assertTrue(String.valueOf(error.getMessage()).contains("UNMODELLED"), error.getMessage());
        }
    }

    @Test
    void schemaFactoryHiddenWarehouseSchemaListsOnlyTheModelsSourceTables() {
        SchemaPlus root = CalciteSchema.createRootSchema(false).plus();
        Map<String, Object> operand = Map.of(
                OssieSchemaFactory.OP_OSSIE_YAML_INLINE,
                MODEL,
                OssieSchemaFactory.OP_JDBC_URL,
                jdbcUrl,
                OssieSchemaFactory.OP_JDBC_USER,
                "sa",
                OssieSchemaFactory.OP_JDBC_PASSWORD,
                "");
        root.add("Shop", new OssieSchemaFactory().create(root, "Shop", operand));
        Set<String> names =
                new TreeSet<>(root.getSubSchema("__Shop_jdbc").tables().getNames(LikePattern.any()));
        assertEquals(Set.of("CUSTOMERS", "ORDERS"), names);
    }

    private static Set<String> tableNames(Connection c, String schema) throws SQLException {
        Set<String> names = new TreeSet<>();
        try (ResultSet rs = c.getMetaData().getTables(null, schema, "%", null)) {
            while (rs.next()) names.add(rs.getString("TABLE_NAME"));
        }
        return names;
    }
}
