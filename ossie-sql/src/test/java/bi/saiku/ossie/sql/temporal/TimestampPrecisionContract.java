/*
 *   Copyright 2026 Spicule Ltd
 *   Apache License, Version 2.0.
 */
package bi.saiku.ossie.sql.temporal;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import bi.saiku.ossie.OssieYamlReader;
import bi.saiku.ossie.sql.OssieEngine;
import bi.saiku.ossie.sql.OssieQuery;
import bi.saiku.ossie.sql.OssieResult;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.TestInstance;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * Times and timestamps that the warehouse stores with more than milliseconds read as Calcite holds
 * them, truncated to milliseconds, on every path: returned values, shelf filters, raw SQL
 * comparisons, GROUP BY, joins and comparisons Calcite evaluates itself all agree. A value taken
 * from a result filters back to its row. Casts to a narrower precision truncate as Calcite does,
 * and a literal with more than three fractional digits, which Calcite would truncate, is rejected,
 * whether typed, a character literal compared with or cast to a time or timestamp, or an interval.
 * Covered: shelf filters, raw SQL through {@link OssieEngine#executeSql}, {@link
 * OssieEngine#openConnection} and an {@code OssieSchemaFactory} connection, with documents of both
 * versions.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
public abstract class TimestampPrecisionContract {

    private static final String CURRENT_DOC =
            """
            version: 0.3.0.dev0
            name: Ts
            datasets:
            - name: ts_micros
              source: ts_micros
              primary_key: [id]
              fields:
              - {name: id, expression: {sql: "id"}}
              - {name: ts, expression: {sql: "ts"}}
              - {name: tm, expression: {sql: "tm"}}
            - name: ts_cast
              source: ts_cast
              primary_key: [id]
              fields:
              - {name: id, expression: {sql: "id"}}
              - {name: dh, expression: {sql: "DATEDIFF(hour, t1, t2)"}}
              - {name: dm, expression: {sql: "DATEDIFF(minute, t1, t2)"}}
              - {name: ds, expression: {sql: "DATEDIFF(second, t1, t2)"}}
              - {name: dd, expression: {sql: "DATEDIFF(day, t1, t2)"}}
            - name: ts_old
              source: ts_old
              primary_key: [id]
              fields:
              - {name: id, expression: {sql: "id"}}
            - name: ts_text
              source: ts_text
              primary_key: [id]
              fields:
              - {name: id, expression: {sql: "id"}}
            """;

    private static final String LEGACY_DOC =
            """
            version: 0.2.0.dev0
            semantic_model:
            - name: Ts
              datasets:
              - name: ts_micros
                source: ts_micros
                primary_key: [id]
                fields:
                - name: id
                  expression: {dialects: [{dialect: ANSI_SQL, expression: id}]}
                - name: ts
                  expression: {dialects: [{dialect: ANSI_SQL, expression: ts}]}
                - name: tm
                  expression: {dialects: [{dialect: ANSI_SQL, expression: tm}]}
              - name: ts_cast
                source: ts_cast
                primary_key: [id]
                fields:
                - name: id
                  expression: {dialects: [{dialect: ANSI_SQL, expression: id}]}
              - name: ts_old
                source: ts_old
                primary_key: [id]
                fields:
                - name: id
                  expression: {dialects: [{dialect: ANSI_SQL, expression: id}]}
              - name: ts_text
                source: ts_text
                primary_key: [id]
                fields:
                - name: id
                  expression: {dialects: [{dialect: ANSI_SQL, expression: id}]}
            """;

    /**
     * Days of {@code ts_old}, row id = index + 1: before the Gregorian calendar, inside the ten days
     * the change skipped, the first Gregorian day, and a modern day.
     */
    private static final List<String> HISTORIC_DAYS = List.of("0500-06-01", "1582-10-10", "1582-10-15", "2024-01-01");

    /**
     * Text columns of {@code ts_text}, row id = index + 1. Each fraction rounds and truncates to the
     * same value at every precision, so warehouses that round a text cast agree with Calcite here.
     * {@code tm} holds each time with {@code 456} appended (fewer digits are padded by the warehouse).
     */
    private static final List<String> TEXT_TIMESTAMPS = List.of(
            "2024-01-01 10:00:00.123", "2024-01-01 10:00:00", "2024-01-01 10:00:00.1", "2024-01-02 00:00:00.12");

    private static final List<String> TEXT_TIMES =
            List.of("10:00:00.123", "10:00:00.000", "10:00:00.100", "23:59:59.120");

    private static final List<String> TEXT_DATES = List.of("2024-01-01", "2024-01-02", "2023-12-31", "2024-01-03");

    @TempDir
    Path modelDir;

    protected abstract String jdbcUrl();

    protected String user() {
        return null;
    }

    protected String password() {
        return null;
    }

    /** The warehouse's type for a timestamp without time zone with microseconds. */
    protected String timestampType() {
        return "TIMESTAMP(6)";
    }

    /** The warehouse's type for a time of day with microseconds. */
    protected String timeType() {
        return "TIME(6)";
    }

    /**
     * The warehouse's other timestamp types that hold more than milliseconds: with a time zone,
     * or with nanoseconds.
     */
    protected List<String> otherTimestampTypes() {
        return List.of();
    }

    /**
     * Whether a cast of text to {@code TIMESTAMP(p)} or {@code TIME(p)} with {@code p < 3} drops the
     * extra digits on this warehouse. DuckDB ignores the precision of a text cast; that is tracked
     * with the other string-cast holes in #51, not here.
     */
    protected boolean textCastsHonourPrecision() {
        return true;
    }

    @BeforeAll
    void seed() throws SQLException {
        try (Connection c = DriverManager.getConnection(jdbcUrl(), user(), password());
                Statement st = c.createStatement()) {
            st.execute("DROP TABLE IF EXISTS ts_micros");
            st.execute("CREATE TABLE ts_micros (id INT, ts " + timestampType() + ", tm " + timeType() + ")");
            st.execute("INSERT INTO ts_micros VALUES (1, TIMESTAMP '2024-01-01 10:00:00.123456', TIME '10:00:00.5')");
            st.execute("INSERT INTO ts_micros VALUES (2, TIMESTAMP '2024-01-01 10:00:00.123457', TIME '23:59:59')");
            st.execute("INSERT INTO ts_micros VALUES (3, TIMESTAMP '2024-01-01 10:00:00.123', TIME '00:00:00')");
            st.execute("INSERT INTO ts_micros VALUES (4, TIMESTAMP '2024-01-01 10:00:00.1239', TIME '10:00:00.1236')");
            st.execute("INSERT INTO ts_micros VALUES (5, TIMESTAMP '2024-01-01 10:00:00.6', TIME '12:00:00')");
            st.execute("DROP TABLE IF EXISTS ts_cast");
            st.execute("CREATE TABLE ts_cast (id INT, t1 " + timestampType() + ", t2 " + timestampType() + ", tm "
                    + timeType() + ")");
            st.execute("INSERT INTO ts_cast VALUES (1, TIMESTAMP '2024-01-01 10:59:59.600',"
                    + " TIMESTAMP '2024-01-01 11:00:00.000', TIME '10:59:59.600')");
            st.execute("INSERT INTO ts_cast VALUES (2, TIMESTAMP '2024-01-01 10:00:00.600',"
                    + " TIMESTAMP '2024-01-01 10:00:01.200', TIME '10:00:00.600')");
            st.execute("INSERT INTO ts_cast VALUES (3, TIMESTAMP '2024-01-01 23:59:59.700',"
                    + " TIMESTAMP '2024-01-02 00:00:00.100', TIME '23:59:59.700')");
            st.execute("DROP TABLE IF EXISTS ts_text");
            st.execute("CREATE TABLE ts_text (id INT, s VARCHAR(40), st VARCHAR(20), sd VARCHAR(10), tm " + timeType()
                    + ")");
            for (int id = 1; id <= TEXT_TIMESTAMPS.size(); id++) {
                st.execute("INSERT INTO ts_text VALUES (" + id + ", '" + TEXT_TIMESTAMPS.get(id - 1) + "', '"
                        + TEXT_TIMES.get(id - 1) + "', '" + TEXT_DATES.get(id - 1) + "', TIME '"
                        + TEXT_TIMES.get(id - 1) + "456')");
            }
            st.execute("DROP TABLE IF EXISTS ts_old");
            st.execute("CREATE TABLE ts_old (id INT, ts " + timestampType() + ", d DATE)");
            for (int id = 1; id <= HISTORIC_DAYS.size(); id++) {
                String day = HISTORIC_DAYS.get(id - 1);
                st.execute(
                        "INSERT INTO ts_old VALUES (" + id + ", TIMESTAMP '" + day + " 12:00:00', DATE '" + day + "')");
            }
            for (int i = 0; i < otherTimestampTypes().size(); i++) {
                String table = "ts_other" + i;
                st.execute("DROP TABLE IF EXISTS " + table);
                st.execute("CREATE TABLE " + table + " (id INT, z "
                        + otherTimestampTypes().get(i) + ")");
                String[] values = {"00.123456", "00.123", "00.1239", "00.124", "59.9995"};
                for (int id = 1; id <= values.length; id++) {
                    st.execute(
                            "INSERT INTO " + table + " VALUES (" + id + ", '2024-01-01 10:00:" + values[id - 1] + "')");
                }
            }
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"0.3.0.dev0", "0.2.0.dev0"})
    void shelfFiltersCompareTheValuesQueriesReturn(String version) throws Exception {
        try (OssieEngine engine = engine(doc(version))) {
            assertEquals(List.of(1L, 2L, 3L, 4L), filtered(engine, "EQ", "2024-01-01 10:00:00.123"));
            assertEquals(List.of(5L), filtered(engine, "GT", "2024-01-01 10:00:00.123"));
            assertEquals(List.of(1L, 2L, 3L, 4L), filtered(engine, "LT", "2024-01-01 10:00:00.124"));
            assertEquals(List.of(), filtered(engine, "EQ", "2024-01-01 10:00:01"));
            assertEquals(List.of(1L, 2L, 3L, 4L), filtered(engine, "LT", "2024-01-01 10:00:00.6"));
            assertEquals(
                    List.of(1L, 2L, 3L, 4L, 5L),
                    filtered(engine, "ts", "IN", List.of("2024-01-01 10:00:00.123", "2024-01-01 10:00:00.6")));
            // MySQL matched no row for an IN list of TIME literals narrower than a TIME(6) column
            assertEquals(List.of(2L, 3L), filtered(engine, "tm", "IN", List.of("23:59:59", "00:00:00")));
            assertEquals(List.of(2L), filtered(engine, "tm", "EQ", List.of("23:59:59")));
            assertEquals(List.of(4L), filtered(engine, "tm", "EQ", List.of("10:00:00.123")));
            assertEquals(List.of(1L, 2L, 4L, 5L), filtered(engine, "tm", "GT", List.of("10:00:00")));
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"0.3.0.dev0", "0.2.0.dev0"})
    void aReturnedValueFiltersBackToItsRow(String version) throws Exception {
        try (OssieEngine engine = engine(doc(version))) {
            OssieResult rows = engine.execute(OssieQuery.builder()
                    .factDataset("ts_micros")
                    .rows("ts_micros", "id")
                    .rows("ts_micros", "ts")
                    .rows("ts_micros", "tm")
                    .sortByField("ts_micros", "id", "ASC")
                    .build());
            List<Object> first = new ArrayList<>(rows.getRecords().get(0).values());
            assertEquals("2024-01-01 10:00:00.123", text(first.get(1)));
            assertEquals(List.of(1L, 2L, 3L, 4L), filtered(engine, "EQ", text(first.get(1))));
            List<Object> fourth = new ArrayList<>(rows.getRecords().get(3).values());
            assertEquals("10:00:00.123", text(fourth.get(2)));
            assertEquals(List.of(4L), filtered(engine, "tm", "EQ", List.of(text(fourth.get(2)))));
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"0.3.0.dev0", "0.2.0.dev0"})
    void rawSqlSeesMillisecondsOnEveryPath(String version) throws Exception {
        String doc = doc(version);
        try (OssieEngine engine = engine(doc)) {
            checkRaw(sql -> rows(engine.executeSql(sql)), "executeSql");
            try (Connection c = engine.openConnection()) {
                checkRaw(sql -> rows(c, sql), "openConnection");
            }
        }
        try (Connection c = DriverManager.getConnection(factoryUrl(doc))) {
            checkRaw(sql -> rows(c, sql), "OssieSchemaFactory");
        }
    }

    /**
     * Avatica keeps a bound timestamp as epoch milliseconds, so a parameter with more than
     * milliseconds would be truncated; the connection Ossie hands out rejects it.
     */
    @ParameterizedTest
    @ValueSource(strings = {"0.3.0.dev0", "0.2.0.dev0"})
    void boundParametersCarryAtMostMilliseconds(String version) throws Exception {
        String byTs = "SELECT \"id\" FROM \"ts_micros\" WHERE \"ts\" = ? ORDER BY \"id\"";
        String byTm = "SELECT \"id\" FROM \"ts_micros\" WHERE \"tm\" = ? ORDER BY \"id\"";
        java.sql.Timestamp millis = java.sql.Timestamp.valueOf("2024-01-01 10:00:00.123");
        java.sql.Timestamp micros = java.sql.Timestamp.valueOf("2024-01-01 10:00:00.123456");
        try (OssieEngine engine = engine(doc(version));
                Connection c = engine.openConnection()) {
            try (java.sql.PreparedStatement ps = c.prepareStatement(byTs)) {
                ps.setTimestamp(1, millis);
                assertEquals(List.of(1L, 2L, 3L, 4L), ids(ps), "setTimestamp .123");
                ps.setObject(1, millis.toLocalDateTime());
                assertEquals(List.of(1L, 2L, 3L, 4L), ids(ps), "setObject LocalDateTime .123");
                assertRejected(() -> ps.setTimestamp(1, micros), "setTimestamp .123456");
                assertRejected(() -> ps.setTimestamp(1, micros, java.util.Calendar.getInstance()), "setTimestamp(cal)");
                assertRejected(() -> ps.setObject(1, micros), "setObject Timestamp");
                assertRejected(() -> ps.setObject(1, micros, java.sql.Types.TIMESTAMP), "setObject(type)");
                assertRejected(() -> ps.setObject(1, micros.toLocalDateTime()), "setObject LocalDateTime");
                ps.setString(1, "2024-01-01 10:00:00.123");
                assertEquals(List.of(1L, 2L, 3L, 4L), ids(ps), "setString .123");
                ps.setString(1, "2024-01-01 10:00:00.123456");
                assertQueryRejected(ps, "millisecond", "setString .123456");
                ps.setObject(1, java.time.OffsetDateTime.parse("2024-01-01T10:00:00.123Z"));
                assertQueryRejected(ps, "time zone", "setObject OffsetDateTime");
            }
            String narrowed = "SELECT \"id\" FROM \"ts_micros\""
                    + " WHERE CAST(\"ts\" AS TIMESTAMP(0)) = CAST(? AS TIMESTAMP(0)) ORDER BY \"id\"";
            try (java.sql.PreparedStatement ps = c.prepareStatement(narrowed)) {
                ps.setTimestamp(1, java.sql.Timestamp.valueOf("2024-01-01 10:00:00.600"));
                assertEquals(List.of(1L, 2L, 3L, 4L, 5L), ids(ps), "CAST(? AS TIMESTAMP(0)) truncates");
            }
            String after = "SELECT \"id\" FROM \"ts_micros\" WHERE \"ts\" > ? ORDER BY \"id\"";
            try (java.sql.PreparedStatement ps = c.prepareStatement(after)) {
                ps.setTimestamp(1, millis);
                assertEquals(List.of(5L), ids(ps), "ts > .123");
            }
            String onDay = "SELECT \"id\" FROM \"ts_micros\" WHERE CAST(\"ts\" AS DATE) = ? ORDER BY \"id\"";
            try (java.sql.PreparedStatement ps = c.prepareStatement(onDay)) {
                ps.setDate(1, java.sql.Date.valueOf("2024-01-01"));
                assertEquals(List.of(1L, 2L, 3L, 4L, 5L), ids(ps), "setDate");
                ps.setObject(1, java.time.LocalDate.parse("2024-01-02"));
                assertEquals(List.of(), ids(ps), "setObject LocalDate");
            }
            try (java.sql.PreparedStatement ps = c.prepareStatement(byTm)) {
                ps.setTime(1, java.sql.Time.valueOf("23:59:59"));
                assertEquals(List.of(2L), ids(ps), "setTime 23:59:59");
                ps.setObject(1, java.time.LocalTime.parse("10:00:00.123"));
                assertEquals(List.of(4L), ids(ps), "setObject LocalTime .123");
                assertRejected(() -> ps.setObject(1, java.time.LocalTime.parse("10:00:00.1236")), "LocalTime .1236");
            }
        }
    }

    /**
     * A text column cast to DATE, TIME(p) or TIMESTAMP(p) and compared ({@code =}, {@code <},
     * {@code BETWEEN}, {@code IN}) keeps its CAST on the warehouse. Without it MySQL compares the
     * text with a TIME as text and H2 and MySQL compare it with a TIMESTAMP as text, so
     * {@code '10:00:00.1'} did not equal {@code TIME '10:00:00.1'}.
     */
    @ParameterizedTest
    @ValueSource(strings = {"0.3.0.dev0", "0.2.0.dev0"})
    void textCastToDatetimeIsComparedAsDatetime(String version) throws Exception {
        List<String[]> cases = new ArrayList<>();
        for (int p = textCastsHonourPrecision() ? 0 : 3; p <= 3; p++) {
            addTextCastCases(cases, "TIMESTAMP(" + p + ")", "TIMESTAMP", "s", textValues(TEXT_TIMESTAMPS, p, true));
            addTextCastCases(cases, "TIME(" + p + ")", "TIME", "st", textValues(TEXT_TIMES, p, false));
        }
        if (textCastsHonourPrecision()) {
            addTextCastCases(cases, "TIMESTAMP", "TIMESTAMP", "s", textValues(TEXT_TIMESTAMPS, 0, true));
            addTextCastCases(cases, "TIME", "TIME", "st", textValues(TEXT_TIMES, 0, false));
        }
        addTextCastCases(cases, "DATE", "DATE", "sd", TEXT_DATES);
        cases.add(new String[] {"CAST(\"st\" AS TIME(3)) = CAST(\"tm\" AS TIME(3))", "[1, 2, 3, 4]"});
        cases.add(new String[] {"CAST(\"st\" AS TIME(3)) = \"tm\"", "[1, 2, 3, 4]"});
        cases.add(new String[] {"CAST(\"tm\" AS TIME(3)) IN (TIME '10:00:00.123', TIME '10:00:00.000')", "[1, 2]"});
        cases.add(new String[] {"CAST(\"tm\" AS TIME(0)) IN (TIME '10:00:00', TIME '23:59:59')", "[1, 2, 3, 4]"});
        cases.add(new String[] {"CAST(\"st\" AS TIME(3)) NOT IN (TIME '10:00:00.123', TIME '10:00:00.000')", "[3, 4]"});
        try (OssieEngine engine = engine(doc(version));
                Connection factory = DriverManager.getConnection(factoryUrl(doc(version)))) {
            List<org.junit.jupiter.api.function.Executable> checks = new ArrayList<>();
            for (String[] c : cases) {
                String sql = "SELECT \"id\" FROM \"ts_text\" WHERE " + c[0] + " ORDER BY \"id\"";
                checks.add(() -> assertEquals(c[1], ids(engine.executeSql(sql)).toString(), "executeSql " + c[0]));
                checks.add(() -> {
                    try (java.sql.PreparedStatement ps = factory.prepareStatement(sql)) {
                        assertEquals(c[1], ids(ps).toString(), "factory " + c[0]);
                    }
                });
            }
            org.junit.jupiter.api.Assertions.assertAll(checks);
        }
    }

    /**
     * {@code [condition, expected ids]} for {@code CAST(column AS type)} compared with literals of
     * the values of rows 1 and 2; {@code values} are the column's values as {@code type}, in text.
     */
    private static void addTextCastCases(
            List<String[]> cases, String type, String literal, String column, List<String> values) {
        String cast = "CAST(\"" + column + "\" AS " + type + ")";
        String a = values.get(0);
        String b = values.get(1);
        String lo = a.compareTo(b) <= 0 ? a : b;
        String hi = a.compareTo(b) <= 0 ? b : a;
        List<Long> eq = new ArrayList<>();
        List<Long> lt = new ArrayList<>();
        List<Long> between = new ArrayList<>();
        List<Long> in = new ArrayList<>();
        for (int i = 0; i < values.size(); i++) {
            String v = values.get(i);
            long id = i + 1;
            if (v.equals(a)) eq.add(id);
            if (v.compareTo(a) < 0) lt.add(id);
            if (v.compareTo(lo) >= 0 && v.compareTo(hi) <= 0) between.add(id);
            if (v.equals(a) || v.equals(b)) in.add(id);
        }
        cases.add(new String[] {cast + " = " + literal + " '" + a + "'", eq.toString()});
        cases.add(new String[] {cast + " < " + literal + " '" + a + "'", lt.toString()});
        cases.add(new String[] {
            cast + " BETWEEN " + literal + " '" + lo + "' AND " + literal + " '" + hi + "'", between.toString()
        });
        cases.add(
                new String[] {cast + " IN (" + literal + " '" + a + "', " + literal + " '" + b + "')", in.toString()});
    }

    /**
     * {@code texts} as Calcite reads them cast to TIMESTAMP(p) or TIME(p): truncated to {@code p}
     * fractional digits, written with exactly {@code p} (so text order is time order).
     */
    private static List<String> textValues(List<String> texts, int p, boolean timestamp) {
        List<String> values = new ArrayList<>();
        for (String text : texts) {
            java.time.LocalDateTime t = timestamp
                    ? java.time.LocalDateTime.parse(text.replace(' ', 'T'))
                    : java.time.LocalTime.parse(text).atDate(java.time.LocalDate.EPOCH);
            String pattern = (timestamp ? "uuuu-MM-dd " : "") + "HH:mm:ss" + (p == 0 ? "" : "." + "S".repeat(p));
            values.add(java.time.format.DateTimeFormatter.ofPattern(pattern).format(t));
        }
        return values;
    }

    /**
     * {@code CAST(x AS TIMESTAMP(3))} and {@code CAST(x AS TIME(3))} keep milliseconds on the
     * warehouse, for a column with more digits and for text; a cast without the precision drops them
     * (MySQL's {@code DATETIME} is whole seconds).
     */
    @ParameterizedTest
    @ValueSource(strings = {"0.3.0.dev0", "0.2.0.dev0"})
    void millisecondCastsKeepMilliseconds(String version) throws Exception {
        String[][] cases = {
            {"CAST(\"ts\" AS TIMESTAMP(3)) = TIMESTAMP '2024-01-01 10:00:00.123'", "[1, 2, 3, 4]"},
            {"CAST(\"tm\" AS TIME(3)) = TIME '10:00:00.123'", "[4]"},
            {
                "\"id\" = 3 AND CAST(CAST(\"ts\" AS VARCHAR(30)) AS TIMESTAMP(3)) = TIMESTAMP '2024-01-01 10:00:00.123'",
                "[3]"
            },
            {
                "\"id\" = 3 AND CAST('2024-01-01 10:00:00.' || CAST(\"id\" + 120 AS VARCHAR(3)) AS TIMESTAMP(3))"
                        + " = TIMESTAMP '2024-01-01 10:00:00.123'",
                "[3]"
            },
        };
        String values = "SELECT CAST(\"ts\" AS TIMESTAMP(3)), CAST(\"tm\" AS TIME(3)),"
                + " CAST(CAST(\"ts\" AS VARCHAR(30)) AS TIMESTAMP(3)),"
                + " CAST('2024-01-01 10:00:00.' || CAST(\"id\" + 120 AS VARCHAR(3)) AS TIMESTAMP(3)),"
                + " CAST('10:00:00.' || CAST(\"id\" + 120 AS VARCHAR(3)) AS TIME(3))"
                + " FROM \"ts_micros\" WHERE \"id\" IN (3, 4) ORDER BY \"id\"";
        List<List<String>> expected = List.of(
                List.of(
                        "2024-01-01 10:00:00.123",
                        "00:00:00",
                        "2024-01-01 10:00:00.123",
                        "2024-01-01 10:00:00.123",
                        "10:00:00.123"),
                List.of(
                        "2024-01-01 10:00:00.123",
                        "10:00:00.123",
                        "2024-01-01 10:00:00.123",
                        "2024-01-01 10:00:00.124",
                        "10:00:00.124"));
        try (OssieEngine engine = engine(doc(version));
                Connection factory = DriverManager.getConnection(factoryUrl(doc(version)))) {
            for (String[] c : cases) {
                String sql = "SELECT \"id\" FROM \"ts_micros\" WHERE " + c[0] + " ORDER BY \"id\"";
                assertEquals(c[1], ids(engine.executeSql(sql)).toString(), "executeSql " + c[0]);
                try (java.sql.PreparedStatement ps = factory.prepareStatement(sql)) {
                    assertEquals(c[1], ids(ps).toString(), "factory " + c[0]);
                }
            }
            assertEquals(expected, rows(engine.executeSql(values)), "executeSql " + values);
            assertEquals(expected, rows(factory, values), "factory " + values);
        }
    }

    /**
     * Dates and timestamps before the Gregorian calendar (15 October 1582), and in the ten days it
     * skipped, bind as the proleptic Gregorian values every warehouse stores, on the engine and the
     * factory path; a year with more than four digits, which no warehouse reads back, is rejected.
     */
    @ParameterizedTest
    @ValueSource(strings = {"0.3.0.dev0", "0.2.0.dev0"})
    void historicDatesBindExactly(String version) throws Exception {
        String byTs = "SELECT \"id\" FROM \"ts_old\" WHERE \"ts\" = ? ORDER BY \"id\"";
        String byD = "SELECT \"id\" FROM \"ts_old\" WHERE \"d\" = ? ORDER BY \"id\"";
        try (OssieEngine engine = engine(doc(version));
                Connection c = engine.openConnection();
                Connection factory = DriverManager.getConnection(factoryUrl(doc(version)))) {
            for (Connection connection : List.of(c, factory)) {
                String path = connection == c ? "engine " : "factory ";
                try (java.sql.PreparedStatement ts = connection.prepareStatement(byTs);
                        java.sql.PreparedStatement d = connection.prepareStatement(byD)) {
                    for (int id = 1; id <= HISTORIC_DAYS.size(); id++) {
                        String day = HISTORIC_DAYS.get(id - 1);
                        ts.setObject(1, java.time.LocalDateTime.parse(day + "T12:00:00"));
                        assertEquals(List.of((long) id), ids(ts), path + "LocalDateTime " + day);
                        ts.setString(1, day + " 12:00:00");
                        assertEquals(List.of((long) id), ids(ts), path + "setString " + day);
                        d.setObject(1, java.time.LocalDate.parse(day));
                        assertEquals(List.of((long) id), ids(d), path + "LocalDate " + day);
                        d.setString(1, day);
                        assertEquals(List.of((long) id), ids(d), path + "setString date " + day);
                    }
                    // java.sql values are Julian before 1582: valueOf reads its text the same way
                    ts.setTimestamp(1, java.sql.Timestamp.valueOf("0500-06-01 12:00:00"));
                    assertEquals(List.of(1L), ids(ts), path + "Timestamp.valueOf 0500-06-01");
                    d.setDate(1, java.sql.Date.valueOf("0500-06-01"));
                    assertEquals(List.of(1L), ids(d), path + "Date.valueOf 0500-06-01");
                    ts.setObject(1, java.time.LocalDateTime.parse("+10000-01-01T00:00:00"));
                    assertQueryRejected(ts, "year", path + "LocalDateTime +10000");
                    d.setObject(1, java.time.LocalDate.parse("+10000-01-01"));
                    assertQueryRejected(d, "year", path + "LocalDate +10000");
                }
            }
        }
    }

    /**
     * On a {@code jdbc:calcite:model} connection, text and {@code java.time} values with more than
     * milliseconds, and values with a time zone, are rejected at the warehouse statement.
     */
    @ParameterizedTest
    @ValueSource(strings = {"0.3.0.dev0", "0.2.0.dev0"})
    void factoryConnectionsRejectTextAndZonedBinds(String version) throws Exception {
        try (Connection factory = DriverManager.getConnection(factoryUrl(doc(version)));
                java.sql.PreparedStatement ps =
                        factory.prepareStatement("SELECT \"id\" FROM \"ts_micros\" WHERE \"ts\" = ? ORDER BY \"id\"")) {
            ps.setObject(1, java.time.LocalDateTime.parse("2024-01-01T10:00:00.123"));
            assertEquals(List.of(1L, 2L, 3L, 4L), ids(ps), "factory setObject LocalDateTime .123");
            ps.setString(1, "2024-01-01 10:00:00.123");
            assertEquals(List.of(1L, 2L, 3L, 4L), ids(ps), "factory setString .123");
            ps.setObject(1, java.time.LocalDateTime.parse("2024-01-01T10:00:00.123456"));
            assertQueryRejected(ps, "millisecond", "factory setObject LocalDateTime .123456");
            ps.setString(1, "2024-01-01 10:00:00.1234");
            assertQueryRejected(ps, "millisecond", "factory setString .1234");
            ps.setObject(1, java.time.OffsetDateTime.parse("2024-01-01T10:00:00.123Z"));
            assertQueryRejected(ps, "time zone", "factory setObject OffsetDateTime");
        }
    }

    /**
     * Timestamp types with a time zone or nanoseconds, which Calcite does not type as TIMESTAMP,
     * are also read at milliseconds.
     */
    @ParameterizedTest
    @ValueSource(strings = {"0.3.0.dev0", "0.2.0.dev0"})
    void otherTimestampTypesAreReadAtMilliseconds(String version) throws Exception {
        for (int i = 0; i < otherTimestampTypes().size(); i++) {
            String table = "ts_other" + i;
            String label = otherTimestampTypes().get(i);
            try (OssieEngine engine = engine(otherDoc(version, table))) {
                String select = "SELECT \"id\" FROM \"" + table + "\" WHERE ";
                assertEquals(
                        ids(1, 2, 3),
                        rows(engine.executeSql(select + "\"z\" = TIMESTAMP '2024-01-01 10:00:00.123' ORDER BY \"id\"")),
                        label);
                assertEquals(
                        ids(3), rows(engine.executeSql("SELECT COUNT(DISTINCT \"z\") FROM \"" + table + "\"")), label);
                // 59, or an error where the warehouse can't cast the type (DuckDB TIMESTAMPTZ); never 0.
                String castSql = "SELECT EXTRACT(SECOND FROM CAST(\"z\" AS TIMESTAMP(0))) FROM \"" + table
                        + "\" WHERE \"id\" = 5";
                List<List<String>> seconds;
                try {
                    seconds = rows(engine.executeSql(castSql));
                } catch (Exception e) {
                    seconds = ids(59);
                }
                assertEquals(ids(59), seconds, label + ": CAST(z AS TIMESTAMP(0)) truncates");
                Exception e = assertThrows(
                        Exception.class,
                        () -> engine.executeSql(select + "\"z\" = '2024-01-01 10:00:00.123456'"),
                        label);
                assertTrue(rootMessage(e).contains("millisecond"), label + ": " + rootMessage(e));
                try (Connection c = engine.openConnection();
                        java.sql.PreparedStatement ps = c.prepareStatement(select + "\"z\" = ? ORDER BY \"id\"")) {
                    ps.setString(1, "2024-01-01 10:00:00.123456");
                    assertQueryRejected(ps, "millisecond", label + ": setString .123456");
                    ps.setString(1, "2024-01-01 10:00:00.123");
                    List<Long> matched;
                    try {
                        matched = ids(ps);
                    } catch (SQLException ex) {
                        matched = List.of(1L, 2L, 3L); // an error is allowed, another answer is not
                    }
                    assertEquals(List.of(1L, 2L, 3L), matched, label + ": setString .123");
                }
            }
        }
    }

    private static String otherDoc(String version, String table) {
        if (version.equals("0.3.0.dev0")) {
            return "version: 0.3.0.dev0\nname: Ts\ndatasets:\n- name: " + table + "\n  source: " + table
                    + "\n  primary_key: [id]\n  fields:\n  - {name: id, expression: {sql: \"id\"}}\n";
        }
        return "version: 0.2.0.dev0\nsemantic_model:\n- name: Ts\n  datasets:\n  - name: " + table + "\n    source: "
                + table + "\n    primary_key: [id]\n    fields:\n    - name: id\n      expression: {dialects:"
                + " [{dialect: ANSI_SQL, expression: id}]}\n";
    }

    /** Executing {@code ps} fails with a message (anywhere in its causes) containing {@code text}. */
    static void assertQueryRejected(java.sql.PreparedStatement ps, String text, String label) {
        SQLException e = assertThrows(SQLException.class, () -> ids(ps), label);
        assertTrue(rootMessage(e).contains(text), label + ": " + rootMessage(e));
    }

    private interface Bind {
        void run() throws SQLException;
    }

    private static void assertRejected(Bind bind, String label) {
        SQLException e = assertThrows(SQLException.class, bind::run, label);
        assertTrue(e.getMessage().contains("millisecond"), label + ": " + e.getMessage());
    }

    static List<Long> ids(java.sql.PreparedStatement ps) throws SQLException {
        List<Long> ids = new ArrayList<>();
        try (ResultSet rs = ps.executeQuery()) {
            while (rs.next()) ids.add(rs.getLong(1));
        }
        return ids;
    }

    @ParameterizedTest
    @ValueSource(strings = {"0.3.0.dev0", "0.2.0.dev0"})
    void narrowingCastsTruncateAsCalciteDoes(String version) throws Exception {
        try (OssieEngine engine = engine(doc(version))) {
            String order = " FROM \"ts_cast\" ORDER BY \"id\"";
            assertEquals(
                    List.of(List.of("1", "10", "59"), List.of("2", "10", "0"), List.of("3", "23", "59")),
                    rows(engine.executeSql("SELECT \"id\", EXTRACT(HOUR FROM CAST(\"t1\" AS TIMESTAMP)),"
                            + " EXTRACT(SECOND FROM CAST(\"t1\" AS TIMESTAMP))" + order)));
            assertEquals(
                    List.of(List.of("1", "59", "59"), List.of("2", "0", "0"), List.of("3", "59", "59")),
                    rows(engine.executeSql("SELECT \"id\", EXTRACT(SECOND FROM CAST(\"tm\" AS TIME)),"
                            + " EXTRACT(SECOND FROM CAST(\"t1\" AS TIME))" + order)));
            assertEquals(
                    List.of(
                            List.of("1", "2024-01-01 10:59:59"),
                            List.of("2", "2024-01-01 10:00:00"),
                            List.of("3", "2024-01-01 23:59:59")),
                    rows(engine.executeSql("SELECT \"id\", CAST(\"t1\" AS TIMESTAMP)" + order)));
        }
    }

    @org.junit.jupiter.api.Test
    void dateDiffCountsBoundariesOfTheTruncatedClock() throws Exception {
        try (OssieEngine engine = engine(CURRENT_DOC)) {
            OssieResult result = engine.execute(OssieQuery.builder()
                    .factDataset("ts_cast")
                    .rows("ts_cast", "id")
                    .rows("ts_cast", "dh")
                    .rows("ts_cast", "dm")
                    .rows("ts_cast", "ds")
                    .rows("ts_cast", "dd")
                    .sortByField("ts_cast", "id", "ASC")
                    .build());
            assertEquals(
                    List.of(
                            List.of("1", "1", "1", "1", "0"),
                            List.of("2", "0", "0", "1", "0"),
                            List.of("3", "1", "1", "1", "1")),
                    rows(result));
        }
    }

    private interface Query {
        List<List<String>> run(String sql) throws Exception;
    }

    private static void checkRaw(Query q, String path) throws Exception {
        String select = "SELECT \"id\" FROM \"ts_micros\" WHERE ";
        String order = " ORDER BY \"id\"";
        assertEquals(ids(1, 2, 3, 4), q.run(select + "\"ts\" = TIMESTAMP '2024-01-01 10:00:00.123'" + order), path);
        assertEquals(ids(5), q.run(select + "\"ts\" > TIMESTAMP '2024-01-01 10:00:00.123'" + order), path);
        assertEquals(ids(1, 2, 3, 4), q.run(select + "\"ts\" < TIMESTAMP '2024-01-01 10:00:00.124'" + order), path);
        assertEquals(ids(), q.run(select + "\"ts\" = TIMESTAMP '2024-01-01 10:00:00.124'" + order), path);
        assertEquals(ids(1, 2, 3, 4), q.run(select + "\"ts\" = '2024-01-01 10:00:00.123'" + order), path);
        assertEquals(ids(4), q.run(select + "\"tm\" = TIME '10:00:00.123'" + order), path);
        assertEquals(ids(2), q.run("SELECT COUNT(DISTINCT \"ts\") FROM \"ts_micros\""), path);
        assertEquals(
                List.of(List.of("2024-01-01 10:00:00.123", "4"), List.of("2024-01-01 10:00:00.6", "1")),
                q.run("SELECT \"ts\", COUNT(*) FROM \"ts_micros\" GROUP BY \"ts\" ORDER BY 1"),
                path);
        assertEquals(
                ids(17),
                q.run("SELECT COUNT(*) FROM \"ts_micros\" a JOIN \"ts_micros\" b ON a.\"ts\" = b.\"ts\""),
                path);
        assertEquals(
                ids(1, 2),
                q.run("SELECT \"id\" FROM (SELECT \"id\", \"ts\", MAX(\"ts\") OVER () AS m FROM"
                        + " (SELECT * FROM \"ts_micros\" WHERE \"id\" < 3) s) w WHERE \"ts\" = m ORDER BY \"id\""),
                path);
        for (String rejected : List.of(
                select + "\"ts\" = TIMESTAMP '2024-01-01 10:00:00.123456'",
                select + "\"ts\" = '2024-01-01 10:00:00.123456'",
                select + "\"ts\" IN ('2024-01-01 10:00:00.123456', '2024-01-01 10:00:00.6')",
                select + "\"tm\" = '10:00:00.1236'",
                "SELECT CAST('2024-01-01 10:00:00.123456' AS TIMESTAMP(6)) FROM \"ts_micros\"",
                "SELECT \"ts\" + INTERVAL '0.123456' SECOND FROM \"ts_micros\"")) {
            Exception e = assertThrows(Exception.class, () -> q.run(rejected), path + ": " + rejected);
            assertTrue(rootMessage(e).contains("millisecond"), path + ": " + rejected + ": " + rootMessage(e));
        }
    }

    private static List<List<String>> ids(long... ids) {
        List<List<String>> rows = new ArrayList<>();
        for (long id : ids) rows.add(List.of(String.valueOf(id)));
        return rows;
    }

    /** A value as text: times and timestamps as {@code [yyyy-MM-dd ]HH:mm:ss[.fff]}, numbers without scale. */
    private static String text(Object value) {
        if (value instanceof java.sql.Timestamp t) return text(t.toLocalDateTime());
        if (value instanceof java.time.LocalDateTime t) return text(t.toLocalDate()) + " " + text(t.toLocalTime());
        if (value instanceof java.sql.Time t) {
            return text(t.toLocalTime().withNano((int) Math.floorMod(t.getTime(), 1000L) * 1_000_000));
        }
        if (value instanceof java.time.LocalTime t) {
            String fraction =
                    t.getNano() == 0 ? "" : String.format(".%09d", t.getNano()).replaceAll("0+$", "");
            return String.format("%02d:%02d:%02d", t.getHour(), t.getMinute(), t.getSecond()) + fraction;
        }
        if (value instanceof java.math.BigDecimal d)
            return d.stripTrailingZeros().toPlainString();
        return String.valueOf(value);
    }

    private static String rootMessage(Throwable t) {
        StringBuilder all = new StringBuilder();
        for (Throwable x = t; x != null; x = x.getCause())
            all.append(x.getMessage()).append(" | ");
        return all.toString();
    }

    private static List<Long> filtered(OssieEngine engine, String op, String value) throws Exception {
        return filtered(engine, "ts", op, List.of(value));
    }

    private static List<Long> filtered(OssieEngine engine, String field, String op, List<String> values)
            throws Exception {
        OssieQuery.Builder query = OssieQuery.builder().factDataset("ts_micros").rows("ts_micros", "id");
        query = values.size() == 1
                ? query.filter("ts_micros", field, op, values.get(0))
                : query.filter("ts_micros", field, op, values);
        return ids(engine.execute(query.sortByField("ts_micros", "id", "ASC").build()));
    }

    private static String doc(String version) {
        return version.equals("0.3.0.dev0") ? CURRENT_DOC : LEGACY_DOC;
    }

    private OssieEngine engine(String doc) throws Exception {
        return OssieEngine.builder()
                .semanticModelYaml(doc)
                .jdbcUrl(jdbcUrl())
                .credentials(user(), password())
                .build();
    }

    private String factoryUrl(String doc) throws Exception {
        Path yaml = Files.writeString(Files.createTempFile(modelDir, "ts-", ".yaml"), doc);
        String credentials =
                user() == null ? "" : ",\"jdbcUser\":\"" + user() + "\",\"jdbcPassword\":\"" + password() + "\"";
        String model = "{\"version\":\"1.0\",\"defaultSchema\":\"Ts\",\"schemas\":[{\"name\":\"Ts\","
                + "\"type\":\"custom\",\"factory\":\"bi.saiku.ossie.sql.internal.OssieSchemaFactory\","
                + "\"operand\":{\"ossieYaml\":\"" + yaml + "\",\"jdbcUrl\":\"" + jdbcUrl() + "\"" + credentials
                + "}}]}";
        Path json = Files.writeString(Files.createTempFile(modelDir, "ts-", ".json"), model);
        String typeSystem =
                "0.3.0.dev0".equals(new OssieYamlReader().readString(doc).getVersion())
                        ? ";typeSystem=bi.saiku.ossie.sql.internal.OssieTypeSystem#INSTANCE"
                        : "";
        return "jdbc:calcite:model=" + json + ";caseSensitive=false" + typeSystem;
    }

    private static List<List<String>> rows(Connection c, String sql) throws SQLException {
        try (Statement st = c.createStatement();
                ResultSet rs = st.executeQuery(sql)) {
            List<List<String>> rows = new ArrayList<>();
            int n = rs.getMetaData().getColumnCount();
            while (rs.next()) {
                List<String> row = new ArrayList<>();
                for (int i = 1; i <= n; i++) row.add(text(rs.getObject(i)));
                rows.add(row);
            }
            return rows;
        }
    }

    private static List<List<String>> rows(OssieResult result) {
        List<List<String>> rows = new ArrayList<>();
        for (Map<String, Object> r : result.getRecords()) {
            List<String> row = new ArrayList<>();
            for (Object v : r.values()) row.add(text(v));
            rows.add(row);
        }
        return rows;
    }

    private static List<Long> ids(OssieResult result) {
        List<Long> ids = new ArrayList<>();
        for (Map<String, Object> r : result.getRecords())
            ids.add(((Number) r.values().iterator().next()).longValue());
        return ids;
    }
}
