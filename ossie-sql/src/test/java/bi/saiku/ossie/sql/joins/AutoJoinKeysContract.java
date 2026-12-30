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
import java.util.function.Consumer;
import org.apache.calcite.runtime.Hook;
import org.apache.calcite.tools.Program;
import org.apache.calcite.tools.Programs;
import org.apache.calcite.util.Holder;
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
              - name: zones
                source: aj_zone
                fields:
                - {name: label, expression: {dialects: [{dialect: ANSI_SQL, expression: label}]}}
              relationships:
              - {name: o_c, from: orders, to: customers, from_columns: [%s], to_columns: [id]}
              - {name: c_r, from: customers, to: regions, from_columns: [region], to_columns: [code]}
              - {name: r_z, from: regions, to: zones, from_columns: [zone], to_columns: [code]}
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
              - {name: id, expression: {sql: id}}
              - {name: oid, expression: {sql: id}}
              - {name: cust, expression: {sql: %s}}
              - {name: cust_id, expression: {sql: cust_id}}
              - {name: k2, expression: {sql: k2}}
              metrics:
              - {name: revenue, expression: {sql: SUM(amount)}}
            - name: customers
              source: aj_cus
              fields:
              - {name: id, expression: {sql: id}}
              - {name: k2, expression: {sql: k2}}
              - {name: region, expression: {sql: region}}
            - name: regions
              source: aj_reg
              fields:
              - {name: code, expression: {sql: code}}
              - {name: label, expression: {sql: label}}
              - {name: zone, expression: {sql: zone}}
            - name: zones
              source: aj_zone
              fields:
              - {name: code, expression: {sql: code}}
              - {name: label, expression: {sql: label}}
            relationships:
            - {name: o_c, from: orders, to: customers, from_columns: [cust], to_columns: [id]}
            - {name: c_r, from: customers, to: regions, from_columns: [region], to_columns: [code]}
            - {name: r_z, from: regions, to: zones, from_columns: [zone], to_columns: [code]}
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
            for (String t : List.of("aj_ord", "aj_cus", "aj_reg", "aj_zone")) st.execute("DROP TABLE IF EXISTS " + t);
            // k2 is 1 everywhere: a user join on it matches every order with every customer.
            st.execute("CREATE TABLE aj_ord (id INT, cust_id INT, k2 INT, amount INT)");
            st.execute("CREATE TABLE aj_cus (id INT, k2 INT, region VARCHAR(8))");
            st.execute("CREATE TABLE aj_reg (code VARCHAR(8), label VARCHAR(16), zone VARCHAR(8))");
            st.execute("CREATE TABLE aj_zone (code VARCHAR(8), label VARCHAR(16))");
            st.execute("INSERT INTO aj_ord VALUES (1, 1, 1, 10), (2, 2, 1, 20)");
            st.execute("INSERT INTO aj_cus VALUES (1, 1, 'E'), (2, 1, 'W')");
            // Region X has no customers: a cross join would give it every order's amount.
            st.execute("INSERT INTO aj_reg VALUES ('E', 'East', 'N'), ('W', 'West', 'S'), ('X', 'Empty', 'N')");
            st.execute("INSERT INTO aj_zone VALUES ('N', 'North'), ('S', 'South')");
        }
    }

    private static String doc(String version, String orderKey) {
        if (version.equals("0.3.0.dev0")) return CURRENT.formatted(orderKey);
        return LEGACY.formatted(orderKey).replace("version: 0.2.0.dev0", "version: " + version);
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
     * A comma join whose datasets a relationship links only through a join the user wrote: an inner
     * join is joined through, and a predicate the query writes between the datasets is enough for an
     * outer one. A dataset that no relationship links to the query's other datasets stays cross
     * joined, as written.
     */
    @ParameterizedTest
    @ValueSource(strings = {"0.3.0.dev0", "0.2.0.dev0"})
    void aCommaJoinNextToAJoinTheUserWroteJoinsThroughIt(String version) throws Exception {
        String doc = doc(version, "cust_id");
        String regions = "\"regions\" \"r\"";
        String byRegion = " WHERE \"c\".\"region\" = \"r\".\"code\"";
        for (Connection c : connections(doc, version)) {
            try (c) {
                assertEquals(List.of("East|10", "West|20"), rows(c, threeWay(regions + ", " + USER_KEY, "")));
                assertEquals(List.of("East|10", "West|20"), rows(c, threeWay(regions + ", " + USER_KEY, byRegion)));
                assertEquals(
                        List.of("East|10", "West|20"),
                        rows(
                                c,
                                threeWay(
                                        "\"customers\" \"c\", " + regions
                                                + " JOIN \"orders\" \"o\" ON \"o\".\"cust_id\" = \"c\".\"id\"",
                                        "")));
                String userLeft = USER_KEY.replace(" JOIN ", " LEFT JOIN ");
                assertEquals(List.of("East|10", "West|20"), rows(c, threeWay(regions + ", " + userLeft, byRegion)));
                Throwable e = assertThrows(Exception.class, () -> rows(c, threeWay(regions + ", " + userLeft, "")));
                String text = messages(e);
                assertTrue(text.contains("'c_r'") && text.contains("every join"), text);
                // zones relates only to regions, which the query does not read: a cross join.
                for (String user : List.of(USER_KEY, userLeft)) {
                    assertEquals(
                            List.of("North|30", "South|30"),
                            rows(
                                    c,
                                    "SELECT \"z\".\"label\", SUM(\"o\".\"amount\") FROM \"zones\" \"z\", " + user
                                            + " GROUP BY \"z\".\"label\" ORDER BY 1"),
                            user);
                }
            }
        }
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

    /**
     * A shelf query that reads datasets two and three relationships away from the fact joins
     * through the datasets in between, for rows and for filters alone, instead of cross joining.
     */
    @ParameterizedTest
    @ValueSource(strings = {"0.3.0.dev0", "0.2.0.dev0", "0.1.0"})
    void aShelfQueryJoinsThroughIntermediateDatasets(String version) throws Exception {
        String doc = doc(version, "cust_id");
        assertEquals(List.of("East|10", "West|20"), shelf(doc, version, "regions", null, null));
        assertEquals(List.of("North|10", "South|20"), shelf(doc, version, "zones", null, null));
        assertEquals(List.of("10"), shelf(doc, version, null, "regions", "East"));
        assertEquals(List.of("null"), shelf(doc, version, null, "regions", "Empty"), "no customer in Empty");
        assertEquals(List.of("10"), shelf(doc, version, null, "zones", "North"));
        assertEquals(List.of("South|20"), shelf(doc, version, "zones", "regions", "West"));
    }

    /** Control: four datasets in FROM join on their three relationships whatever their order. */
    @ParameterizedTest
    @ValueSource(strings = {"0.3.0.dev0", "0.2.0.dev0"})
    void everyOrderOfAFourWayJoinJoinsOnTheRelationships(String version) throws Exception {
        String doc = doc(version, "cust_id");
        for (Connection c : connections(doc, version)) {
            try (c) {
                for (String from : List.of(
                        "\"orders\" \"o\", \"customers\" \"c\", \"regions\" \"r\", \"zones\" \"z\"",
                        "\"zones\" \"z\", \"orders\" \"o\", \"regions\" \"r\", \"customers\" \"c\"",
                        "\"orders\" \"o\", \"zones\" \"z\", \"customers\" \"c\", \"regions\" \"r\"")) {
                    assertEquals(
                            List.of("North|10", "South|20"),
                            rows(
                                    c,
                                    "SELECT \"z\".\"label\", SUM(\"o\".\"amount\") FROM " + from
                                            + " GROUP BY \"z\".\"label\" ORDER BY 1"),
                            from);
                }
            }
        }
    }

    /** Queries with a join the user wrote (with its condition) next to a comma join. */
    private static final String USER_K2 = "\"orders\" \"o\" JOIN \"customers\" \"c\" ON \"o\".\"k2\" = \"c\".\"k2\"";

    private static final String USER_LEFT_K2 =
            "\"orders\" \"o\" LEFT JOIN \"customers\" \"c\" ON \"o\".\"k2\" = \"c\".\"k2\"";
    private static final String USER_KEY =
            "\"orders\" \"o\" JOIN \"customers\" \"c\" ON \"o\".\"cust_id\" = \"c\".\"id\"";

    /**
     * A join the user wrote keeps its own condition, inner or outer; only the comma join next to it
     * is joined on a relationship. Joining every order with every customer on k2 puts both orders in
     * both regions. A comma join that no relationship can join is an error when a relationship
     * links it to the user's join.
     */
    @ParameterizedTest
    @ValueSource(strings = {"0.3.0.dev0", "0.2.0.dev0"})
    void aJoinTheUserWroteKeepsItsCondition(String version) throws Exception {
        String doc = doc(version, "cust_id");
        String regions = "\"regions\" \"r\"";
        for (Connection c : connections(doc, version)) {
            try (c) {
                // Calcite reads "regions, orders JOIN customers ON k2" as (regions, orders) JOIN customers
                // ON k2. An inner join is joined through: regions joins customers on c_r.
                assertEquals(List.of("East|30", "West|30"), rows(c, threeWay(regions + ", " + USER_K2, "")));
                // An outer join is not: no relationship links regions to orders, and no predicate links
                // regions to customers, so the cross join would repeat every row.
                Throwable e = assertThrows(Exception.class, () -> rows(c, threeWay(regions + ", " + USER_LEFT_K2, "")));
                String text = messages(e);
                assertTrue(text.contains("'c_r'") && text.contains("every join"), text);
                for (String user : List.of(USER_K2, USER_LEFT_K2)) {
                    assertEquals(List.of("East|30", "West|30"), rows(c, threeWay(user + ", " + regions, "")), user);
                    assertEquals(
                            List.of("East|30"),
                            rows(c, threeWay(user + ", " + regions, " WHERE \"r\".\"label\" = 'East'")),
                            user);
                }
                assertEquals(List.of("East|10", "West|20"), rows(c, threeWay(USER_KEY + ", " + regions, "")));
                assertEquals(
                        List.of("East|30", "West|30"),
                        rows(c, threeWay(USER_K2 + " JOIN " + regions + " ON \"c\".\"region\" = \"r\".\"code\"", "")));
            }
        }
    }

    /**
     * Two relationships between orders and customers: a join the user wrote between them is not
     * ambiguous, so the comma join to regions next to it runs; a comma join between them is still an
     * error, whose message asks for every join to be written out.
     */
    @ParameterizedTest
    @ValueSource(strings = {"0.3.0.dev0", "0.2.0.dev0"})
    void aJoinTheUserWroteBetweenAnAmbiguousPairIsKept(String version) throws Exception {
        String doc = ambiguous(version);
        String regions = "\"regions\" \"r\"";
        for (Connection c : connections(doc, version)) {
            try (c) {
                assertEquals(List.of("East|10", "West|20"), rows(c, threeWay(USER_KEY + ", " + regions, "")));
                assertEquals(List.of("East|30", "West|30"), rows(c, threeWay(USER_K2 + ", " + regions, "")));
                Throwable e = assertThrows(
                        Exception.class,
                        () -> rows(
                                c,
                                threeWay(
                                        "\"regions\" \"r\" JOIN \"customers\" \"c\" ON \"c\".\"region\" = \"r\".\"code\", \"orders\" \"o\"",
                                        "")));
                String text = messages(e);
                assertTrue(text.contains("o_c") && text.contains("o_c2") && text.contains("every join"), text);
                assertTrue(!text.contains("Add an explicit ON clause"), text);
            }
        }
    }

    /**
     * Next to an outer join, only a positive equality in the same query block, in a WHERE or an
     * inner join's ON, relates a comma dataset to the dataset behind the outer join. A predicate
     * that reads both but does not equate them, one in another block (a UNION branch, a subquery),
     * one in the outer join's own ON, or one on another read of the dataset does not: the query is
     * an error instead of a cross join.
     */
    @ParameterizedTest
    @ValueSource(strings = {"0.3.0.dev0", "0.2.0.dev0"})
    void onlyAnEqualityInTheSameBlockRelatesACommaJoinToAnOuterJoin(String version) throws Exception {
        String doc = doc(version, "cust_id");
        String left =
                "\"regions\" \"r\", \"orders\" \"o\" LEFT JOIN \"customers\" \"c\" ON \"o\".\"cust_id\" = \"c\".\"id\"";
        String byRegion = "\"c\".\"region\" = \"r\".\"code\"";
        List<String> notRelating = List.of(
                threeWay(left, " WHERE " + byRegion + " OR \"r\".\"code\" <> 'Q'"),
                threeWay(left, " WHERE NOT (" + byRegion + ")"),
                threeWay(left, " WHERE \"c\".\"region\" <> \"r\".\"code\""),
                "SELECT \"r\".\"label\", SUM(\"o\".\"amount\") FROM " + left + " GROUP BY \"r\".\"label\""
                        + " UNION ALL SELECT \"r2\".\"label\", 0 FROM \"customers\" \"c2\" JOIN \"regions\" \"r2\""
                        + " ON \"c2\".\"region\" = \"r2\".\"code\"",
                threeWay(
                        left,
                        " WHERE EXISTS (SELECT 1 FROM \"customers\" \"c2\", \"regions\" \"r2\""
                                + " WHERE \"c2\".\"region\" = \"r2\".\"code\")"),
                threeWay(left + " AND " + byRegion, ""),
                threeWay(
                        left,
                        " WHERE EXISTS (SELECT 1 FROM \"customers\" \"c2\" WHERE \"c2\".\"region\" = \"r\".\"code\")"),
                threeWay(left + " JOIN \"customers\" \"c2\" ON \"c2\".\"region\" = \"r\".\"code\"", ""));
        List<String> relating = List.of(
                threeWay(left, " WHERE " + byRegion),
                threeWay(left, " WHERE CAST(\"c\".\"region\" AS VARCHAR(8)) = \"r\".\"code\""),
                threeWay(left, " WHERE \"c\".\"region\" IS NOT DISTINCT FROM \"r\".\"code\""),
                threeWay(left + " JOIN \"zones\" \"z\" ON " + byRegion + " AND \"z\".\"code\" = \"r\".\"zone\"", ""));
        for (Connection c : connections(doc, version)) {
            try (c) {
                for (String sql : notRelating) {
                    Throwable e = assertThrows(Exception.class, () -> rows(c, sql), sql);
                    String text = messages(e);
                    assertTrue(text.contains("'c_r'") && text.contains("every join"), text);
                }
                for (String sql : relating) assertEquals(List.of("East|10", "West|20"), rows(c, sql), sql);
            }
        }
    }

    /**
     * A comma join next to a dataset read twice: a relationship to that dataset cannot tell which
     * read to join, so it is an error rather than a cross join. Reads of one dataset that no
     * relationship joins stay as written.
     */
    @ParameterizedTest
    @ValueSource(strings = {"0.3.0.dev0", "0.2.0.dev0"})
    void aRelationshipToADatasetReadTwiceIsAnError(String version) throws Exception {
        String doc = doc(version, "cust_id");
        String byCustomer =
                "SELECT \"c\".\"region\", SUM(\"o1\".\"amount\") FROM %s GROUP BY \"c\".\"region\" ORDER BY 1";
        for (Connection c : connections(doc, version)) {
            try (c) {
                for (String from : List.of(
                        "\"orders\" \"o1\" JOIN \"orders\" \"o2\" ON \"o1\".\"id\" = \"o2\".\"id\", \"customers\" \"c\"",
                        "\"orders\" \"o1\", \"orders\" \"o2\", \"customers\" \"c\"")) {
                    Throwable e = assertThrows(Exception.class, () -> rows(c, byCustomer.formatted(from)), from);
                    String text = messages(e);
                    assertTrue(text.contains("'orders'") && text.contains("more than once"), text);
                }
                assertEquals(
                        List.of("E|10", "W|20"),
                        rows(
                                c,
                                byCustomer.formatted(
                                        "\"orders\" \"o1\" JOIN \"orders\" \"o2\" ON \"o1\".\"id\" ="
                                                + " \"o2\".\"id\" JOIN \"customers\" \"c\" ON \"c\".\"id\" = \"o1\".\"cust_id\"")));
                assertEquals(List.of("x|4"), rows(c, "SELECT 'x', COUNT(*) FROM \"orders\" \"o1\", \"orders\" \"o2\""));
            }
        }
    }

    /**
     * A program set after Ossie's, replacing it instead of wrapping it, would skip the auto-join:
     * a comma join then fails instead of staying a cross join. Explicit joins still run.
     */
    @org.junit.jupiter.api.Test
    void aProgramThatSkipsTheAutoJoinIsAnError() throws Exception {
        String doc = doc("0.3.0.dev0", "cust_id");
        for (Connection c : connections(doc, "0.3.0.dev0")) {
            try (c;
                    Hook.Closeable replaced =
                            Hook.PROGRAM.addThread((Consumer<Holder<Program>>) h -> h.set(Programs.standard()))) {
                Throwable e = assertThrows(Exception.class, () -> rows(c, threeWay(THREE_WAY_ORDERS.get(0), "")));
                String text = messages(e);
                assertTrue(text.contains("auto-join did not run") && text.contains("Hook.PROGRAM"), text);
                assertEquals(
                        List.of("East|10", "West|20"),
                        rows(
                                c,
                                threeWay(
                                        USER_KEY + " JOIN \"regions\" \"r\" ON \"c\".\"region\" = \"r\".\"code\"",
                                        "")));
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

    /**
     * A shelf query on orders' revenue, by {@code rowsDataset}'s label (none when null), filtered on
     * {@code filterDataset}'s label equal to {@code filterValue} (none when null).
     */
    private List<String> shelf(String doc, String version, String rowsDataset, String filterDataset, String filterValue)
            throws Exception {
        String metric = version.equals("0.3.0.dev0") ? "orders.revenue" : "revenue";
        OssieQuery.Builder query = OssieQuery.builder().factDataset("orders").values(metric);
        if (rowsDataset != null) query.rows(rowsDataset, "label").sortByField(rowsDataset, "label", "ASC");
        if (filterDataset != null) query.filter(filterDataset, "label", "EQ", filterValue);
        try (OssieEngine engine = engine(doc)) {
            List<String> rows = new ArrayList<>();
            for (Map<String, Object> r : engine.execute(query.build()).getRecords()) {
                Number total = (Number) r.get(metric);
                String value = total == null ? "null" : String.valueOf(total.intValue());
                rows.add(rowsDataset == null ? value : r.get(rowsDataset + ".label") + "|" + value);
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
