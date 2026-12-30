/*
 *   Copyright 2026 Spicule Ltd
 *   Apache License, Version 2.0.
 */
package bi.saiku.ossie.sql.temporal;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import bi.saiku.ossie.sql.OssieEngine;
import bi.saiku.ossie.sql.OssieQuery;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.Statement;
import java.util.Map;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

/**
 * Filters, MIN and MAX on a time zone column, which Calcite types as {@code ANY}: the warehouse
 * compares it with dates, timestamps and other such columns, so they are not refused as other
 * untyped columns' comparisons are.
 */
class TimeZoneColumnFiltersTest {

    @TempDir
    Path dir;

    private static final String LEGACY =
            """
            version: 0.2.0.dev0
            semantic_model:
            - name: m
              datasets:
              - name: ev
                source: ev
                fields:
                - name: tz
                  expression: {dialects: [{dialect: ANSI_SQL, expression: tz}]}
              metrics:
              - name: n
                expression: {dialects: [{dialect: ANSI_SQL, expression: COUNT(*)}]}
            """;

    private static final String CURRENT =
            """
            version: 0.3.0.dev0
            name: m
            datasets:
            - name: ev
              source: ev
              fields:
              - {name: id, expression: {sql: id}}
              - {name: tz, expression: {sql: tz}}
            metrics:
            - {name: n, expression: {sql: COUNT(ev.id)}}
            """;

    /** Six rows, on the first of January to June at 10:00; tz2 is the first of March at 10:00. */
    private OssieEngine engine(String warehouse, String version) throws Exception {
        boolean isDuckDb = warehouse.equals("duckdb");
        String url = isDuckDb ? "jdbc:duckdb:" + dir.resolve("tz.db") : "jdbc:h2:file:" + dir.resolve("tz");
        String type = isDuckDb ? "TIMESTAMPTZ" : "TIMESTAMP(6) WITH TIME ZONE";
        try (Connection c = DriverManager.getConnection(url);
                Statement s = c.createStatement()) {
            s.execute("CREATE TABLE ev (id INT, tz " + type + ", tz2 " + type + ", label VARCHAR(40))");
            for (int i = 1; i <= 6; i++) {
                s.execute("INSERT INTO ev VALUES (" + i + ", TIMESTAMP '2024-0" + i
                        + "-01 10:00:00', TIMESTAMP '2024-03-01 10:00:00', '2024-03-01 10:00:00')");
            }
        }
        return OssieEngine.builder()
                .semanticModelYaml(version.equals("legacy") ? LEGACY : CURRENT)
                .jdbcUrl(url)
                .build();
    }

    private static long count(OssieEngine engine, String condition) throws Exception {
        Map<String, Object> row = engine.executeSql("SELECT COUNT(*) AS n FROM ev WHERE " + condition)
                .getRecords()
                .get(0);
        return ((Number) row.values().iterator().next()).longValue();
    }

    @ParameterizedTest
    @CsvSource({"duckdb,legacy", "duckdb,current", "h2,legacy", "h2,current"})
    void comparesWithDatesTimestampsAndColumns(String warehouse, String version) throws Exception {
        try (OssieEngine e = engine(warehouse, version)) {
            assertEquals(1, count(e, "tz = TIMESTAMP '2024-03-01 10:00:00'"));
            assertEquals(5, count(e, "tz <> TIMESTAMP '2024-03-01 10:00:00'"));
            assertEquals(2, count(e, "tz >= TIMESTAMP '2024-03-01 00:00:00' AND tz < TIMESTAMP '2024-05-01 00:00:00'"));
            assertEquals(3, count(e, "tz BETWEEN DATE '2024-03-01' AND DATE '2024-06-01'"));
            assertEquals(4, count(e, "tz >= DATE '2024-03-01'"));
            assertEquals(4, count(e, "tz >= '2024-03-01'"));
            assertEquals(2, count(e, "tz IN (TIMESTAMP '2024-03-01 10:00:00', TIMESTAMP '2024-04-01 10:00:00')"));
            assertEquals(3, count(e, "tz <= tz2"));
        }
    }

    @ParameterizedTest
    @CsvSource({"duckdb,legacy", "duckdb,current", "h2,legacy", "h2,current"})
    void shelfDateFiltersWork(String warehouse, String version) throws Exception {
        try (OssieEngine e = engine(warehouse, version)) {
            OssieQuery range = OssieQuery.builder()
                    .factDataset("ev")
                    .values("n")
                    .filter("ev", "tz", "GTE", "2024-03-01")
                    .filter("ev", "tz", "LT", "2024-05-01")
                    .build();
            assertEquals(2L, ((Number) e.execute(range).getRecords().get(0).get("n")).longValue());
        }
    }

    @ParameterizedTest
    @CsvSource({"duckdb,legacy", "duckdb,current", "h2,legacy", "h2,current"})
    void minAndMaxAreTheWarehouses(String warehouse, String version) throws Exception {
        try (OssieEngine e = engine(warehouse, version)) {
            assertEquals(
                    1,
                    e.executeSql("SELECT id FROM ev WHERE tz = (SELECT MAX(tz) FROM ev)")
                            .getRecords()
                            .size());
            assertEquals(
                    1,
                    e.executeSql("SELECT label FROM ev GROUP BY label HAVING MAX(tz) > TIMESTAMP '2024-05-01 00:00:00'")
                            .getRecords()
                            .size());
        }
    }

    @ParameterizedTest
    @CsvSource({"duckdb,current", "h2,current"})
    void comparisonsWithNumbersAndTextColumnsAreStillRefused(String warehouse, String version) throws Exception {
        try (OssieEngine e = engine(warehouse, version)) {
            assertThrows(Exception.class, () -> count(e, "tz > 5"));
            assertThrows(Exception.class, () -> count(e, "tz = label"));
            assertThrows(Exception.class, () -> e.executeSql("SELECT id, MIN(tz) OVER () AS lo FROM ev"));
        }
    }
}
