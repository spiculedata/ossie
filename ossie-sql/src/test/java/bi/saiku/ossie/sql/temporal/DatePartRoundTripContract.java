/*
 *   Copyright 2026 Spicule Ltd
 *   Apache License, Version 2.0.
 */
package bi.saiku.ossie.sql.temporal;

import static org.junit.jupiter.api.Assertions.assertEquals;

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
import java.time.LocalDate;
import java.time.temporal.ChronoField;
import java.time.temporal.IsoFields;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * Date parts must have Calcite's meaning on every warehouse when Calcite pushes them down: {@code
 * EXTRACT(DOW)} and {@code DAYOFWEEK(d)} count Sunday as 1 and Saturday as 7, {@code
 * EXTRACT(WEEK)} and {@code WEEK(d)} are the ISO 8601 week number, and {@code DOY}, {@code
 * QUARTER} and {@code ISODOW} keep their usual meaning. This covers raw SQL (through {@link
 * OssieEngine#executeSql}, {@link OssieEngine#openConnection} and a {@code jdbc:calcite:model=}
 * connection built by {@code OssieSchemaFactory}) with documents of both versions, a metric of a
 * legacy document written in Calcite SQL (a legacy field expression only names a column), and a
 * field of a {@code 0.3.0.dev0} document, where
 * {@code DAYOFWEEK} is the ISO day number (core-spec/expression_language.md: "{@code DAYOFWEEK} is
 * the ISO 8601 day number: Monday is {@code 1} and Sunday is {@code 7}").
 *
 * <p>The dates cover every day of a week and the ISO week-year boundaries (2021-01-01 is in week 53
 * of 2020; 2024-12-30 is in week 1 of 2025).
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
public abstract class DatePartRoundTripContract {

    private static final List<LocalDate> DATES = List.of(
            LocalDate.parse("2024-01-28"),
            LocalDate.parse("2024-01-29"),
            LocalDate.parse("2024-01-30"),
            LocalDate.parse("2024-01-31"),
            LocalDate.parse("2024-02-01"),
            LocalDate.parse("2024-02-02"),
            LocalDate.parse("2024-02-03"),
            LocalDate.parse("2021-01-01"),
            LocalDate.parse("2024-12-29"),
            LocalDate.parse("2024-12-30"),
            LocalDate.parse("2027-01-03"));

    private static final String CURRENT_DOC =
            """
            version: 0.3.0.dev0
            name: Parts
            datasets:
            - name: date_parts
              source: date_parts
              primary_key: [id]
              fields:
              - {name: id, expression: {sql: "id"}}
              - {name: iso_dow, expression: {sql: "DAYOFWEEK(d)"}}
              - {name: iso_dow_ts, expression: {sql: "EXTRACT(DAYOFWEEK FROM ts)"}}
              - {name: wk, expression: {sql: "EXTRACT(WEEK FROM d)"}}
              - {name: doy, expression: {sql: "DAYOFYEAR(d)"}}
              - {name: qtr, expression: {sql: "QUARTER(ts)"}}
            """;

    private static final String LEGACY_DOC =
            """
            version: 0.2.0.dev0
            semantic_model:
            - name: Parts
              datasets:
              - name: date_parts
                source: date_parts
                primary_key: [id]
                fields:
                - name: id
                  expression: {dialects: [{dialect: ANSI_SQL, expression: id}]}
                - name: d
                  expression: {dialects: [{dialect: ANSI_SQL, expression: d}]}
                - name: ts
                  expression: {dialects: [{dialect: ANSI_SQL, expression: ts}]}
              metrics:
              - name: dow
                expression: {dialects: [{dialect: ANSI_SQL, expression: "MAX(EXTRACT(DOW FROM date_parts.d))"}]}
              - name: dow_ts
                expression: {dialects: [{dialect: ANSI_SQL, expression: "MAX(EXTRACT(DOW FROM date_parts.ts))"}]}
              - name: wk
                expression: {dialects: [{dialect: ANSI_SQL, expression: "MAX(EXTRACT(WEEK FROM date_parts.d))"}]}
              - name: doy
                expression: {dialects: [{dialect: ANSI_SQL, expression: "MAX(EXTRACT(DOY FROM date_parts.d))"}]}
              - name: qtr
                expression: {dialects: [{dialect: ANSI_SQL, expression: "MAX(EXTRACT(QUARTER FROM date_parts.ts))"}]}
            """;

    /** Raw Calcite SQL in the shape Saiku sends: qualified, double-quoted identifiers. */
    private static final String RAW_SQL = "SELECT \"t\".\"id\", EXTRACT(DOW FROM \"t\".\"d\"),"
            + " EXTRACT(DOW FROM \"t\".\"ts\"), DAYOFWEEK(\"t\".\"d\"), 10 * EXTRACT(DOW FROM \"t\".\"d\"),"
            + " EXTRACT(WEEK FROM \"t\".\"d\"), WEEK(\"t\".\"ts\"), EXTRACT(DOY FROM \"t\".\"d\"),"
            + " EXTRACT(QUARTER FROM \"t\".\"ts\")"
            + " FROM \"date_parts\" AS \"t\" ORDER BY \"t\".\"id\"";

    @TempDir
    Path modelDir;

    /** JDBC URL of the warehouse under test. */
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

    @BeforeAll
    void seed() throws SQLException {
        try (Connection c = DriverManager.getConnection(jdbcUrl(), user(), password());
                Statement st = c.createStatement()) {
            st.execute("DROP TABLE IF EXISTS date_parts");
            st.execute("CREATE TABLE date_parts (id INT, d DATE, ts " + timestampType() + ")");
            for (int i = 0; i < DATES.size(); i++) {
                st.execute("INSERT INTO date_parts VALUES (" + i + ", DATE '" + DATES.get(i) + "', TIMESTAMP '"
                        + DATES.get(i) + " 23:30:00')");
            }
        }
    }

    /** Calcite's day of week: Sunday 1 .. Saturday 7. */
    private static int sundayFirst(LocalDate d) {
        return d.getDayOfWeek().getValue() % 7 + 1;
    }

    private static int isoWeek(LocalDate d) {
        return d.get(IsoFields.WEEK_OF_WEEK_BASED_YEAR);
    }

    /** Expected rows of {@link #RAW_SQL}, computed from {@code java.time}. */
    private static List<List<Long>> expectedRaw() {
        List<List<Long>> rows = new ArrayList<>();
        for (int i = 0; i < DATES.size(); i++) {
            LocalDate d = DATES.get(i);
            rows.add(List.of(
                    (long) i,
                    (long) sundayFirst(d),
                    (long) sundayFirst(d),
                    (long) sundayFirst(d),
                    10L * sundayFirst(d),
                    (long) isoWeek(d),
                    (long) isoWeek(d),
                    (long) d.getDayOfYear(),
                    (long) d.get(IsoFields.QUARTER_OF_YEAR)));
        }
        return rows;
    }

    @ParameterizedTest
    @ValueSource(strings = {"0.3.0.dev0", "0.2.0.dev0"})
    void rawSqlDatePartsHaveCalciteMeaningOnEveryPath(String version) throws Exception {
        String doc = version.equals("0.3.0.dev0") ? CURRENT_DOC : LEGACY_DOC;
        List<List<Long>> expected = expectedRaw();
        try (OssieEngine engine = engine(doc)) {
            assertEquals(expected, rows(engine.executeSql(RAW_SQL)), "executeSql");
            try (Connection c = engine.openConnection()) {
                assertEquals(expected, rows(c, RAW_SQL), "openConnection");
            }
        }
        try (Connection c = DriverManager.getConnection(factoryUrl(doc))) {
            assertEquals(expected, rows(c, RAW_SQL), "OssieSchemaFactory");
        }
    }

    @Test
    void legacyMetricsHaveCalciteMeaning() throws Exception {
        List<List<Long>> expected = new ArrayList<>();
        for (int i = 0; i < DATES.size(); i++) {
            LocalDate d = DATES.get(i);
            expected.add(List.of(
                    (long) i,
                    (long) sundayFirst(d),
                    (long) sundayFirst(d),
                    (long) isoWeek(d),
                    (long) d.getDayOfYear(),
                    (long) d.get(IsoFields.QUARTER_OF_YEAR)));
        }
        try (OssieEngine engine = engine(LEGACY_DOC)) {
            OssieQuery.Builder q =
                    OssieQuery.builder().factDataset("date_parts").rows("date_parts", "id");
            for (String m : List.of("dow", "dow_ts", "wk", "doy", "qtr")) q = q.values(m);
            OssieResult result =
                    engine.execute(q.sortByField("date_parts", "id", "ASC").build());
            assertEquals(expected, rows(result));
        }
    }

    @Test
    void currentDocumentFieldsUseIsoDayOfWeek() throws Exception {
        List<List<Long>> expected = new ArrayList<>();
        for (int i = 0; i < DATES.size(); i++) {
            LocalDate d = DATES.get(i);
            expected.add(List.of(
                    (long) i,
                    (long) d.get(ChronoField.DAY_OF_WEEK),
                    (long) d.get(ChronoField.DAY_OF_WEEK),
                    (long) isoWeek(d),
                    (long) d.getDayOfYear(),
                    (long) d.get(IsoFields.QUARTER_OF_YEAR)));
        }
        try (OssieEngine engine = engine(CURRENT_DOC)) {
            OssieResult result = engine.execute(shelf("iso_dow", "iso_dow_ts", "wk", "doy", "qtr"));
            assertEquals(expected, rows(result));
        }
    }

    private static OssieQuery shelf(String... fields) {
        OssieQuery.Builder q = OssieQuery.builder().factDataset("date_parts").rows("date_parts", "id");
        for (String f : fields) q = q.rows("date_parts", f);
        return q.sortByField("date_parts", "id", "ASC").build();
    }

    private OssieEngine engine(String doc) throws Exception {
        return OssieEngine.builder()
                .semanticModelYaml(doc)
                .jdbcUrl(jdbcUrl())
                .credentials(user(), password())
                .build();
    }

    /** A {@code jdbc:calcite:model=} URL whose schema is built by {@code OssieSchemaFactory}. */
    private String factoryUrl(String doc) throws Exception {
        Path yaml = Files.writeString(Files.createTempFile(modelDir, "parts-", ".yaml"), doc);
        String credentials =
                user() == null ? "" : ",\"jdbcUser\":\"" + user() + "\",\"jdbcPassword\":\"" + password() + "\"";
        String model = "{\"version\":\"1.0\",\"defaultSchema\":\"Parts\",\"schemas\":[{\"name\":\"Parts\","
                + "\"type\":\"custom\",\"factory\":\"bi.saiku.ossie.sql.internal.OssieSchemaFactory\","
                + "\"operand\":{\"ossieYaml\":\"" + yaml + "\",\"jdbcUrl\":\"" + jdbcUrl() + "\"" + credentials
                + "}}]}";
        Path json = Files.writeString(Files.createTempFile(modelDir, "parts-", ".json"), model);
        String typeSystem =
                "0.3.0.dev0".equals(new OssieYamlReader().readString(doc).getVersion())
                        ? ";typeSystem=bi.saiku.ossie.sql.internal.OssieTypeSystem#INSTANCE"
                        : "";
        return "jdbc:calcite:model=" + json + ";caseSensitive=false" + typeSystem;
    }

    private static List<List<Long>> rows(Connection c, String sql) throws SQLException {
        try (Statement st = c.createStatement();
                ResultSet rs = st.executeQuery(sql)) {
            int n = rs.getMetaData().getColumnCount();
            List<List<Long>> rows = new ArrayList<>();
            while (rs.next()) {
                List<Long> row = new ArrayList<>();
                for (int i = 1; i <= n; i++) row.add(rs.getLong(i));
                rows.add(row);
            }
            return rows;
        }
    }

    private static List<List<Long>> rows(OssieResult result) {
        List<List<Long>> rows = new ArrayList<>();
        for (Map<String, Object> r : result.getRecords()) {
            List<Long> row = new ArrayList<>();
            for (Object v : r.values()) row.add(((Number) v).longValue());
            rows.add(row);
        }
        return rows;
    }
}
