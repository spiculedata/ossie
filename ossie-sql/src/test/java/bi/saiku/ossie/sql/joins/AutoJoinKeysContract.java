/*
 *   Copyright 2026 Spicule Ltd
 *   Apache License, Version 2.0.
 */
package bi.saiku.ossie.sql.joins;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import bi.saiku.ossie.sql.OssieEngine;
import bi.saiku.ossie.sql.OssieQuery;
import bi.saiku.ossie.sql.internal.OssieSchemaFactory;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.TestInstance;
import org.junit.jupiter.api.function.Executable;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * The auto-join joins two datasets on their relationship's key columns. When a key column is not a
 * column of the dataset's source table, it must fail with an error naming the relationship and the
 * column, not leave the join as a cross join that multiplies every value. Covers the legacy shelf
 * path (whose SQL lists datasets in FROM and relies on the auto-join), raw SQL through {@link
 * OssieEngine#executeSql} and {@link OssieEngine#openConnection}, and an {@code OssieSchemaFactory}
 * connection, for two and three datasets, on every warehouse.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
public abstract class AutoJoinKeysContract {

    private static final String LEGACY =
            """
            version: 0.2.0.dev0
            semantic_model:
            - name: Aj
              datasets:
              - name: orders
                source: aj_ord
                fields:
                - {name: amount, expression: {dialects: [{dialect: ANSI_SQL, expression: amount}]}}
              - name: customers
                source: aj_cus
                fields:
                - {name: region, expression: {dialects: [{dialect: ANSI_SQL, expression: region}]}}
              - name: regions
                source: aj_reg
                fields:
                - {name: label, expression: {dialects: [{dialect: ANSI_SQL, expression: label}]}}
              relationships:
              - {name: o_c, from: orders, to: customers, from_columns: [%s], to_columns: [id]}
              - {name: c_r, from: customers, to: regions, from_columns: [region], to_columns: [code]}
              metrics:
              - name: revenue
                expression: {dialects: [{dialect: ANSI_SQL, expression: SUM(orders.amount)}]}
            """;

    private static final String CURRENT =
            """
            version: 0.3.0.dev0
            name: Aj
            datasets:
            - name: orders
              source: aj_ord
              fields:
              - {name: amount, expression: {sql: amount}}
              - {name: oid, expression: {sql: id}}
              - {name: cust, expression: {sql: %s}}
              metrics:
              - {name: revenue, expression: {sql: SUM(amount)}}
            - name: customers
              source: aj_cus
              fields:
              - {name: id, expression: {sql: id}}
              - {name: region, expression: {sql: region}}
            - name: regions
              source: aj_reg
              fields:
              - {name: code, expression: {sql: code}}
              - {name: label, expression: {sql: label}}
            relationships:
            - {name: o_c, from: orders, to: customers, from_columns: [cust], to_columns: [id]}
            - {name: c_r, from: customers, to: regions, from_columns: [region], to_columns: [code]}
            """;

    private static final String TWO_WAY = "SELECT \"c\".\"region\", SUM(\"o\".\"amount\") AS s"
            + " FROM \"orders\" \"o\", \"customers\" \"c\" GROUP BY \"c\".\"region\" ORDER BY 1";

    private static final String THREE_WAY = "SELECT \"r\".\"label\", SUM(\"o\".\"amount\") AS s"
            + " FROM \"orders\" \"o\", \"customers\" \"c\", \"regions\" \"r\" GROUP BY \"r\".\"label\" ORDER BY 1";

    /** The orders of the three datasets in FROM that the planner sees (each a different chain start). */
    private static final List<String> THREE_WAY_ORDERS = List.of(
            "\"regions\" \"r\", \"orders\" \"o\", \"customers\" \"c\"",
            "\"orders\" \"o\", \"regions\" \"r\", \"customers\" \"c\"",
            "\"regions\" \"r\", \"customers\" \"c\", \"orders\" \"o\"",
            "\"orders\" \"o\", \"customers\" \"c\", \"regions\" \"r\"");

    private static String threeWay(String from, String where) {
        return "SELECT \"r\".\"label\", SUM(\"o\".\"amount\") AS s FROM " + from + where
                + " GROUP BY \"r\".\"label\" ORDER BY 1";
    }

    protected abstract String jdbcUrl();

    protected String user() {
        return null;
    }

    protected String password() {
        return null;
    }

    @BeforeAll
    void seed() throws SQLException {
        try (Connection c = DriverManager.getConnection(jdbcUrl(), user(), password());
                Statement st = c.createStatement()) {
            for (String t : List.of("aj_ord", "aj_cus", "aj_reg")) st.execute("DROP TABLE IF EXISTS " + t);
            st.execute("CREATE TABLE aj_ord (id INT, cust_id INT, amount INT)");
            st.execute("CREATE TABLE aj_cus (id INT, region VARCHAR(8))");
            st.execute("CREATE TABLE aj_reg (code VARCHAR(8), label VARCHAR(16))");
            st.execute("INSERT INTO aj_ord VALUES (1, 1, 10), (2, 2, 20)");
            st.execute("INSERT INTO aj_cus VALUES (1, 'E'), (2, 'W')");
            st.execute("INSERT INTO aj_reg VALUES ('E', 'East'), ('W', 'West')");
        }
    }

    private static String doc(String version, String orderKey) {
        return (version.equals("0.3.0.dev0") ? CURRENT : LEGACY).formatted(orderKey);
    }

    /** Control: with the real key column every path joins on it. */
    @ParameterizedTest
    @ValueSource(strings = {"0.3.0.dev0", "0.2.0.dev0"})
    void aKeyColumnOfTheSourceTableJoins(String version) throws Exception {
        String doc = doc(version, "cust_id");
        for (Connection c : connections(doc, version)) {
            try (c) {
                assertEquals(List.of("E|10", "W|20"), rows(c, TWO_WAY));
                assertEquals(List.of("East|10", "West|20"), rows(c, THREE_WAY));
            }
        }
        if (version.equals("0.2.0.dev0")) assertEquals(List.of("E|10", "W|20"), legacyShelf(doc));
    }

    @ParameterizedTest
    @ValueSource(strings = {"0.3.0.dev0", "0.2.0.dev0"})
    void aKeyColumnMissingFromTheSourceTableIsAnError(String version) throws Exception {
        String doc = doc(version, "customer_id");
        for (Connection c : connections(doc, version)) {
            try (c) {
                assertMissingKey(() -> rows(c, TWO_WAY));
                assertMissingKey(() -> rows(c, THREE_WAY));
            }
        }
        if (version.equals("0.2.0.dev0")) assertMissingKey(() -> legacyShelf(doc));
    }

    /**
     * Two relationships between orders and customers: the auto-join cannot pick one, so a comma join
     * of three datasets fails as the two-dataset join does, whatever the order of FROM.
     */
    @ParameterizedTest
    @ValueSource(strings = {"0.3.0.dev0", "0.2.0.dev0"})
    void twoRelationshipsBetweenAPairAreAnErrorInAThreeWayJoin(String version) throws Exception {
        String doc = ambiguous(version);
        for (Connection c : connections(doc, version)) {
            try (c) {
                assertAmbiguous(() -> rows(c, TWO_WAY));
                for (String from : THREE_WAY_ORDERS) assertAmbiguous(() -> rows(c, threeWay(from, "")));
            }
        }
        if (version.equals("0.2.0.dev0")) assertAmbiguous(() -> legacyShelf(doc));
    }

    /** Control: every order of FROM joins the three datasets on their relationships, filters kept. */
    @ParameterizedTest
    @ValueSource(strings = {"0.3.0.dev0", "0.2.0.dev0"})
    void everyOrderOfAThreeWayJoinJoinsOnTheRelationships(String version) throws Exception {
        String doc = doc(version, "cust_id");
        for (Connection c : connections(doc, version)) {
            try (c) {
                for (String from : THREE_WAY_ORDERS) {
                    assertEquals(List.of("East|10", "West|20"), rows(c, threeWay(from, "")), from);
                    assertEquals(List.of("East|10"), rows(c, threeWay(from, " WHERE \"c\".\"region\" = 'E'")), from);
                }
            }
        }
    }

    /** A legacy shelf query whose datasets no relationship links fails instead of cross joining. */
    @org.junit.jupiter.api.Test
    void aLegacyShelfQueryWithoutAJoinPathIsAnError() throws Exception {
        String doc = doc("0.2.0.dev0", "cust_id").replaceAll("(?m)^  - \\{name: o_c, .*\n", "");
        Throwable e = assertThrows(Exception.class, () -> legacyShelf(doc));
        String text = messages(e);
        assertTrue(text.contains("customers") && text.contains("orders"), text);
    }

    private static String ambiguous(String version) {
        String doc = doc(version, "cust_id");
        String second = version.equals("0.3.0.dev0")
                ? "- {name: o_c2, from: orders, to: customers, from_columns: [oid], to_columns: [id]}\n"
                : "  - {name: o_c2, from: orders, to: customers, from_columns: [id], to_columns: [id]}\n";
        String marker = version.equals("0.3.0.dev0") ? "- {name: c_r," : "  - {name: c_r,";
        return doc.replace(marker, second + marker);
    }

    private static void assertAmbiguous(Executable query) {
        Throwable e = assertThrows(Exception.class, query);
        String text = messages(e);
        assertTrue(text.contains("o_c") && text.contains("o_c2"), text);
    }

    private static String messages(Throwable e) {
        StringBuilder messages = new StringBuilder();
        for (Throwable t = e; t != null; t = t.getCause())
            messages.append(t.getMessage()).append('\n');
        return messages.toString();
    }

    private static void assertMissingKey(Executable query) {
        Throwable e = assertThrows(Exception.class, query);
        StringBuilder messages = new StringBuilder();
        for (Throwable t = e; t != null; t = t.getCause())
            messages.append(t.getMessage()).append('\n');
        String text = messages.toString();
        assertTrue(text.contains("'o_c'") && text.toLowerCase().contains("customer_id"), text);
    }

    private List<String> legacyShelf(String doc) throws Exception {
        try (OssieEngine engine = engine(doc)) {
            List<String> rows = new ArrayList<>();
            for (Map<String, Object> r : engine.execute(OssieQuery.builder()
                            .factDataset("orders")
                            .rows("customers", "region")
                            .values("revenue")
                            .sortByField("customers", "region", "ASC")
                            .build())
                    .getRecords()) {
                rows.add(r.get("customers.region") + "|" + ((Number) r.get("revenue")).intValue());
            }
            return rows;
        }
    }

    /** executeSql (through a connection the engine owns), openConnection, and a factory connection. */
    private List<Connection> connections(String doc, String version) throws Exception {
        OssieEngine engine = engine(doc);
        Properties props = OssieSchemaFactory.connectionProperties(version);
        props.setProperty("caseSensitive", "false");
        props.setProperty(
                "model",
                "inline:{\"version\":\"1.0\",\"defaultSchema\":\"Aj\",\"schemas\":[{\"name\":\"Aj\",\"type\":\"custom\","
                        + "\"factory\":\"" + OssieSchemaFactory.class.getName() + "\",\"operand\":{"
                        + "\"ossieDocumentInline\":" + json(doc) + ",\"jdbcUrl\":" + json(jdbcUrl())
                        + (user() == null ? "" : ",\"jdbcUser\":" + json(user()))
                        + (password() == null ? "" : ",\"jdbcPassword\":" + json(password())) + "}}]}");
        return List.of(engine.openConnection(), DriverManager.getConnection("jdbc:calcite:", props));
    }

    private OssieEngine engine(String doc) throws Exception {
        return OssieEngine.builder()
                .semanticModelYaml(doc)
                .jdbcUrl(jdbcUrl())
                .credentials(user(), password())
                .build();
    }

    private static String json(String s) {
        return "\"" + s.replace("\\", "\\\\").replace("\"", "\\\"").replace("\n", "\\n") + "\"";
    }

    private static List<String> rows(Connection c, String sql) throws SQLException {
        try (Statement st = c.createStatement();
                ResultSet rs = st.executeQuery(sql)) {
            List<String> rows = new ArrayList<>();
            while (rs.next()) rows.add(rs.getString(1) + "|" + rs.getInt(2));
            return rows;
        }
    }
}
