/*
 *   Copyright 2026 Spicule Ltd
 *   Apache License, Version 2.0.
 */
package bi.saiku.ossie.sql.pushdown;

import static org.junit.jupiter.api.Assertions.assertEquals;

import bi.saiku.ossie.sql.OssieEngine;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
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
}
