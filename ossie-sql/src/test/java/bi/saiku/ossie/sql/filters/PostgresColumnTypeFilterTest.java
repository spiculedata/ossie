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
import java.sql.Driver;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.List;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;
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

    /** A bare NUMERIC on joined tables; {@code price} is also a column of the fact table. */
    private static final String JOINED =
            """
            version: 0.2.0.dev0
            semantic_model:
            - name: s
              datasets:
              - {name: sales, source: ct_sales}
              - {name: product, source: ct_product, primary_key: [id]}
              - {name: maker, source: ct_maker, primary_key: [id]}
              relationships:
              - {name: r1, from: sales, to: product, from_columns: [product_id], to_columns: [id]}
              - {name: r2, from: product, to: maker, from_columns: [maker_id], to_columns: [id]}
              metrics:
              - name: q
                expression: {dialects: [{dialect: ANSI_SQL, expression: SUM(sales.qty)}]}
              - name: rev
                expression: {dialects: [{dialect: ANSI_SQL, expression: SUM(sales.qty * product.price)}]}
              - name: avg_ms
                expression: {dialects: [{dialect: ANSI_SQL, expression: AVG(sales.ms)}]}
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
                "DROP TABLE IF EXISTS ct_sales, ct_product, ct_maker",
                "CREATE TABLE ct_maker (id INT, name VARCHAR(9), score NUMERIC)",
                "INSERT INTO ct_maker VALUES (1,'m1',1.4), (2,'m2',1.6)",
                "CREATE TABLE ct_product (id INT, name VARCHAR(9), price NUMERIC, maker_id INT)",
                "INSERT INTO ct_product VALUES (1,'a',20.49,1), (2,'b',20.5,2), (3,'c',19.99,2)",
                "CREATE TABLE ct_sales (id INT, product_id INT, qty INT, price INT, ms BIGINT)",
                "INSERT INTO ct_sales SELECT i, 1 + i % 3, 10, 7, 1700000000000 FROM generate_series(0, 11) i",
                "DROP TABLE IF EXISTS ct_n",
                "CREATE TABLE ct_n (id INT, v NUMERIC, d NUMERIC(10,2), w NUMERIC(8,0))",
                "INSERT INTO ct_n VALUES (1,19.99,1.5,1), (2,20.49,2.5,2), (3,20.5,3.5,3), (4,100.00,4.5,4)");
    }

    @AfterEach
    void drop() throws SQLException {
        execute(
                "DROP TABLE IF EXISTS ct_sales, ct_product, ct_maker",
                "DROP TABLE IF EXISTS ct_n",
                "DROP TABLE IF EXISTS ct_t",
                "DROP TYPE IF EXISTS ct_mood");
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

    @Test
    void joinedNumericColumnWithoutAPrecisionFailsNamingIt() throws Exception {
        try (OssieEngine engine = engine(JOINED)) {
            for (String[] filter : new String[][] {
                {"product", "price", "EQ", "20.5"}, {"product", "price", "NEQ", "20.5"},
                {"product", "price", "GTE", "20.5"}, {"maker", "score", "EQ", "1.4"},
            }) {
                requireUndeclared(
                        filter[1],
                        () -> engine.execute(OssieQuery.builder()
                                .factDataset("sales")
                                .values("q")
                                .filter(filter[0], filter[1], filter[2], filter[3])
                                .build()));
            }
            requireUndeclared(
                    "price",
                    () -> engine.execute(OssieQuery.builder()
                            .factDataset("sales")
                            .values("q")
                            .filter("product", "price", "IN", List.of("20.5", "7"))
                            .build()));
            requireUndeclared(
                    "price",
                    () -> engine.execute(OssieQuery.builder()
                            .factDataset("sales")
                            .rows("product", "price")
                            .values("q")
                            .build()));
            requireUndeclared(
                    "price",
                    () -> engine.execute(OssieQuery.builder()
                            .factDataset("sales")
                            .rows("product", "name")
                            .values("rev")
                            .build()));
            for (String sql : List.of(
                    "SELECT SUM(s.qty) FROM sales s, product p WHERE p.price = 20.5",
                    "SELECT AVG(p.price) FROM sales s, product p",
                    "SELECT p.price * 2 FROM sales s, product p",
                    "SELECT SUM(s.qty) FROM sales s, product p, maker m WHERE p.price > 20.49",
                    "SELECT m.score, SUM(s.qty) FROM sales s, product p, maker m GROUP BY m.score",
                    "SELECT SUM(s.qty) FROM sales s, product p, maker m WHERE m.score + 1 > 2.5")) {
                requireUndeclared(sql.contains("score") ? "score" : "price", () -> engine.executeSql(sql));
            }
        }
    }

    @Test
    void relationshipKeyedOnItFailsNamingIt() throws Exception {
        String model = JOINED.replace(
                "from: product, to: maker, from_columns: [maker_id], to_columns: [id]",
                "from: product, to: maker, from_columns: [maker_id], to_columns: [score]");
        try (OssieEngine engine = engine(model)) {
            requireUndeclared("score", () -> engine.executeSql("SELECT m.name FROM product p, maker m"));
        }
    }

    @Test
    void numericColumnWithoutAPrecisionInANamedSchemaFailsNamingIt() throws Exception {
        execute(
                "DROP SCHEMA IF EXISTS ct_s CASCADE",
                "CREATE SCHEMA ct_s",
                "CREATE TABLE ct_s.ct_far (id INT, v NUMERIC)",
                "INSERT INTO ct_s.ct_far VALUES (1, 20.49), (2, 20.5)");
        String model = LEGACY.replace("source: ct_n", "source: ct_s.ct_far");
        try (OssieEngine engine = engine(model)) {
            requireUndeclared("v", () -> engine.executeSql("SELECT COUNT(*) FROM u WHERE v = 20.5"));
            requireUndeclared("v", () -> engine.executeSql("SELECT SUM(v) FROM u"));
        } finally {
            execute("DROP SCHEMA IF EXISTS ct_s CASCADE");
        }
    }

    @Test
    void joinsThatDoNotReadItStillWork() throws Exception {
        try (OssieEngine engine = engine(JOINED)) {
            assumeWholeTableReadable(engine, "SELECT id FROM product");
            assertEquals(
                    "[{product.name=b, q=40}]",
                    records(engine.execute(OssieQuery.builder()
                            .factDataset("sales")
                            .rows("product", "name")
                            .values("q")
                            .filter("product", "name", "EQ", "b")
                            .build())));
            assertEquals(1, rows(engine, "SELECT SUM(s.price) FROM sales s, product p WHERE s.price = 7"));
            assertEquals(12, rows(engine, "SELECT s.id, p.name FROM sales s, product p"));
            assertEquals(12, rows(engine, "SELECT s.price FROM sales s, product p"));
            assertEquals(2, rows(engine, "SELECT m.name, SUM(s.qty) FROM sales s, product p, maker m GROUP BY m.name"));
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {LEGACY, CURRENT})
    void enumFilterWorksBesideARangeOnAnotherColumn(String model) throws Exception {
        try (OssieEngine engine = engine(model)) {
            for (String[] expected : new String[][] {{"EQ", "happy", "2"}, {"NEQ", "happy", "1"}}) {
                OssieResult result = engine.execute(OssieQuery.builder()
                        .factDataset("t")
                        .values("n")
                        .filter("t", "mood", expected[0], expected[1])
                        .filter("t", "code", "GTE", "B")
                        .filter("t", "code", "LTE", "C")
                        .build());
                assertEquals(expected[2], result.getRecords().get(0).get("n").toString(), expected[0]);
            }
        }
    }

    @Test
    void textRangesUseTheWarehousesOrder() throws Exception {
        try (OssieEngine engine = engine(LEGACY)) {
            // 'a' sorts after 'Z' by character code but not in the warehouse's collation
            OssieResult result = engine.execute(OssieQuery.builder()
                    .factDataset("t")
                    .values("n")
                    .filter("t", "code", "GTE", "a")
                    .filter("t", "code", "LTE", "Z")
                    .build());
            try (Connection c = DriverManager.getConnection(db.url(), db.user(), db.password());
                    Statement st = c.createStatement();
                    var rs = st.executeQuery("SELECT COUNT(*) FROM ct_t WHERE code >= 'a' AND code <= 'Z'")) {
                rs.next();
                assertEquals(rs.getLong(1), ((Number) result.getRecords().get(0).get("n")).longValue());
            }
        }
    }

    @Test
    void anotherDriversUrlBehavesTheSame() throws Exception {
        Driver wrapper = new WrapperDriver();
        DriverManager.registerDriver(wrapper);
        try (OssieEngine enums = engine(LEGACY, WrapperDriver.wrap(db.url()));
                OssieEngine averages = engine(JOINED, WrapperDriver.wrap(db.url()))) {
            assertEquals(2, count(enums, "mood", "EQ", "happy"));
            assertEquals(3, count(enums, "mood", "NEQ", "happy"));
            // the sum, 2 * 10^13, needs more than DECIMAL(19, 6)
            OssieResult average = averages.execute(
                    OssieQuery.builder().factDataset("sales").values("avg_ms").build());
            assertEquals(1700000000000d, ((Number) average.getRecords().get(0).get("avg_ms")).doubleValue(), 1e-3);
        } finally {
            DriverManager.deregisterDriver(wrapper);
        }
    }

    private static String records(OssieResult result) {
        return result.getRecords().toString();
    }

    private static void requireUndeclared(String column, Executable query) {
        String trace = trace(assertThrows(Exception.class, query));
        // Calcite 1.41 rejects the whole table itself
        assertTrue(
                trace.contains("Column " + column + " of warehouse table") || trace.contains("DECIMAL precision 0"),
                trace);
    }

    private static void assumeWholeTableReadable(OssieEngine engine, String sql) throws SQLException {
        try {
            engine.executeSql(sql);
        } catch (SQLException e) {
            assumeFalse(trace(e).contains("DECIMAL precision 0"), "Calcite 1.41 rejects the whole table");
            throw e;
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
        return engine(model, db.url());
    }

    private OssieEngine engine(String model, String url) throws Exception {
        return OssieEngine.builder()
                .semanticModelYaml(model)
                .jdbcUrl(url)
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
