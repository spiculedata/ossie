/*
 *   Copyright 2026 Spicule Ltd
 *   Apache License, Version 2.0.
 */
package bi.saiku.ossie.sql.pushdown;

import static org.junit.jupiter.api.Assertions.assertEquals;

import bi.saiku.ossie.sql.OssieEngine;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** {@link ExactDecimalComparisonContract} on H2. */
class H2ExactDecimalComparisonTest extends ExactDecimalComparisonContract {

    @TempDir
    static Path dir;

    @Override
    protected String jdbcUrl() {
        return "jdbc:h2:" + dir.resolve("xc").toAbsolutePath();
    }

    /**
     * Ossie's checks act only on statements over Ossie schemas: a plain Calcite connection in the
     * same JVM, with Calcite's own type system, plans as Calcite does after an engine is built.
     */
    @Test
    void otherCalciteConnectionsAreUnaffected() throws Exception {
        String h2 = "jdbc:h2:" + dir.resolve("plain").toAbsolutePath();
        try (Connection c = DriverManager.getConnection(h2);
                Statement st = c.createStatement()) {
            st.execute("DROP TABLE IF EXISTS T");
            st.execute("CREATE TABLE T (ID INT, K DECIMAL(19,0), S DECIMAL(10,4))");
            st.execute("INSERT INTO T VALUES (1, -2, -1.5), (2, 2, 2.0)");
        }
        String doc = "version: 0.3.0.dev0\nname: P\ndatasets:\n- name: t\n  source: T\n  primary_key: [ID]\n"
                + "  fields:\n  - {name: id, expression: {sql: \"ID\"}}\n";
        try (OssieEngine engine =
                OssieEngine.builder().semanticModelYaml(doc).jdbcUrl(h2).build()) {
            engine.executeSql("SELECT COUNT(*) FROM \"t\"");
        }
        String model = "inline:{\"version\":\"1.0\",\"defaultSchema\":\"H\",\"schemas\":[{\"name\":\"H\","
                + "\"type\":\"jdbc\",\"jdbcUrl\":\"" + h2 + "\",\"jdbcSchema\":\"PUBLIC\"}]}";
        List<String> failed = new ArrayList<>();
        try (Connection c = DriverManager.getConnection("jdbc:calcite:model=" + model + ";lex=JAVA")) {
            for (String q : List.of(
                    "SELECT ID FROM T WHERE K = 1.5",
                    "SELECT ID FROM T WHERE K < 1.5",
                    "SELECT ID FROM T WHERE K = S",
                    "SELECT ID FROM T WHERE K IN (SELECT S FROM T)",
                    "SELECT COALESCE(K, 1.5) FROM T",
                    "SELECT k FROM (VALUES (CAST(1 AS DECIMAL(19,0)))) AS v(k) WHERE k = 1.5",
                    "SELECT ID FROM T WHERE CAST(S AS DECIMAL(19,0)) = 2")) {
                try (Statement st = c.createStatement();
                        ResultSet rs = st.executeQuery(q)) {
                    while (rs.next()) rs.getObject(1);
                } catch (Exception e) {
                    failed.add(q + ": " + e.getMessage());
                }
            }
        }
        assertEquals(List.of(), failed);
    }

    private static final String KK_DOC = "version: 0.3.0.dev0\nname: P\ndatasets:\n- name: kk\n  source: KK\n"
            + "  primary_key: [ID]\n  fields:\n  - {name: id, expression: {sql: \"ID\"}}\n"
            + "  - {name: k, expression: {sql: \"K\"}}\n  - {name: s, expression: {sql: \"S\"}}\n";

    /** {@code [query over "kk" (written {kk}), rows the warehouse gives]}. */
    private static final String[][] KK_QUERIES = {
        {"SELECT \"id\" FROM {kk} WHERE \"k\" = 1.5 ORDER BY 1", "[]"},
        {"SELECT \"id\" FROM {kk} WHERE \"k\" < 1.5 ORDER BY 1", "[1, 2, 3]"},
        {"SELECT \"id\" FROM {kk} WHERE \"k\" = \"s\" ORDER BY 1", "[2, 4]"},
        {"SELECT \"id\" FROM {kk} WHERE \"k\" IN (SELECT \"s\" FROM {kk}) ORDER BY 1", "[2, 4]"},
    };

    private String kkUrl() throws SQLException {
        String h2 = "jdbc:h2:" + dir.resolve("kk").toAbsolutePath();
        try (Connection c = DriverManager.getConnection(h2);
                Statement st = c.createStatement()) {
            st.execute("DROP TABLE IF EXISTS KK");
            st.execute("CREATE TABLE KK (ID INT, K DECIMAL(38,0), S DECIMAL(10,4))");
            st.execute("INSERT INTO KK VALUES (1, -2, -1.5), (2, -1, -1.0), (3, 1, 1.5), (4, 2, 2.0)");
        }
        return h2;
    }

    private static void expectExactOrLoud(Connection c, String table, List<String> wrong) {
        for (String[] q : KK_QUERIES) {
            String sql = q[0].replace("{kk}", table);
            try (Statement st = c.createStatement();
                    ResultSet rs = st.executeQuery(sql)) {
                List<String> ids = new ArrayList<>();
                while (rs.next()) ids.add(rs.getString(1));
                if (!ids.toString().equals(q[1])) wrong.add(sql + " gave " + ids + ", not " + q[1]);
            } catch (Exception e) {
                // loud: fine
            }
        }
    }

    /**
     * A later {@code Hook.PROGRAM} handler that replaces the program drops Ossie's rewritten plan:
     * the statement then fails rather than running the plan Calcite would have rounded in.
     */
    @Test
    void aReplacedProgramFailsRatherThanRoundingComparisons() throws Exception {
        String h2 = kkUrl();
        List<String> wrong = new ArrayList<>();
        try (OssieEngine engine = OssieEngine.builder()
                        .semanticModelYaml(KK_DOC)
                        .jdbcUrl(h2)
                        .build();
                Connection c = engine.openConnection();
                org.apache.calcite.runtime.Hook.Closeable replaced = org.apache.calcite.runtime.Hook.PROGRAM.addThread(
                        (java.util.function.Consumer<org.apache.calcite.util.Holder<org.apache.calcite.tools.Program>>)
                                h -> h.set(org.apache.calcite.tools.Programs.standard()))) {
            expectExactOrLoud(c, "\"kk\"", wrong);
        }
        assertEquals(List.of(), wrong);
    }

    /**
     * An Ossie schema under another schema gets the same checks; a plain JDBC schema beside an
     * Ossie schema on the same connection plans as Calcite does.
     */
    @Test
    void nestedOssieSchemasAreCheckedAndPlainSchemasBesideThemAreNot() throws Exception {
        String h2 = kkUrl();
        Path yaml = Files.writeString(dir.resolve("kk.yaml"), KK_DOC);
        java.util.Map<String, Object> operand =
                new java.util.HashMap<>(java.util.Map.of("ossieYaml", yaml.toString(), "jdbcUrl", h2));
        java.util.Properties p = new java.util.Properties();
        p.setProperty("caseSensitive", "false");
        p.setProperty("typeSystem", "bi.saiku.ossie.sql.internal.OssieTypeSystem#INSTANCE");
        List<String> wrong = new ArrayList<>();
        List<String> failedPlain = new ArrayList<>();
        try (Connection c = DriverManager.getConnection("jdbc:calcite:", p)) {
            org.apache.calcite.schema.SchemaPlus root =
                    c.unwrap(org.apache.calcite.jdbc.CalciteConnection.class).getRootSchema();
            org.apache.calcite.schema.SchemaPlus outer =
                    root.add("outer", new org.apache.calcite.schema.impl.AbstractSchema());
            outer.add("P", new bi.saiku.ossie.sql.internal.OssieSchemaFactory().create(outer, "P", operand));
            root.add(
                    "J",
                    org.apache.calcite.adapter.jdbc.JdbcSchema.create(
                            root,
                            "J",
                            org.apache.calcite.adapter.jdbc.JdbcSchema.dataSource(h2, null, null, null),
                            null,
                            null));
            expectExactOrLoud(c, "\"outer\".\"P\".\"kk\"", wrong);
            for (String q : List.of(
                    "SELECT ID FROM J.KK WHERE S = 1.5", "SELECT ID FROM J.KK WHERE CAST(S AS DECIMAL(19,0)) = 2")) {
                try (Statement st = c.createStatement();
                        ResultSet rs = st.executeQuery(q)) {
                    while (rs.next()) rs.getObject(1);
                } catch (Exception e) {
                    failedPlain.add(q + ": " + e.getMessage());
                }
            }
        }
        assertEquals(List.of(), wrong, "nested");
        assertEquals(List.of(), failedPlain, "plain beside Ossie");
    }
}
