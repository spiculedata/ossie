/*
 *   Copyright 2026 Spicule Ltd
 *   Apache License, Version 2.0.
 */
package bi.saiku.ossie.sql.filters;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeFalse;

import bi.saiku.ossie.sql.OssieEngine;
import bi.saiku.ossie.sql.OssieQuery;
import bi.saiku.ossie.sql.OssieResult;
import java.io.PrintWriter;
import java.io.StringWriter;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.List;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * Postgres column types a filter must treat specially: ENUM, which does not compare with a VARCHAR
 * parameter, and {@code numeric} without a precision, whose values Calcite would round to integers.
 * Skipped unless {@code ossie.test.postgres.url} (or {@code OSSIE_TEST_POSTGRES_URL}) is set.
 */
class PostgresColumnTypeFilterTest {

    private static final String LEGACY =
            """
            version: 0.2.0.dev0
            semantic_model:
            - name: m
              datasets:
              - name: t
                source: ct_t
                fields:
                - name: mood
                  expression: {dialects: [{dialect: ANSI_SQL, expression: mood}]}
                - name: code
                  expression: {dialects: [{dialect: ANSI_SQL, expression: code}]}
              - name: u
                source: ct_n
              metrics:
              - name: n
                expression: {dialects: [{dialect: ANSI_SQL, expression: COUNT(*)}]}
            """;

    private static final String CURRENT =
            """
            version: 0.3.0.dev0
            name: m
            datasets:
            - name: t
              source: ct_t
              fields:
              - {name: mood, expression: {sql: mood}}
              - {name: code, expression: {sql: code}}
            - name: u
              source: ct_n
            metrics:
            - {name: n, expression: {sql: COUNT(t.code)}}
            """;

    private final LiveDatabase db = LiveDatabase.require("postgres");

    @BeforeEach
    void seed() throws SQLException {
        execute(
                "DROP TABLE IF EXISTS ct_t",
                "DROP TYPE IF EXISTS ct_mood",
                "CREATE TYPE ct_mood AS ENUM ('sad', 'ok', 'happy')",
                "CREATE TABLE ct_t (id INT, mood ct_mood, code CHAR(6))",
                "INSERT INTO ct_t VALUES (1,'sad','A'), (2,'ok','B'), (3,'happy','B'), (4,'happy','C'), (5,'ok','D\\x')",
                "DROP TABLE IF EXISTS ct_n",
                "CREATE TABLE ct_n (id INT, v NUMERIC, d NUMERIC(10,2), w NUMERIC(8,0))",
                "INSERT INTO ct_n VALUES (1,19.99,1.5,1), (2,20.49,2.5,2), (3,20.5,3.5,3), (4,100.00,4.5,4)");
    }

    @AfterEach
    void drop() throws SQLException {
        execute("DROP TABLE IF EXISTS ct_n", "DROP TABLE IF EXISTS ct_t", "DROP TYPE IF EXISTS ct_mood");
    }

    @ParameterizedTest
    @ValueSource(strings = {LEGACY, CURRENT})
    void singleValuesFilterAnEnumColumn(String model) throws Exception {
        try (OssieEngine engine = engine(model)) {
            assertEquals(2, count(engine, "mood", "EQ", "happy"));
            assertEquals(3, count(engine, "mood", "NEQ", "happy"));
            assertEquals(2, count(engine, "mood", "GT", "ok"));
            assertEquals(4, count(engine, "mood", "IN", "happy", "ok"));
            assertEquals(2, count(engine, "code", "EQ", "B"));
            assertEquals(1, count(engine, "code", "EQ", "D\\x"));
            assertEquals(0, count(engine, "code", "EQ", "B'"));
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {LEGACY, CURRENT})
    void readingANumericColumnWithoutAPrecisionFailsNamingIt(String model) throws Exception {
        try (OssieEngine engine = engine(model)) {
            for (String sql : List.of(
                    "SELECT id FROM u WHERE v = 20.5",
                    "SELECT id FROM u WHERE v <> 20.5",
                    "SELECT id FROM u WHERE v IN (19.99, 20.49)",
                    "SELECT AVG(v) FROM u",
                    "SELECT COALESCE(v, 0) FROM u")) {
                Exception e = assertThrows(Exception.class, () -> engine.executeSql(sql), sql);
                String trace = trace(e);
                // Calcite 1.41 rejects the whole table itself
                assertTrue(
                        trace.contains("Column v of warehouse table ct_n") || trace.contains("DECIMAL precision 0"),
                        sql + ": " + trace);
            }
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {LEGACY, CURRENT})
    void otherColumnsOfThatTableStayReadable(String model) throws Exception {
        try (OssieEngine engine = engine(model)) {
            try {
                engine.executeSql("SELECT id FROM u");
            } catch (SQLException e) {
                assumeFalse(trace(e).contains("DECIMAL precision 0"), "Calcite 1.41 rejects the whole table");
                throw e;
            }
            assertEquals(4, rows(engine, "SELECT id FROM u"));
            assertEquals(1, rows(engine, "SELECT id, w FROM u WHERE d = 2.5"));
            assertEquals(2, rows(engine, "SELECT id FROM u WHERE w IN (1, 3)"));
            assertEquals(1, rows(engine, "SELECT COUNT(*), SUM(d) FROM u"));
            assertEquals(4, rows(engine, "SELECT t.code, u.d FROM u JOIN t ON t.id = u.id"));
        }
    }

    private static String trace(Exception e) {
        StringWriter trace = new StringWriter();
        e.printStackTrace(new PrintWriter(trace));
        return trace.toString();
    }

    private static int rows(OssieEngine engine, String sql) throws SQLException {
        return engine.executeSql(sql).getRecords().size();
    }

    private OssieEngine engine(String model) throws Exception {
        return OssieEngine.builder()
                .semanticModelYaml(model)
                .jdbcUrl(db.url())
                .credentials(db.user(), db.password())
                .build();
    }

    private static long count(OssieEngine engine, String field, String op, String... values) throws SQLException {
        OssieQuery.Builder query = OssieQuery.builder().factDataset("t").values("n");
        if (op.equals("IN")) {
            query.filter("t", field, op, List.of(values));
        } else {
            query.filter("t", field, op, values[0]);
        }
        OssieResult result = engine.execute(query.build());
        return ((Number) result.getRecords().get(0).get("n")).longValue();
    }

    private void execute(String... statements) throws SQLException {
        try (Connection c = DriverManager.getConnection(db.url(), db.user(), db.password());
                Statement st = c.createStatement()) {
            for (String sql : statements) st.execute(sql);
        }
    }
}
