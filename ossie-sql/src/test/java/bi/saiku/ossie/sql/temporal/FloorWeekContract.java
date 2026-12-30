/*
 *   Copyright 2026 Spicule Ltd
 *   Apache License, Version 2.0.
 */
package bi.saiku.ossie.sql.temporal;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import bi.saiku.ossie.sql.OssieEngine;
import bi.saiku.ossie.sql.OssieQuery;
import bi.saiku.ossie.sql.OssieResult;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * Calcite's {@code FLOOR(d TO WEEK)} starts weeks on Sunday ({@code FLOOR(DATE '2024-01-31' TO
 * WEEK)} is 2024-01-28), and so must the pushed-down form on every warehouse; the warehouses' own
 * week truncations start on Monday. OSSIE_SQL_2026's {@code DATE_TRUNC('week', d)} starts weeks on
 * Monday (core-spec/expression_language.md, "Date Truncation") and stays so.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
public abstract class FloorWeekContract {

    /** {@code wk.d} by id: a Sunday, Monday, Wednesday, Saturday, a Monday 1 January, a Sunday 1 January. */
    private static final List<String> DATES =
            List.of("2024-01-28", "2024-01-29", "2024-01-31", "2024-02-03", "2024-01-01", "2023-01-01");

    /** The Sunday each date's week starts on. */
    private static final List<String> SUNDAYS =
            List.of("2024-01-28", "2024-01-28", "2024-01-28", "2024-01-28", "2023-12-31", "2023-01-01");

    /** The Monday each date's week starts on. */
    private static final List<String> MONDAYS =
            List.of("2024-01-22", "2024-01-29", "2024-01-29", "2024-01-29", "2024-01-01", "2022-12-26");

    private static final String CURRENT_DOC =
            """
            version: 0.3.0.dev0
            name: Weeks
            datasets:
            - name: wk
              source: wk
              primary_key: [id]
              fields:
              - {name: id, expression: {sql: "id"}}
              - {name: d_week, expression: {sql: "DATE_TRUNC('week', d)"}}
              - {name: ts_week, expression: {sql: "DATE_TRUNC('week', ts)"}}
            """;

    private static final String LEGACY_DOC =
            """
            version: 0.2.0.dev0
            semantic_model:
            - name: Weeks
              datasets:
              - name: wk
                source: wk
                primary_key: [id]
                fields:
                - name: id
                  expression: {dialects: [{dialect: ANSI_SQL, expression: id}]}
            """;

    protected abstract String jdbcUrl();

    protected String user() {
        return null;
    }

    protected String password() {
        return null;
    }

    /** The warehouse's type for a timestamp without time zone. */
    protected String timestampType() {
        return "TIMESTAMP";
    }

    /**
     * Whether a legacy document's raw {@code FLOOR(x TO WEEK)} is pushed down; on H2, Calcite's
     * stock dialect writes {@code FLOOR(x TO WEEK)}, which H2 rejects.
     */
    protected boolean legacyFloorPushesDown() {
        return true;
    }

    @BeforeAll
    void seed() throws SQLException {
        try (Connection c = DriverManager.getConnection(jdbcUrl(), user(), password());
                Statement st = c.createStatement()) {
            st.execute("DROP TABLE IF EXISTS wk");
            st.execute("CREATE TABLE wk (id INT, d DATE, ts " + timestampType() + ")");
            for (int i = 0; i < DATES.size(); i++) {
                st.execute("INSERT INTO wk VALUES (" + (i + 1) + ", DATE '" + DATES.get(i) + "', TIMESTAMP '"
                        + DATES.get(i) + " 10:30:00')");
            }
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"0.3.0.dev0", "0.2.0.dev0"})
    void rawFloorToWeekStartsOnSundayAsCalciteDoes(String version) throws Exception {
        try (OssieEngine engine = engine(version)) {
            assertEquals(
                    List.of(List.of("2024-01-28", "2024-02-04", "2024-01-28")),
                    rows(engine.executeSql("SELECT FLOOR(DATE '2024-01-31' TO WEEK), CEIL(DATE '2024-01-31' TO WEEK),"
                            + " CAST(FLOOR(TIMESTAMP '2024-01-31 10:30:00' TO WEEK) AS DATE) FROM (VALUES (1))")),
                    "Calcite's own value");
            String dates = "SELECT \"id\", FLOOR(\"d\" TO WEEK) FROM \"wk\" ORDER BY \"id\"";
            String timestamps = "SELECT \"id\", FLOOR(\"ts\" TO WEEK) FROM \"wk\" ORDER BY \"id\"";
            // Sorted here: on MySQL an ORDER BY over a grouped expression fails under only_full_group_by.
            String grouped = "SELECT FLOOR(\"d\" TO WEEK), COUNT(*) FROM \"wk\" GROUP BY FLOOR(\"d\" TO WEEK)";
            if (version.startsWith("0.2") && !legacyFloorPushesDown()) {
                assertThrows(Exception.class, () -> engine.executeSql(dates));
                return;
            }
            assertEquals(byId(SUNDAYS, ""), rows(engine.executeSql(dates)), dates);
            assertEquals(byId(SUNDAYS, "T00:00"), rows(engine.executeSql(timestamps)), timestamps);
            assertEquals(
                    List.of(List.of("2023-01-01", "1"), List.of("2023-12-31", "1"), List.of("2024-01-28", "4")),
                    sorted(rows(engine.executeSql(grouped))),
                    grouped);
        }
    }

    @Test
    void dateTruncWeekStartsOnMonday() throws Exception {
        try (OssieEngine engine = engine("0.3.0.dev0")) {
            OssieResult result = engine.execute(OssieQuery.builder()
                    .factDataset("wk")
                    .rows("wk", "id")
                    .rows("wk", "d_week")
                    .rows("wk", "ts_week")
                    .sortByField("wk", "id", "ASC")
                    .build());
            List<List<String>> expected = new ArrayList<>();
            for (int i = 0; i < MONDAYS.size(); i++) {
                expected.add(List.of(String.valueOf(i + 1), MONDAYS.get(i), MONDAYS.get(i) + "T00:00"));
            }
            assertEquals(expected, rows(result));
        }
    }

    private static List<List<String>> sorted(List<List<String>> rows) {
        List<List<String>> sorted = new ArrayList<>(rows);
        sorted.sort((x, y) -> x.get(0).compareTo(y.get(0)));
        return sorted;
    }

    private static List<List<String>> byId(List<String> values, String suffix) {
        List<List<String>> rows = new ArrayList<>();
        for (int i = 0; i < values.size(); i++) rows.add(List.of(String.valueOf(i + 1), values.get(i) + suffix));
        return rows;
    }

    private OssieEngine engine(String version) throws Exception {
        return OssieEngine.builder()
                .semanticModelYaml(version.startsWith("0.3") ? CURRENT_DOC : LEGACY_DOC)
                .jdbcUrl(jdbcUrl())
                .credentials(user(), password())
                .build();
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

    /** Dates as {@code yyyy-MM-dd}, timestamps as {@code yyyy-MM-ddTHH:mm}, numbers as integers. */
    private static String text(Object value) {
        if (value instanceof java.sql.Timestamp t) return t.toLocalDateTime().toString();
        if (value instanceof java.sql.Date d) return d.toLocalDate().toString();
        if (value instanceof Number n) return String.valueOf(n.longValue());
        return String.valueOf(value);
    }
}
