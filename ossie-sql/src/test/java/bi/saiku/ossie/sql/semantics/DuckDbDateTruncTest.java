/*
 *   Copyright 2026 Spicule Ltd
 *   Apache License, Version 2.0.
 */
package bi.saiku.ossie.sql.semantics;

import static bi.saiku.ossie.sql.OssieSql2026Rewriter.TargetEngine.DUCKDB;
import static org.junit.jupiter.api.Assertions.assertEquals;

import bi.saiku.ossie.sql.OssieEngine;
import bi.saiku.ossie.sql.OssieQuery;
import bi.saiku.ossie.sql.OssieSql2026Rewriter;
import bi.saiku.ossie.sql.internal.OssieSqlDialects;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.Statement;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

/**
 * {@code DATE_TRUNC} on embedded DuckDB keeps the operand's type: DuckDB's own {@code date_trunc}
 * returns a DATE for date-level parts of a TIMESTAMP and a TIMESTAMP for clock parts of a DATE, so
 * the pushdown uses {@code time_bucket}, which keeps the type (and starts weeks on Monday).
 */
class DuckDbDateTruncTest {

    private static final String MODEL =
            """
            version: 0.3.0.dev0
            name: Trunc
            datasets:
            - name: t
              source: t
              primary_key: [id]
              fields:
              - {name: id, expression: {sql: id}}
              - {name: ts_month, expression: {sql: "DATE_TRUNC('month', ts)"}}
              - {name: ts_week, expression: {sql: "DATE_TRUNC('week', ts)"}}
              - {name: ts_hour, expression: {sql: "DATE_TRUNC('hour', ts)"}}
              - {name: d_hour, expression: {sql: "DATE_TRUNC('hour', d)"}}
              - {name: d_week, expression: {sql: "DATE_TRUNC('week', d)"}}
              - {name: d_quarter, expression: {sql: "DATE_TRUNC('quarter', d)"}}
              - {name: d_year, expression: {sql: "DATE_TRUNC('year', d)"}}
            """;

    private static final String TZ_MODEL =
            """
            version: 0.3.0.dev0
            name: TruncTz
            datasets:
            - name: t
              source: t
              primary_key: [id]
              fields:
              - {name: id, expression: {sql: id}}
              - {name: tz_month, expression: {sql: "DATE_TRUNC('month', tz)"}}
              - {name: tz_week, expression: {sql: "DATE_TRUNC('week', tz)"}}
              - {name: tz_day, expression: {sql: "DATE_TRUNC('day', tz)"}}
            """;

    private static Path dir;
    private static String url;

    @BeforeAll
    static void seed() throws Exception {
        dir = Files.createTempDirectory("ossie-duck-trunc-");
        url = "jdbc:duckdb:" + dir.resolve("t.duckdb").toAbsolutePath();
        try (Connection c = DriverManager.getConnection(url);
                Statement st = c.createStatement()) {
            st.execute("CREATE TABLE t (id INT, d DATE, ts TIMESTAMP)");
            // 1: Sunday, timestamp on a Saturday; 2: Sunday before 2000 (time_bucket's origin).
            st.execute("INSERT INTO t VALUES (1, DATE '2024-06-16', TIMESTAMP '2024-08-17 13:45:30.25'),"
                    + " (2, DATE '1999-12-26', TIMESTAMP '1999-12-26 23:59:59')");
        }
    }

    @AfterAll
    static void cleanUp() throws IOException {
        try (var walk = Files.walk(dir)) {
            walk.sorted(Comparator.reverseOrder()).map(Path::toFile).forEach(java.io.File::delete);
        }
    }

    private static List<String> column(String field) throws Exception {
        return column(url, field);
    }

    private static List<String> column(String warehouseUrl, String field) throws Exception {
        String yaml = warehouseUrl.equals(url) ? MODEL : TZ_MODEL;
        try (OssieEngine engine = OssieEngine.builder()
                .semanticModelYaml(yaml)
                .jdbcUrl(warehouseUrl)
                .build()) {
            OssieQuery q = OssieQuery.builder()
                    .factDataset("t")
                    .rows("t", "id")
                    .rows("t", field)
                    .sortByField("t", "id", "ASC")
                    .build();
            List<String> out = new ArrayList<>();
            for (Map<String, Object> row : engine.execute(q).getRecords()) {
                out.add(String.valueOf(row.get("t." + field)));
            }
            return out;
        }
    }

    @Test
    void dateTruncPushesDownAsTimeBucket() {
        assertEquals(
                "SELECT TIME_BUCKET(INTERVAL '1 month', \"TS1\") AS \"R\" FROM \"T\"",
                PushdownSql.select(
                        OssieSql2026Rewriter.rewrite("DATE_TRUNC('month', TS1)", DUCKDB), OssieSqlDialects.DUCKDB));
        assertEquals(
                "SELECT TIME_BUCKET(INTERVAL '7 days', \"D1\") AS \"R\" FROM \"T\"",
                PushdownSql.select(
                        OssieSql2026Rewriter.rewrite("DATE_TRUNC('week', D1)", DUCKDB), OssieSqlDialects.DUCKDB));
    }

    @Test
    void dateLevelPartsOfATimestampStayTimestamps() throws Exception {
        assertEquals(List.of("2024-08-01 00:00:00.0", "1999-12-01 00:00:00.0"), column("ts_month"));
        assertEquals(List.of("2024-08-12 00:00:00.0", "1999-12-20 00:00:00.0"), column("ts_week"));
        assertEquals(List.of("2024-08-17 13:00:00.0", "1999-12-26 23:00:00.0"), column("ts_hour"));
    }

    @Test
    void clockPartsOfADateStayDates() throws Exception {
        assertEquals(List.of("2024-06-16", "1999-12-26"), column("d_hour"));
    }

    @Test
    void calendarPartsOfADate() throws Exception {
        assertEquals(List.of("2024-06-10", "1999-12-20"), column("d_week"));
        assertEquals(List.of("2024-04-01", "1999-10-01"), column("d_quarter"));
        assertEquals(List.of("2024-01-01", "1999-01-01"), column("d_year"));
    }

    /**
     * A TIMESTAMPTZ truncates in the session time zone, as DuckDB's date_trunc and Postgres do
     * (time_bucket would truncate in UTC). The zone is set with {@code SET GLOBAL TimeZone} on a
     * connection held open for the test, so the engine's connections to the same database share it.
     */
    @Test
    void timestampWithTimeZoneTruncatesInTheSessionZone() throws Exception {
        String tzUrl = "jdbc:duckdb:" + dir.resolve("tz.duckdb").toAbsolutePath();
        try (Connection c = DriverManager.getConnection(tzUrl);
                Statement st = c.createStatement()) {
            st.execute("SET GLOBAL TimeZone = 'America/New_York'");
            // 2024-04-01 00:30 UTC is Sunday 2024-03-31 20:30 in New York.
            st.execute("CREATE TABLE t (id INT, tz TIMESTAMPTZ)");
            st.execute("INSERT INTO t VALUES (1, TIMESTAMPTZ '2024-04-01 00:30:00+00')");
            assertEquals(
                    "2024-03-01T05:00:00Z", instant(column(tzUrl, "tz_month").get(0)));
            assertEquals(
                    "2024-03-25T04:00:00Z", instant(column(tzUrl, "tz_week").get(0)));
            assertEquals("2024-03-31T04:00:00Z", instant(column(tzUrl, "tz_day").get(0)));
        }
    }

    private static String instant(String offsetDateTime) {
        return OffsetDateTime.parse(offsetDateTime).toInstant().toString();
    }
}
