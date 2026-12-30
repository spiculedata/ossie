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
 * Comparisons with a timestamp column that holds microseconds must select the rows the warehouse
 * itself selects. Calcite's TIMESTAMP has millisecond precision: a comparison with a millisecond
 * value must still be exact against the stored microseconds (not against the column cast to
 * milliseconds or, on MySQL, to whole seconds), and a literal with more than three fractional
 * digits, which Calcite would truncate, is rejected. A TIME column's IN list must match too. Covered: shelf filters, raw SQL through {@link
 * OssieEngine#executeSql}, {@link OssieEngine#openConnection} and an {@code OssieSchemaFactory}
 * connection, with documents of both versions.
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
            """;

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

    @BeforeAll
    void seed() throws SQLException {
        try (Connection c = DriverManager.getConnection(jdbcUrl(), user(), password());
                Statement st = c.createStatement()) {
            st.execute("DROP TABLE IF EXISTS ts_micros");
            st.execute("CREATE TABLE ts_micros (id INT, ts " + timestampType() + ", tm " + timeType() + ")");
            st.execute("INSERT INTO ts_micros VALUES (1, TIMESTAMP '2024-01-01 10:00:00.123456', TIME '10:00:00.5')");
            st.execute("INSERT INTO ts_micros VALUES (2, TIMESTAMP '2024-01-01 10:00:00.123457', TIME '23:59:59')");
            st.execute("INSERT INTO ts_micros VALUES (3, TIMESTAMP '2024-01-01 10:00:00.123', TIME '00:00:00')");
            st.execute("INSERT INTO ts_micros VALUES (4, TIMESTAMP '2024-01-01 10:00:00.1239', TIME '10:00:00.123')");
            st.execute("INSERT INTO ts_micros VALUES (5, TIMESTAMP '2024-01-01 10:00:00.6', TIME '12:00:00')");
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"0.3.0.dev0", "0.2.0.dev0"})
    void shelfFiltersCompareWithTheStoredMicroseconds(String version) throws Exception {
        try (OssieEngine engine = engine(doc(version))) {
            assertEquals(List.of(3L), filtered(engine, "EQ", "2024-01-01 10:00:00.123"));
            assertEquals(List.of(1L, 2L, 4L, 5L), filtered(engine, "GT", "2024-01-01 10:00:00.123"));
            assertEquals(List.of(1L, 2L, 3L, 4L), filtered(engine, "LT", "2024-01-01 10:00:00.124"));
            assertEquals(List.of(), filtered(engine, "EQ", "2024-01-01 10:00:01"));
            assertEquals(List.of(1L, 2L, 3L, 4L), filtered(engine, "LT", "2024-01-01 10:00:00.6"));
            // MySQL matched no row for an IN list of TIME literals narrower than a TIME(6) column
            assertEquals(List.of(2L, 3L), filtered(engine, "tm", "IN", List.of("23:59:59", "00:00:00")));
            assertEquals(List.of(2L), filtered(engine, "tm", "EQ", List.of("23:59:59")));
            assertEquals(List.of(1L, 2L, 4L, 5L), filtered(engine, "tm", "GT", List.of("10:00:00")));
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"0.3.0.dev0", "0.2.0.dev0"})
    void rawSqlComparesWithTheStoredMicrosecondsOnEveryPath(String version) throws Exception {
        String doc = doc(version);
        try (OssieEngine engine = engine(doc)) {
            checkRaw(sql -> ids(engine.executeSql(sql)), "executeSql");
            try (Connection c = engine.openConnection()) {
                checkRaw(sql -> ids(c, sql), "openConnection");
            }
        }
        try (Connection c = DriverManager.getConnection(factoryUrl(doc))) {
            checkRaw(sql -> ids(c, sql), "OssieSchemaFactory");
        }
    }

    private interface Query {
        List<Long> run(String sql) throws Exception;
    }

    private static void checkRaw(Query q, String path) throws Exception {
        String select = "SELECT \"id\" FROM \"ts_micros\" WHERE ";
        String order = " ORDER BY \"id\"";
        assertEquals(List.of(3L), q.run(select + "\"ts\" = TIMESTAMP '2024-01-01 10:00:00.123'" + order), path);
        assertEquals(
                List.of(1L, 2L, 4L, 5L), q.run(select + "\"ts\" > TIMESTAMP '2024-01-01 10:00:00.123'" + order), path);
        assertEquals(
                List.of(1L, 2L, 3L, 4L), q.run(select + "\"ts\" < TIMESTAMP '2024-01-01 10:00:00.124'" + order), path);
        assertEquals(List.of(), q.run(select + "\"ts\" = TIMESTAMP '2024-01-01 10:00:01'" + order), path);
        Exception e = assertThrows(
                Exception.class, () -> q.run(select + "\"ts\" = TIMESTAMP '2024-01-01 10:00:00.123456'"), path);
        assertTrue(rootMessage(e).contains("millisecond"), path + ": " + rootMessage(e));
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

    private static List<Long> ids(Connection c, String sql) throws SQLException {
        try (Statement st = c.createStatement();
                ResultSet rs = st.executeQuery(sql)) {
            List<Long> ids = new ArrayList<>();
            while (rs.next()) ids.add(rs.getLong(1));
            return ids;
        }
    }

    private static List<Long> ids(OssieResult result) {
        List<Long> ids = new ArrayList<>();
        for (Map<String, Object> r : result.getRecords())
            ids.add(((Number) r.values().iterator().next()).longValue());
        return ids;
    }
}
