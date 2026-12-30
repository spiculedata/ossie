/*
 *   Copyright 2026 Spicule Ltd
 *   Apache License, Version 2.0.
 */
package bi.saiku.ossie.sql;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.List;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/** Smaller problems the 0.2.0 review left open (issue #60). */
class ReviewLeftoversTest {

    private static final String URL = "jdbc:h2:mem:leftovers;DB_CLOSE_DELAY=-1";

    @BeforeEach
    void seed() throws SQLException {
        run("CREATE TABLE w (id INT, \"USER\" VARCHAR(9), \"DATE\" INT, \"YEAR\" INT, \"MONTH\" INT, \"ORDER\" INT,"
                + " \"VALUE\" INT, \"RANK\" INT, \"COUNT\" INT)");
        run("INSERT INTO w VALUES (1, 'tim', 7, 7, 7, 7, 7, 7, 7), (2, 'ann', 7, 7, 7, 7, 7, 7, 7)");
    }

    @AfterEach
    void drop() throws SQLException {
        run("DROP ALL OBJECTS");
    }

    private static void run(String sql) throws SQLException {
        try (Connection c = DriverManager.getConnection(URL);
                Statement s = c.createStatement()) {
            s.execute(sql);
        }
    }

    private static String current(String modelName, String fieldSql) {
        return """
                version: 0.3.0.dev0
                name: %s
                datasets:
                - name: t
                  source: w
                  fields:
                  - {name: id, expression: {sql: id}}
                  - {name: f, expression: {sql: "%s"}}
                metrics:
                - {name: n, expression: {sql: COUNT(t.id)}}
                """
                .formatted(modelName, fieldSql);
    }

    private static String legacy(String version, String modelName) {
        return """
                version: %s
                semantic_model:
                - name: %s
                  datasets:
                  - name: t
                    source: w
                    fields:
                    - name: f
                      expression: {dialects: [{dialect: ANSI_SQL, expression: id}]}
                  metrics:
                  - name: n
                    expression: {dialects: [{dialect: ANSI_SQL, expression: COUNT(*)}]}
                """
                .formatted(version, modelName);
    }

    private static OssieEngine engine(String yaml) throws Exception {
        return OssieEngine.builder().semanticModelYaml(yaml).jdbcUrl(URL).build();
    }

    private static List<Object> values(String yaml) throws Exception {
        OssieQuery query =
                OssieQuery.builder().factDataset("t").rows("t", "f").values("n").build();
        try (OssieEngine engine = engine(yaml)) {
            return engine.execute(query).getRecords().stream()
                    .map(r -> r.get("t.f"))
                    .sorted()
                    .toList();
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"date", "year", "month", "order", "value", "rank", "count", "ORDER"})
    void aFieldCanNameAColumnThatIsASqlKeyword(String column) throws Exception {
        assertEquals(List.of(7), values(current("m", column)));
    }

    @Test
    void aColumnNamedUserIsNotTheDatabaseUser() throws Exception {
        assertEquals(List.of("ann", "tim"), values(current("m", "user")));
        assertEquals(List.of("ANN", "TIM"), values(current("m", "UPPER(user)")));
    }

    @Test
    void functionsWithoutParenthesesAreStillFunctions() throws Exception {
        assertEquals(1, values(current("m", "CURRENT_DATE")).size());
        assertEquals(List.of(true), values(current("m", "TRUE")));
    }

    @Test
    void aKeywordColumnInsideAnExpressionGetsAUsefulError() {
        Exception e = assertThrows(Exception.class, () -> values(current("m", "order + 1")));
        assertTrue(e.getMessage().contains("double quotes"), e.getMessage());
        assertTrue(e.getMessage().length() < 400, e.getMessage());
    }

    @ParameterizedTest
    @ValueSource(strings = {"0.2.0", "0.1.2", "1.1"})
    void anUnknownVersionIsNamed(String version) {
        Exception e = assertThrows(Exception.class, () -> values(legacy(version, "m")));
        assertTrue(e.getMessage().contains("'" + version + "'"), e.getMessage());
        assertTrue(e.getMessage().contains("0.2.0.dev0"), e.getMessage());
    }

    @Test
    void aMissingNameIsAnError() {
        for (String yaml : List.of(
                current("m", "id").replace("name: m\n", ""),
                current("m", "id").replace("- name: t\n  source", "- source"),
                legacy("0.2.0.dev0", "m").replace("- name: m\n  datasets", "- datasets"),
                legacy("0.2.0.dev0", "m").replace("- name: t\n    source", "- source"))) {
            Exception e = assertThrows(IllegalArgumentException.class, () -> values(yaml));
            assertTrue(e.getMessage().contains("has no name"), e.getMessage());
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"Bob's", "Größe 100%", "a/b & c"})
    void aModelNameCanHoldAnyCharacter(String name) throws Exception {
        assertEquals(List.of(1, 2), values(legacy("0.2.0.dev0", "\"" + name + "\"")));
        assertEquals(List.of(1, 2), values(current("\"" + name + "\"", "id")));
    }

    @Test
    void inWithOneValueIsAListOfOne() throws Exception {
        OssieQuery query = OssieQuery.builder()
                .factDataset("t")
                .values("n")
                .filter("t", "f", "IN", "2")
                .build();
        try (OssieEngine engine = engine(legacy("0.2.0.dev0", "m"))) {
            assertEquals(1L, ((Number) engine.execute(query).getRecords().get(0).get("n")).longValue());
        }
    }

    /** More connections than the pool holds: each must give its warehouse connection back. */
    @Test
    void closingAConnectionClosesItsOpenResults() throws Exception {
        try (OssieEngine engine = engine(legacy("0.2.0.dev0", "m"))) {
            for (int i = 0; i < 40; i++) {
                Connection c = engine.openConnection();
                ResultSet rs = i % 2 == 0
                        ? c.createStatement().executeQuery("SELECT id FROM \"t\"")
                        : c.prepareStatement("SELECT id FROM \"t\"").executeQuery();
                assertTrue(rs.next());
                c.close();
                assertTrue(c.isClosed());
            }
        }
    }
}
