/*
 *   Copyright 2026 Spicule Ltd
 *   Apache License, Version 2.0.
 */
package bi.saiku.ossie.sql;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Each dataset reads its warehouse source table: a source that doesn't exist is an error naming
 * the dataset and the table (never an empty stand-in table), and resolving the sources costs a
 * bounded number of catalog lookups per query rather than several per dataset per reference.
 */
class SourceTablesTest {

    @TempDir
    static Path dir;

    private static String jdbcUrl;

    /** Source names are lower case; H2 stores the tables upper case, so they resolve ignoring case. */
    private static final String CURRENT =
            """
            version: 0.3.0.dev0
            name: Shop
            datasets:
            - name: orders
              source: orders
              fields:
              - {name: id, expression: {sql: "id"}}
              - {name: customer_id, expression: {sql: "customer_id"}}
              - {name: amount, expression: {sql: "amount"}}
            - name: customers
              source: customers
              fields:
              - {name: id, expression: {sql: "id"}}
              - {name: region, expression: {sql: "region"}}
            relationships:
            - {name: o_c, from: orders, to: customers, from_columns: [customer_id], to_columns: [id]}
            metrics:
            - {name: revenue, expression: {sql: SUM(orders.amount)}}
            """;

    private static final String LEGACY =
            """
            version: 0.2.0.dev0
            semantic_model:
            - name: Shop
              datasets:
              - name: orders
                source: public.orders
                fields:
                - {name: amount, expression: {dialects: [{dialect: ANSI_SQL, expression: AMOUNT}]}}
              - name: customers
                source: customers
                fields:
                - {name: region, expression: {dialects: [{dialect: ANSI_SQL, expression: REGION}]}}
              relationships:
              - {name: o_c, from: orders, to: customers, from_columns: [CUSTOMER_ID], to_columns: [ID]}
              metrics:
              - name: revenue
                expression: {dialects: [{dialect: ANSI_SQL, expression: SUM("orders"."AMOUNT")}]}
            """;

    @BeforeAll
    static void seed() throws Exception {
        jdbcUrl = "jdbc:h2:" + Files.createDirectories(dir.resolve("sources")).resolve("db") + ";AUTO_SERVER=TRUE";
        try (Connection c = DriverManager.getConnection(jdbcUrl, "sa", "");
                Statement st = c.createStatement()) {
            st.execute("CREATE TABLE CUSTOMERS (ID INT PRIMARY KEY, REGION VARCHAR(8))");
            st.execute("CREATE TABLE ORDERS (ID INT PRIMARY KEY, CUSTOMER_ID INT, AMOUNT INT)");
            st.execute("INSERT INTO CUSTOMERS VALUES (1, 'EAST'), (2, 'WEST')");
            st.execute("INSERT INTO ORDERS VALUES (1, 1, 100), (2, 1, 50), (3, 2, 200)");
            st.execute("CREATE TABLE WIDE (ID INT PRIMARY KEY, BIG DECIMAL(30, 2))");
            st.execute("INSERT INTO WIDE VALUES (1, 1234567890123456789012345.67)");
        }
    }

    private static OssieEngine engine(String yaml, String url) throws Exception {
        return OssieEngine.builder()
                .semanticModelYaml(yaml)
                .jdbcUrl(url)
                .credentials("sa", "")
                .build();
    }

    private static final OssieQuery REVENUE =
            OssieQuery.builder().factDataset("orders").values("revenue").build();

    private static final OssieQuery REVENUE_BY_REGION = OssieQuery.builder()
            .factDataset("orders")
            .rows("customers", "region")
            .values("revenue")
            .sortByField("customers", "region", "ASC")
            .build();

    private static String causes(Throwable t) {
        StringBuilder all = new StringBuilder();
        for (Throwable x = t; x != null; x = x.getCause())
            all.append(x.getMessage()).append(" | ");
        return all.toString();
    }

    private static void assertMissingSourceReported(String yaml, String declaredSource) throws Exception {
        try (OssieEngine e = engine(yaml, jdbcUrl)) {
            SQLException error = assertThrows(SQLException.class, () -> e.execute(REVENUE));
            String message = causes(error);
            assertTrue(
                    message.contains("Ossie dataset 'orders'") && message.contains("'" + declaredSource + "'"),
                    "error should name the dataset and its source table: " + message);
        }
    }

    @Test
    void missingSourceTableIsAnErrorNamingDatasetAndTable() throws Exception {
        assertMissingSourceReported(CURRENT.replace("source: orders", "source: ordrs_typo"), "ordrs_typo");
    }

    @Test
    void missingSourceTableOfLegacyDocumentIsAnErrorNamingDatasetAndTable() throws Exception {
        assertMissingSourceReported(
                LEGACY.replace("source: public.orders", "source: public.ordrs_typo"), "public.ordrs_typo");
    }

    @Test
    void missingQualifiedSourceIsReportedAsWrittenNotingTheIgnoredQualifier() throws Exception {
        try (OssieEngine e = engine(LEGACY.replace("source: public.orders", "source: s2.ordrs_typo"), jdbcUrl)) {
            String message = causes(assertThrows(SQLException.class, () -> e.execute(REVENUE)));
            assertTrue(message.contains("'s2.ordrs_typo'"), message);
            assertTrue(message.contains("schema qualifier") && message.contains("ignored"), message);
        }
    }

    @Test
    void columnMetadataStaysAvailableWhenASourceIsMissing() throws Exception {
        try (OssieEngine e = engine(CURRENT.replace("source: orders", "source: ordrs_typo"), jdbcUrl);
                Connection c = e.openConnection()) {
            List<String> columns = new java.util.ArrayList<>();
            try (java.sql.ResultSet rs = c.getMetaData().getColumns(null, "Shop", "orders", "%")) {
                while (rs.next()) columns.add(rs.getString("COLUMN_NAME"));
            }
            assertEquals(List.of("id", "customer_id", "amount"), columns);
            String message =
                    causes(assertThrows(SQLException.class, () -> e.executeSql("SELECT COUNT(*) FROM \"orders\"")));
            assertTrue(message.contains("Ossie dataset 'orders'") && message.contains("'ordrs_typo'"), message);
        }
    }

    @Test
    void datasetsWhoseSourcesExistStayQueryableWhenAnotherSourceIsMissing() throws Exception {
        try (OssieEngine e = engine(CURRENT.replace("source: orders", "source: ordrs_typo"), jdbcUrl)) {
            OssieResult r = e.executeSql("SELECT COUNT(*) AS n FROM \"customers\"");
            assertEquals(List.of(Map.of("N", 2L)), r.getRecords());
        }
    }

    @Test
    void sourcesResolveIgnoringCase() throws Exception {
        try (OssieEngine e = engine(CURRENT, jdbcUrl)) {
            assertEquals(
                    "[{customers.region=EAST, revenue=150}, {customers.region=WEST, revenue=200}]",
                    e.execute(REVENUE_BY_REGION).getRecords().toString());
        }
        try (OssieEngine e = engine(LEGACY, jdbcUrl)) {
            assertEquals("[{revenue=350}]", e.execute(REVENUE).getRecords().toString());
        }
    }

    @Test
    void queryReadsEachSourceTablesColumnsOnceAndLooksTablesUpABoundedNumberOfTimes() throws Exception {
        try (OssieEngine e = engine(CURRENT, CatalogCallCounter.wrap(jdbcUrl))) {
            e.execute(REVENUE_BY_REGION);
            CatalogCallCounter.reset();
            e.execute(REVENUE_BY_REGION);
            // Two datasets: one column read each; per dataset at most an exact-name probe plus the
            // case-insensitive match, and one listing of the table names shared by both.
            assertTrue(
                    CatalogCallCounter.GET_COLUMNS.get() <= 2, "getColumns calls: " + CatalogCallCounter.GET_COLUMNS);
            assertTrue(CatalogCallCounter.GET_TABLES.get() <= 5, "getTables calls: " + CatalogCallCounter.GET_TABLES);
        }
    }

    /**
     * A DECIMAL column wider than Calcite's 19 digits has its declared type read from the warehouse
     * once per table, not again for every query.
     */
    @Test
    void declaredTypesOfWideDecimalColumnsAreReadOncePerTable() throws Exception {
        String yaml =
                """
                version: 0.3.0.dev0
                name: Shop
                datasets:
                - name: wide
                  source: wide
                  fields:
                  - {name: id, expression: {sql: "id"}}
                  - {name: big, expression: {sql: "big"}}
                - name: orders
                  source: orders
                  fields:
                  - {name: id, expression: {sql: "id"}}
                """;
        String sql = "SELECT SUM(\"big\") FROM \"wide\"";
        try (OssieEngine e = engine(yaml, CatalogCallCounter.wrap(jdbcUrl))) {
            e.executeSql(sql).getRecords();
            CatalogCallCounter.reset();
            e.executeSql(sql).getRecords();
            int wide = CatalogCallCounter.GET_COLUMNS.get();
            // the same query over a table without wide DECIMALs, for Calcite's own column reads
            e.executeSql("SELECT SUM(\"id\") FROM \"orders\"").getRecords();
            CatalogCallCounter.reset();
            e.executeSql("SELECT SUM(\"id\") FROM \"orders\"").getRecords();
            assertEquals(CatalogCallCounter.GET_COLUMNS.get(), wide, "getColumns calls for a wide DECIMAL column");
        }
    }
}
