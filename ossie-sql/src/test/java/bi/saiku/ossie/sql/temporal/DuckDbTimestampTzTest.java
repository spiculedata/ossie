/*
 *   Copyright 2026 Spicule Ltd
 *   Apache License, Version 2.0.
 */
package bi.saiku.ossie.sql.temporal;

import static org.junit.jupiter.api.Assertions.assertEquals;

import bi.saiku.ossie.sql.OssieEngine;
import bi.saiku.ossie.sql.OssieQuery;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TimeZone;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.TestInstance;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * A DuckDB {@code TIMESTAMPTZ} must come back as the instant stored, whatever the JVM's default
 * time zone. DuckDB's JDBC driver in versions after 1.1.3 (seen with 2.0.1) converts it to an {@code
 * OffsetDateTime} in the JVM's zone and takes the offset at the wrong instant, so in Europe/London
 * {@code 2024-10-27 00:30Z} (01:30 BST, in the repeated hour) was read as {@code 01:30Z}, and in
 * Europe/Berlin {@code 2024-10-26 23:30Z} (01:30 CEST) as {@code 00:30Z}. This test runs with the
 * repository's driver version and, to show the failure, with {@code -Dduckdb.version=2.0.1.0}.
 *
 * <p>The JVM's default time zone is changed for the duration of the test and restored after it.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class DuckDbTimestampTzTest {

    /** Instants around the 2024 transitions of Europe/London and Europe/Berlin. */
    private static final List<Instant> INSTANTS = List.of(
            Instant.parse("2024-10-26T23:30:00Z"),
            Instant.parse("2024-10-27T00:30:00.123456Z"),
            Instant.parse("2024-10-27T01:30:00Z"),
            Instant.parse("2024-10-27T02:30:00Z"),
            Instant.parse("2024-03-31T00:30:00Z"),
            Instant.parse("2024-03-31T01:30:00Z"),
            Instant.parse("1960-06-01T12:00:00Z"));

    private static final String CURRENT_DOC =
            """
            version: 0.3.0.dev0
            name: Tz
            datasets:
            - name: tz_vals
              source: tz_vals
              primary_key: [id]
              fields:
              - {name: id, expression: {sql: "id"}}
              - {name: t, expression: {sql: "t"}}
            """;

    private static final String LEGACY_DOC =
            """
            version: 0.2.0.dev0
            semantic_model:
            - name: Tz
              datasets:
              - name: tz_vals
                source: tz_vals
                primary_key: [id]
                fields:
                - name: id
                  expression: {dialects: [{dialect: ANSI_SQL, expression: id}]}
                - name: t
                  expression: {dialects: [{dialect: ANSI_SQL, expression: t}]}
            """;

    private static final String RAW_SQL = "SELECT \"id\", \"t\" FROM \"tz_vals\" ORDER BY \"id\"";

    @TempDir
    static Path dir;

    private TimeZone originalZone;

    @BeforeAll
    void seed() throws Exception {
        originalZone = TimeZone.getDefault();
        try (Connection c = DriverManager.getConnection(jdbcUrl());
                Statement st = c.createStatement()) {
            st.execute("CREATE TABLE tz_vals (id INT, t TIMESTAMPTZ)");
            for (int i = 0; i < INSTANTS.size(); i++) {
                st.execute("INSERT INTO tz_vals VALUES (" + i + ", TIMESTAMPTZ '" + INSTANTS.get(i) + "')");
            }
            st.execute("INSERT INTO tz_vals VALUES (" + INSTANTS.size() + ", NULL)");
        }
        // Calcite and Avatica keep the JVM's zone from when several of their classes load. Run a query
        // before the zone changes, or every later test class in this JVM reads its times in this test's.
        try (OssieEngine engine = OssieEngine.builder()
                .semanticModelYaml(CURRENT_DOC)
                .jdbcUrl(jdbcUrl())
                .build()) {
            engine.executeSql(RAW_SQL);
        }
    }

    @AfterAll
    void restoreZone() {
        TimeZone.setDefault(originalZone);
    }

    private String jdbcUrl() {
        return "jdbc:duckdb:" + dir.resolve("tz.duckdb").toAbsolutePath();
    }

    /** The stored instants, read at milliseconds as Calcite holds them ({@code MillisecondTruncation}). */
    private static List<Instant> expected() {
        List<Instant> expected = new ArrayList<>();
        for (Instant instant : INSTANTS) expected.add(instant.truncatedTo(java.time.temporal.ChronoUnit.MILLIS));
        expected.add(null);
        return expected;
    }

    @ParameterizedTest
    @ValueSource(strings = {"Europe/London", "Europe/Berlin", "America/New_York", "UTC"})
    void timestampTzReadsTheStoredInstantOnEveryPath(String zone) throws Exception {
        TimeZone.setDefault(TimeZone.getTimeZone(zone));
        for (String doc : List.of(CURRENT_DOC, LEGACY_DOC)) {
            try (OssieEngine engine = OssieEngine.builder()
                    .semanticModelYaml(doc)
                    .jdbcUrl(jdbcUrl())
                    .build()) {
                assertEquals(expected(), shelf(engine), zone + " shelf");
                assertEquals(expected(), instants(engine.executeSql(RAW_SQL).getRecords()), zone + " executeSql");
                try (Connection c = engine.openConnection()) {
                    assertEquals(expected(), instants(c, RAW_SQL), zone + " openConnection");
                }
            }
            try (Connection c = DriverManager.getConnection(factoryUrl(doc))) {
                assertEquals(expected(), instants(c, RAW_SQL), zone + " OssieSchemaFactory");
            }
        }
    }

    private static List<Instant> shelf(OssieEngine engine) throws Exception {
        return instants(engine.execute(OssieQuery.builder()
                        .factDataset("tz_vals")
                        .rows("tz_vals", "id")
                        .rows("tz_vals", "t")
                        .sortByField("tz_vals", "id", "ASC")
                        .build())
                .getRecords());
    }

    private String factoryUrl(String doc) throws Exception {
        Path yaml = Files.writeString(Files.createTempFile(dir, "tz-", ".yaml"), doc);
        String model = "{\"version\":\"1.0\",\"defaultSchema\":\"Tz\",\"schemas\":[{\"name\":\"Tz\","
                + "\"type\":\"custom\",\"factory\":\"bi.saiku.ossie.sql.internal.OssieSchemaFactory\","
                + "\"operand\":{\"ossieYaml\":\"" + yaml + "\",\"jdbcUrl\":\"" + jdbcUrl() + "\"}}]}";
        Path json = Files.writeString(Files.createTempFile(dir, "tz-", ".json"), model);
        String typeSystem =
                ";typeSystem=bi.saiku.ossie.sql.internal.OssieTypeSystem#INSTANCE"; // every version since #35
        return "jdbc:calcite:model=" + json + ";caseSensitive=false" + typeSystem;
    }

    private static List<Instant> instants(List<Map<String, Object>> records) {
        List<Instant> instants = new ArrayList<>();
        for (Map<String, Object> r : records) instants.add(instant(new ArrayList<>(r.values()).get(1)));
        return instants;
    }

    private static List<Instant> instants(Connection c, String sql) throws SQLException {
        try (Statement st = c.createStatement();
                ResultSet rs = st.executeQuery(sql)) {
            List<Instant> instants = new ArrayList<>();
            while (rs.next()) instants.add(instant(rs.getObject(2)));
            return instants;
        }
    }

    private static Instant instant(Object value) {
        return value == null ? null : ((OffsetDateTime) value).toInstant();
    }
}
