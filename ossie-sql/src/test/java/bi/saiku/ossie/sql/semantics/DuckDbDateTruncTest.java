/*
 *   Copyright 2026 Spicule Ltd
 *   Apache License, Version 2.0.
 */
package bi.saiku.ossie.sql.semantics;

import static bi.saiku.ossie.sql.OssieSql2026Rewriter.TargetEngine.DUCKDB;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.fail;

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
import java.time.LocalDateTime;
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

    private static final List<String> PARTS =
            List.of("year", "quarter", "month", "week", "day", "hour", "minute", "second");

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
              - {name: ts_plus_month, expression: {sql: "DATE_TRUNC('month', ts + INTERVAL '1' HOUR)"}}
              - {name: ms_plus_month, expression: {sql: "DATE_TRUNC('month', ms + INTERVAL '1' HOUR)"}}
              - {name: ns_minus_day, expression: {sql: "DATE_TRUNC('day', ns - INTERVAL '1' HOUR)"}}
              - {name: ts_plus_days_hour, expression: {sql: "DATE_TRUNC('hour', ts + INTERVAL '2' DAY)"}}
              - {name: ts_plus_year_month, expression: {sql: "DATE_TRUNC('month', ts + INTERVAL '1' YEAR)"}}
            """
                    + precisionFields("ms") + precisionFields("ns");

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
              - {name: tz_plus_day, expression: {sql: "DATE_TRUNC('day', tz + INTERVAL '1' HOUR)"}}
            """;

    private static Path dir;
    private static String url;

    @BeforeAll
    static void seed() throws Exception {
        dir = Files.createTempDirectory("ossie-duck-trunc-");
        url = "jdbc:duckdb:" + dir.resolve("t.duckdb").toAbsolutePath();
        try (Connection c = DriverManager.getConnection(url);
                Statement st = c.createStatement()) {
            st.execute("CREATE TABLE t (id INT, d DATE, ts TIMESTAMP, ms TIMESTAMP_MS, ns TIMESTAMP_NS)");
            // 1: Sunday, timestamp on a Saturday; 2: Sunday before 2000 (time_bucket's origin);
            // 3: NULLs.
            st.execute("INSERT INTO t VALUES (1, DATE '2024-06-16', TIMESTAMP '2024-08-17 13:45:30.25',"
                    + " TIMESTAMP '2024-08-17 13:45:30.25', TIMESTAMP '2024-08-17 13:45:30.25'),"
                    + " (2, DATE '1999-12-26', TIMESTAMP '1999-12-26 23:59:59',"
                    + " TIMESTAMP '1999-12-26 23:59:59', TIMESTAMP '1999-12-26 23:59:59'),"
                    + " (3, NULL, NULL, NULL, NULL)");
        }
    }

    @AfterAll
    static void cleanUp() throws IOException {
        try (var walk = Files.walk(dir)) {
            walk.sorted(Comparator.reverseOrder()).map(Path::toFile).forEach(java.io.File::delete);
        }
    }

    /** One DATE_TRUNC field per part of {@code column}, named {@code <column>_<part>}. */
    private static String precisionFields(String column) {
        StringBuilder fields = new StringBuilder();
        for (String part : PARTS) {
            fields.append("  - {name: ")
                    .append(column)
                    .append('_')
                    .append(part)
                    .append(", expression: {sql: \"DATE_TRUNC('")
                    .append(part)
                    .append("', ")
                    .append(column)
                    .append(")\"}}\n");
        }
        return fields.toString();
    }

    private static List<String> column(String field) throws Exception {
        List<String> out = new ArrayList<>();
        for (Object value : values(url, MODEL, field)) out.add(String.valueOf(value));
        return out;
    }

    private static List<String> column(String warehouseUrl, String field) throws Exception {
        List<String> out = new ArrayList<>();
        for (Object value : values(warehouseUrl, TZ_MODEL, field)) out.add(String.valueOf(value));
        return out;
    }

    private static List<Object> values(String warehouseUrl, String yaml, String field) throws Exception {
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
            List<Object> out = new ArrayList<>();
            for (Map<String, Object> row : engine.execute(q).getRecords()) {
                out.add(row.get("t." + field));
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
        assertEquals(List.of("2024-08-01 00:00:00.0", "1999-12-01 00:00:00.0", "null"), column("ts_month"));
        assertEquals(List.of("2024-08-12 00:00:00.0", "1999-12-20 00:00:00.0", "null"), column("ts_week"));
        assertEquals(List.of("2024-08-17 13:00:00.0", "1999-12-26 23:00:00.0", "null"), column("ts_hour"));
    }

    /**
     * DuckDB's TIMESTAMP_MS, TIMESTAMP_NS (and TIMESTAMP_S) columns reach Calcite untyped, so they
     * cannot take time_bucket; every part must still come back as a timestamp, not a date.
     */
    @Test
    void untypedTimestampColumnsStayTimestampsForEveryPart() throws Exception {
        Map<String, List<String>> expected = Map.of(
                "year", List.of("2024-01-01T00:00", "1999-01-01T00:00"),
                "quarter", List.of("2024-07-01T00:00", "1999-10-01T00:00"),
                "month", List.of("2024-08-01T00:00", "1999-12-01T00:00"),
                "week", List.of("2024-08-12T00:00", "1999-12-20T00:00"),
                "day", List.of("2024-08-17T00:00", "1999-12-26T00:00"),
                "hour", List.of("2024-08-17T13:00", "1999-12-26T23:00"),
                "minute", List.of("2024-08-17T13:45", "1999-12-26T23:59"),
                "second", List.of("2024-08-17T13:45:30", "1999-12-26T23:59:59"));
        for (String column : List.of("ms", "ns")) {
            for (String part : PARTS) {
                String field = column + "_" + part;
                List<Object> got = values(url, MODEL, field);
                List<String> asTimestamps = new ArrayList<>();
                for (Object value : got.subList(0, 2)) asTimestamps.add(localDateTime(field, value));
                assertEquals(expected.get(part), asTimestamps, field);
                assertNull(got.get(2), field + " of NULL");
            }
        }
    }

    /** An operand that is an expression, not a column, truncates as a whole on every path. */
    @Test
    void expressionOperandsTruncateAsAWhole() throws Exception {
        assertEquals(List.of("2024-08-01 00:00:00.0", "1999-12-01 00:00:00.0", "null"), column("ts_plus_month"));
        assertEquals(List.of("2024-08-01T00:00", "1999-12-01T00:00"), timestamps("ms_plus_month"));
        assertEquals(List.of("2024-08-17T00:00", "1999-12-26T00:00"), timestamps("ns_minus_day"));
        // An operand ending in an interval literal must not merge with the unit (DAY TO HOUR).
        assertEquals(List.of("2024-08-19 13:00:00.0", "1999-12-28 23:00:00.0", "null"), column("ts_plus_days_hour"));
        assertEquals(List.of("2025-08-01 00:00:00.0", "2000-12-01 00:00:00.0", "null"), column("ts_plus_year_month"));
    }

    private static List<String> timestamps(String field) throws Exception {
        List<Object> got = values(url, MODEL, field);
        assertNull(got.get(2), field + " of NULL");
        List<String> out = new ArrayList<>();
        for (Object value : got.subList(0, 2)) out.add(localDateTime(field, value));
        return out;
    }

    private static String localDateTime(String field, Object value) {
        if (value instanceof java.sql.Timestamp ts) return ts.toLocalDateTime().toString();
        if (value instanceof LocalDateTime ldt) return ldt.toString();
        return fail(field + " is not a timestamp: "
                + (value == null ? "null" : value.getClass().getName()) + " " + value);
    }

    @Test
    void clockPartsOfADateStayDates() throws Exception {
        assertEquals(List.of("2024-06-16", "1999-12-26", "null"), column("d_hour"));
    }

    @Test
    void calendarPartsOfADate() throws Exception {
        assertEquals(List.of("2024-06-10", "1999-12-20", "null"), column("d_week"));
        assertEquals(List.of("2024-04-01", "1999-10-01", "null"), column("d_quarter"));
        assertEquals(List.of("2024-01-01", "1999-01-01", "null"), column("d_year"));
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
            // 20:30 + 1 hour is still 2024-03-31 in New York.
            assertEquals(
                    "2024-03-31T04:00:00Z", instant(column(tzUrl, "tz_plus_day").get(0)));
        }
    }

    private static String instant(String offsetDateTime) {
        return OffsetDateTime.parse(offsetDateTime).toInstant().toString();
    }
}
