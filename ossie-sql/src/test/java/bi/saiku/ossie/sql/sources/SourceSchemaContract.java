/*
 *   Copyright 2026 Spicule Ltd
 *   Apache License, Version 2.0.
 */
package bi.saiku.ossie.sql.sources;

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
import java.util.Properties;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.TestInstance;
import org.junit.jupiter.api.function.Executable;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * A dataset {@code source} of the form {@code schema.table} reads that table from that schema, not
 * a table of the same name in the connection's default schema; a schema the warehouse does not have
 * is an error. The default schema's {@code sq_src} holds 100, the other schema's holds 7. Covers the
 * shelf path, raw SQL through the engine, and an {@code OssieSchemaFactory} connection, for both
 * document versions.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
public abstract class SourceSchemaContract {

    private static final String CURRENT =
            """
            version: 0.3.0.dev0
            name: Sq
            datasets:
            - name: d
              source: %s
              fields:
              - {name: v, expression: {sql: v}}
              metrics:
              - {name: total, expression: {sql: SUM(v)}}
            """;

    private static final String LEGACY =
            """
            version: 0.2.0.dev0
            semantic_model:
            - name: Sq
              datasets:
              - name: d
                source: %s
                fields:
                - {name: v, expression: {dialects: [{dialect: ANSI_SQL, expression: v}]}}
              metrics:
              - name: total
                expression: {dialects: [{dialect: ANSI_SQL, expression: SUM(d.v)}]}
            """;

    protected abstract String jdbcUrl();

    protected String user() {
        return null;
    }

    protected String password() {
        return null;
    }

    /**
     * The schema qualifier of the other table and the total it holds: a second schema with 7, or,
     * where the test may not create one (MySQL, whose schemas are databases), the connection's own
     * database with 100.
     */
    protected abstract String otherSchema();

    protected int otherTotal() {
        return 7;
    }

    /** Creates {@link #otherSchema()} and its {@code sq_src}; nothing where it is the default one. */
    protected void createOtherSchema(Statement st) throws SQLException {
        st.execute("CREATE SCHEMA IF NOT EXISTS " + otherSchema());
        st.execute("DROP TABLE IF EXISTS " + otherSchema() + ".sq_src");
        st.execute("CREATE TABLE " + otherSchema() + ".sq_src (v INT)");
        st.execute("INSERT INTO " + otherSchema() + ".sq_src VALUES (3), (4)");
    }

    /**
     * Creates schemas {@code "sq_case"} (total 5) and {@code "SQ_CASE"} (total 9), each with an
     * {@code sq_src}, and returns true; false where schema names cannot differ only in case.
     */
    protected boolean createCaseTwinSchemas(Statement st) throws SQLException {
        for (String[] twin : new String[][] {{"sq_case", "2, 3"}, {"SQ_CASE", "4, 5"}}) {
            String schema = "\"" + twin[0] + "\"";
            st.execute("CREATE SCHEMA IF NOT EXISTS " + schema);
            st.execute("DROP TABLE IF EXISTS " + schema + ".sq_src");
            st.execute("CREATE TABLE " + schema + ".sq_src (v INT)");
            st.execute("INSERT INTO " + schema + ".sq_src VALUES (" + twin[1].replace(", ", "), (") + ")");
        }
        return true;
    }

    /**
     * Creates tables {@code "sq_tu"} (total 1) and {@code "SQ_TU"} (total 2) in the default schema,
     * and {@code "sq_tq"} (total 3) and {@code "SQ_TQ"} (total 4) in {@link #otherSchema()}, and
     * returns true; false where table names cannot differ only in case.
     */
    protected boolean createCaseTwinTables(Statement st) throws SQLException {
        String q = st.getConnection().getMetaData().getIdentifierQuoteString().trim();
        String[][] twins = {
            {"", "sq_tu", "1"},
            {"", "SQ_TU", "2"},
            {otherSchema() + ".", "sq_tq", "3"},
            {otherSchema() + ".", "SQ_TQ", "4"}
        };
        for (String[] twin : twins) {
            String table = twin[0] + q + twin[1] + q;
            st.execute("DROP TABLE IF EXISTS " + table);
            st.execute("CREATE TABLE " + table + " (v INT)");
            st.execute("INSERT INTO " + table + " VALUES (" + twin[2] + ")");
        }
        return true;
    }

    @BeforeAll
    void seed() throws SQLException {
        try (Connection c = DriverManager.getConnection(jdbcUrl(), user(), password());
                Statement st = c.createStatement()) {
            st.execute("DROP TABLE IF EXISTS sq_src");
            st.execute("CREATE TABLE sq_src (v INT)");
            st.execute("INSERT INTO sq_src VALUES (60), (40)");
            createOtherSchema(st);
        }
    }

    private static String doc(String version, String source) {
        return (version.equals("0.3.0.dev0") ? CURRENT : LEGACY).formatted(source);
    }

    @ParameterizedTest
    @ValueSource(strings = {"0.3.0.dev0", "0.2.0.dev0"})
    void anUnqualifiedSourceReadsTheDefaultSchema(String version) throws Exception {
        assertTotals(doc(version, "sq_src"), version, 100);
    }

    @ParameterizedTest
    @ValueSource(strings = {"0.3.0.dev0", "0.2.0.dev0"})
    void aQualifiedSourceReadsItsSchema(String version) throws Exception {
        assertTotals(doc(version, otherSchema() + ".sq_src"), version, otherTotal());
    }

    @ParameterizedTest
    @ValueSource(strings = {"0.3.0.dev0", "0.2.0.dev0"})
    void aStructuredSourceReadsItsSchema(String version) throws Exception {
        String source = "{kind: table, identifier: [" + otherSchema() + ", sq_src]}";
        assertTotals(doc(version, source), version, otherTotal());
    }

    @ParameterizedTest
    @ValueSource(strings = {"0.3.0.dev0", "0.2.0.dev0"})
    void aSchemaTheWarehouseLacksIsAnError(String version) throws Exception {
        String doc = doc(version, "sq_nosuch.sq_src");
        try (OssieEngine engine = engine(doc)) {
            assertError(() -> shelfTotal(engine, version));
            assertError(() -> engine.executeSql("SELECT SUM(\"v\") FROM \"d\""));
        }
        try (Connection c = factoryConnection(doc, version)) {
            assertError(() -> total(c));
        }
    }

    /**
     * Two schemas whose names differ only in case: a qualifier that matches one exactly reads it, and
     * one that matches neither exactly is an error rather than a guess between them.
     */
    @ParameterizedTest
    @ValueSource(strings = {"0.3.0.dev0", "0.2.0.dev0"})
    void aQualifierMatchingTwoSchemasOnlyIgnoringCaseIsAnError(String version) throws Exception {
        boolean created;
        try (Connection c = DriverManager.getConnection(jdbcUrl(), user(), password());
                Statement st = c.createStatement()) {
            created = createCaseTwinSchemas(st);
        }
        org.junit.jupiter.api.Assumptions.assumeTrue(created, "schema names cannot differ only in case here");
        assertTotals(doc(version, "{kind: table, identifier: [sq_case, sq_src]}"), version, 5);
        assertTotals(doc(version, "{kind: table, identifier: [SQ_CASE, sq_src]}"), version, 9);
        String doc = doc(version, "Sq_Case.sq_src");
        try (OssieEngine engine = engine(doc)) {
            assertCaseError(() -> shelfTotal(engine, version));
            assertCaseError(() -> engine.executeSql("SELECT SUM(\"v\") FROM \"d\""));
        }
        try (Connection c = factoryConnection(doc, version)) {
            assertCaseError(() -> total(c));
        }
    }

    /**
     * Two tables whose names differ only in case, unqualified and in a named schema: a source that
     * matches one exactly reads it, and one that matches neither exactly is an error rather than a
     * guess between them.
     */
    @ParameterizedTest
    @ValueSource(strings = {"0.3.0.dev0", "0.2.0.dev0"})
    void aSourceMatchingTwoTablesOnlyIgnoringCaseIsAnError(String version) throws Exception {
        boolean created;
        try (Connection c = DriverManager.getConnection(jdbcUrl(), user(), password());
                Statement st = c.createStatement()) {
            created = createCaseTwinTables(st);
        }
        org.junit.jupiter.api.Assumptions.assumeTrue(created, "table names cannot differ only in case here");
        assertTotals(doc(version, "sq_tu"), version, 1);
        assertTotals(doc(version, "SQ_TU"), version, 2);
        assertTotals(doc(version, otherSchema() + ".sq_tq"), version, 3);
        assertTotals(doc(version, otherSchema() + ".SQ_TQ"), version, 4);
        assertTableCaseError(doc(version, "Sq_Tu"), version, "Sq_Tu", "sq_tu", "SQ_TU");
        assertTableCaseError(doc(version, otherSchema() + ".Sq_Tq"), version, "Sq_Tq", "sq_tq", "SQ_TQ");
    }

    private void assertTableCaseError(String doc, String version, String... names) throws Exception {
        try (OssieEngine engine = engine(doc)) {
            assertNamed(() -> shelfTotal(engine, version), names);
            assertNamed(() -> engine.executeSql("SELECT SUM(\"v\") FROM \"d\""), names);
        }
        try (Connection c = factoryConnection(doc, version)) {
            assertNamed(() -> total(c), names);
        }
    }

    private static void assertNamed(Executable query, String... names) {
        Throwable e = assertThrows(Exception.class, query);
        StringBuilder messages = new StringBuilder();
        for (Throwable t = e; t != null; t = t.getCause())
            messages.append(t.getMessage()).append('\n');
        String text = messages.toString();
        for (String name : names) assertTrue(text.contains(name), name + " in " + text);
    }

    private static void assertCaseError(Executable query) {
        Throwable e = assertThrows(Exception.class, query);
        StringBuilder messages = new StringBuilder();
        for (Throwable t = e; t != null; t = t.getCause())
            messages.append(t.getMessage()).append('\n');
        String text = messages.toString();
        assertTrue(text.contains("Sq_Case") && text.contains("sq_case") && text.contains("SQ_CASE"), text);
    }

    @org.junit.jupiter.api.Test
    void oneTableNameReadFromTwoSchemasIsRejected() {
        String doc =
                """
                version: 0.3.0.dev0
                name: Sq
                datasets:
                - name: d
                  source: sq_src
                  fields:
                  - {name: v, expression: {sql: v}}
                - name: e
                  source: %s.sq_src
                  fields:
                  - {name: v, expression: {sql: v}}
                """
                        .formatted(otherSchema());
        Throwable e = assertThrows(Exception.class, () -> {
            try (OssieEngine engine = engine(doc)) {
                engine.executeSql("SELECT SUM(\"v\") FROM \"d\"");
            }
        });
        StringBuilder messages = new StringBuilder();
        for (Throwable t = e; t != null; t = t.getCause())
            messages.append(t.getMessage()).append('\n');
        assertTrue(messages.toString().contains("from different schemas"), messages.toString());
    }

    private void assertTotals(String doc, String version, int expected) throws Exception {
        try (OssieEngine engine = engine(doc)) {
            assertEquals(expected, shelfTotal(engine, version), "shelf");
            Object raw = engine.executeSql("SELECT SUM(\"v\") AS s FROM \"d\"")
                    .getRecords()
                    .get(0)
                    .get("S");
            assertEquals(expected, ((Number) raw).intValue(), "executeSql");
            try (Connection c = engine.openConnection()) {
                assertEquals(expected, total(c), "openConnection");
            }
        }
        try (Connection c = factoryConnection(doc, version)) {
            assertEquals(expected, total(c), "OssieSchemaFactory");
        }
    }

    private static void assertError(Executable query) {
        Throwable e = assertThrows(Exception.class, query);
        StringBuilder messages = new StringBuilder();
        for (Throwable t = e; t != null; t = t.getCause())
            messages.append(t.getMessage()).append('\n');
        assertTrue(messages.toString().contains("sq_nosuch"), messages.toString());
    }

    private static int shelfTotal(OssieEngine engine, String version) throws Exception {
        String metric = version.equals("0.3.0.dev0") ? "d.total" : "total";
        Object total = engine.execute(
                        OssieQuery.builder().factDataset("d").values(metric).build())
                .getRecords()
                .get(0)
                .get(metric);
        return ((Number) total).intValue();
    }

    private static int total(Connection c) throws SQLException {
        try (Statement st = c.createStatement();
                ResultSet rs = st.executeQuery("SELECT SUM(\"v\") FROM \"d\"")) {
            rs.next();
            return rs.getInt(1);
        }
    }

    private OssieEngine engine(String doc) throws Exception {
        return OssieEngine.builder()
                .semanticModelYaml(doc)
                .jdbcUrl(jdbcUrl())
                .credentials(user(), password())
                .build();
    }

    private Connection factoryConnection(String doc, String version) throws SQLException {
        Properties props = OssieSchemaFactory.connectionProperties(version);
        props.setProperty("caseSensitive", "false");
        props.setProperty(
                "model",
                "inline:{\"version\":\"1.0\",\"defaultSchema\":\"Sq\",\"schemas\":[{\"name\":\"Sq\",\"type\":\"custom\","
                        + "\"factory\":\"" + OssieSchemaFactory.class.getName() + "\",\"operand\":{"
                        + "\"ossieDocumentInline\":" + json(doc) + ",\"jdbcUrl\":" + json(jdbcUrl())
                        + (user() == null ? "" : ",\"jdbcUser\":" + json(user()))
                        + (password() == null ? "" : ",\"jdbcPassword\":" + json(password())) + "}}]}");
        return DriverManager.getConnection("jdbc:calcite:", props);
    }

    private static String json(String s) {
        return "\"" + s.replace("\\", "\\\\").replace("\"", "\\\"").replace("\n", "\\n") + "\"";
    }
}
