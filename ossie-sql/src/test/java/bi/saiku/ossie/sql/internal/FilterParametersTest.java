/*
 *   Copyright 2026 Spicule Ltd
 *   Apache License, Version 2.0.
 */
package bi.saiku.ossie.sql.internal;

import static org.junit.jupiter.api.Assertions.assertEquals;

import bi.saiku.ossie.sql.OssieEngine;
import bi.saiku.ossie.sql.internal.OssieShelfSqlTranslator.FilterValueWriter;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.List;
import java.util.function.Function;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.junit.jupiter.api.io.TempDir;

/**
 * {@link FilterParameters} with SQL that repeats a filter value: a translation may render the
 * filter once and paste it into several places (for example one copy per query branch).
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class FilterParametersTest {

    private static final String DOC =
            """
            version: 0.3.0.dev0
            name: P
            datasets:
            - name: p_vals
              source: p_vals
              fields:
              - {name: id, expression: {sql: "id"}}
              - {name: v, expression: {sql: "v"}}
              - {name: n, expression: {sql: "n"}}
            """;

    @TempDir
    static Path dir;

    private OssieEngine engine;

    @BeforeAll
    void seed() throws Exception {
        String url = "jdbc:h2:" + dir.resolve("p").toAbsolutePath();
        try (Connection c = DriverManager.getConnection(url);
                Statement st = c.createStatement()) {
            st.execute("CREATE TABLE p_vals (id INT, v VARCHAR(20), n INT)");
            st.execute("INSERT INTO p_vals VALUES (1, 'a''b', 10), (2, 'x', 20), (3, 'a''b', 30)");
        }
        engine = OssieEngine.builder().semanticModelYaml(DOC).jdbcUrl(url).build();
    }

    @AfterAll
    void close() {
        engine.close();
    }

    @Test
    void aValueRepeatedInTheTextIsPassedForEveryCopy() throws Exception {
        List<Integer> ids = run(w -> {
            String v = w.write("a'b");
            return "SELECT \"id\" FROM \"p_vals\" WHERE \"v\" = " + v + " UNION ALL "
                    + "SELECT \"id\" FROM \"p_vals\" WHERE \"v\" = " + v + " ORDER BY 1";
        });
        assertEquals(List.of(1, 1, 3, 3), ids);
    }

    @Test
    void repeatedValuesOfDifferentKindsKeepTheirOrder() throws Exception {
        List<Integer> ids = run(w -> {
            String v = w.write("a'b");
            String n = w.write("20");
            String where = " WHERE \"v\" = " + v + " OR \"n\" = " + n;
            return "SELECT \"id\" FROM \"p_vals\"" + where + " UNION ALL SELECT \"id\" FROM \"p_vals\"" + where
                    + " AND \"n\" > " + n + " ORDER BY 1";
        });
        assertEquals(List.of(1, 1, 2, 3, 3), ids);
    }

    @Test
    void aRepeatedInListIsWrittenForEveryCopy() throws Exception {
        List<Integer> ids = run(w -> {
            String in = w.writeIn("\"n\"", List.of("10", "30"));
            return "SELECT \"id\" FROM \"p_vals\" WHERE " + in + " UNION ALL SELECT \"id\" FROM \"p_vals\" WHERE " + in
                    + " ORDER BY 1";
        });
        assertEquals(List.of(1, 1, 3, 3), ids);
    }

    private List<Integer> run(Function<FilterValueWriter, String> translate) throws SQLException {
        try (Connection c = engine.openConnection();
                PreparedStatement ps = FilterParameters.prepare(c, translate);
                ResultSet rs = ps.executeQuery()) {
            List<Integer> ids = new java.util.ArrayList<>();
            while (rs.next()) ids.add(rs.getInt(1));
            return ids;
        }
    }
}
