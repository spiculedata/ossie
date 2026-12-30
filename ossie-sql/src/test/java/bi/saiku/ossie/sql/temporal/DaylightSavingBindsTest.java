/*
 *   Copyright 2026 Spicule Ltd
 *   Apache License, Version 2.0.
 */
package bi.saiku.ossie.sql.temporal;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import bi.saiku.ossie.sql.OssieEngine;
import bi.saiku.ossie.sql.filters.LiveDatabase;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.List;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

/**
 * Bound times and timestamps keep their wall-clock value when the JVM's zone has daylight saving:
 * a time in the spring-forward gap ({@code 2024-03-10 02:30} in America/New_York) and one in the
 * repeated hour ({@code 2024-11-03 01:30}).
 *
 * <p>Calcite and Avatica read the JVM's zone at different times (Calcite once, when its classes
 * load), so the zone can't be changed inside a running test JVM. The build runs this class in a
 * second surefire execution with {@code -Duser.timezone=America/New_York}; in any other zone it is
 * skipped. PostgreSQL and MySQL run when they are configured ({@link LiveDatabase}).
 */
class DaylightSavingBindsTest {

    private static final LocalDateTime IN_GAP = LocalDateTime.parse("2024-03-10T02:30:00");

    @TempDir
    static Path dir;

    @ParameterizedTest
    @CsvSource({
        "h2, 0.3.0.dev0", "h2, 0.2.0.dev0",
        "duckdb, 0.3.0.dev0", "duckdb, 0.2.0.dev0",
        "postgres, 0.3.0.dev0", "postgres, 0.2.0.dev0",
        "mysql, 0.3.0.dev0", "mysql, 0.2.0.dev0"
    })
    void wallClockBindsSurviveDaylightSaving(String warehouse, String version) throws Exception {
        assumeTrue(
                ZoneId.systemDefault().getRules().getValidOffsets(IN_GAP).isEmpty(),
                "needs a JVM zone with a daylight-saving gap at " + IN_GAP);
        String[] w = warehouse(warehouse);
        seed(w);
        try (OssieEngine engine = OssieEngine.builder()
                        .semanticModelYaml(doc(version))
                        .jdbcUrl(w[0])
                        .credentials(w[1], w[2])
                        .build();
                Connection c = engine.openConnection();
                Connection factory = DriverManager.getConnection(factoryUrl(version, w))) {
            check(c, warehouse + " engine");
            check(factory, warehouse + " factory");
        }
    }

    private static void check(Connection c, String path) throws SQLException {
        String byTs = "SELECT \"id\" FROM \"ts_dst\" WHERE \"ts\" = ? ORDER BY \"id\"";
        try (PreparedStatement ps = c.prepareStatement(byTs)) {
            ps.setObject(1, IN_GAP);
            assertEquals(List.of(1L), TimestampPrecisionContract.ids(ps), path + ": LocalDateTime in the gap");
            ps.setObject(1, LocalDateTime.parse("2024-11-03T01:30:00"));
            assertEquals(
                    List.of(2L), TimestampPrecisionContract.ids(ps), path + ": LocalDateTime in the repeated hour");
            ps.setString(1, "2024-03-10 02:30:00");
            assertEquals(List.of(1L), TimestampPrecisionContract.ids(ps), path + ": text in the gap");
            ps.setTimestamp(1, java.sql.Timestamp.valueOf("2024-11-03 02:30:00"));
            assertEquals(
                    List.of(3L), TimestampPrecisionContract.ids(ps), path + ": setTimestamp after the repeated hour");
        }
        String after = "SELECT \"id\" FROM \"ts_dst\" WHERE \"ts\" > ? ORDER BY \"id\"";
        try (PreparedStatement ps = c.prepareStatement(after)) {
            ps.setObject(1, LocalDateTime.parse("2024-11-03T01:00:00"));
            assertEquals(List.of(2L, 3L), TimestampPrecisionContract.ids(ps), path + ": ts > LocalDateTime");
        }
        String onDay = "SELECT \"id\" FROM \"ts_dst\" WHERE CAST(\"ts\" AS DATE) = ? ORDER BY \"id\"";
        try (PreparedStatement ps = c.prepareStatement(onDay)) {
            ps.setObject(1, LocalDate.parse("2024-03-10"));
            assertEquals(List.of(1L), TimestampPrecisionContract.ids(ps), path + ": LocalDate");
        }
    }

    /** URL, user, password and timestamp type of a warehouse. */
    private static String[] warehouse(String name) {
        return switch (name) {
            case "h2" -> new String[] {"jdbc:h2:" + dir.resolve("dst").toAbsolutePath(), null, null, "TIMESTAMP(6)"};
            case "duckdb" ->
                new String[] {"jdbc:duckdb:" + dir.resolve("dst.duckdb").toAbsolutePath(), null, null, "TIMESTAMP"};
            default -> {
                LiveDatabase db = LiveDatabase.require(name);
                yield new String[] {
                    db.url(), db.user(), db.password(), name.equals("mysql") ? "DATETIME(6)" : "TIMESTAMP(6)"
                };
            }
        };
    }

    private static void seed(String[] w) throws SQLException {
        try (Connection c = DriverManager.getConnection(w[0], w[1], w[2]);
                Statement st = c.createStatement()) {
            st.execute("DROP TABLE IF EXISTS ts_dst");
            st.execute("CREATE TABLE ts_dst (id INT, ts " + w[3] + ")");
            st.execute("INSERT INTO ts_dst VALUES (1, TIMESTAMP '2024-03-10 02:30:00')");
            st.execute("INSERT INTO ts_dst VALUES (2, TIMESTAMP '2024-11-03 01:30:00')");
            st.execute("INSERT INTO ts_dst VALUES (3, TIMESTAMP '2024-11-03 02:30:00')");
        }
    }

    private static String doc(String version) {
        if (version.equals("0.3.0.dev0")) {
            return "version: 0.3.0.dev0\nname: Ts\ndatasets:\n- name: ts_dst\n  source: ts_dst\n  primary_key: [id]\n"
                    + "  fields:\n  - {name: id, expression: {sql: \"id\"}}\n";
        }
        return "version: 0.2.0.dev0\nsemantic_model:\n- name: Ts\n  datasets:\n  - name: ts_dst\n    source: ts_dst\n"
                + "    primary_key: [id]\n    fields:\n    - name: id\n      expression: {dialects: [{dialect: ANSI_SQL,"
                + " expression: id}]}\n";
    }

    private static String factoryUrl(String version, String[] w) throws Exception {
        Path yaml = Files.writeString(Files.createTempFile(dir, "dst-", ".yaml"), doc(version));
        String credentials = w[1] == null ? "" : ",\"jdbcUser\":\"" + w[1] + "\",\"jdbcPassword\":\"" + w[2] + "\"";
        String model =
                "{\"version\":\"1.0\",\"defaultSchema\":\"Ts\",\"schemas\":[{\"name\":\"Ts\",\"type\":\"custom\","
                        + "\"factory\":\"bi.saiku.ossie.sql.internal.OssieSchemaFactory\",\"operand\":{\"ossieYaml\":\""
                        + yaml
                        + "\",\"jdbcUrl\":\"" + w[0] + "\"" + credentials + "}}]}";
        Path json = Files.writeString(Files.createTempFile(dir, "dst-", ".json"), model);
        String typeSystem =
                version.equals("0.3.0.dev0") ? ";typeSystem=bi.saiku.ossie.sql.internal.OssieTypeSystem#INSTANCE" : "";
        return "jdbc:calcite:model=" + json + ";caseSensitive=false" + typeSystem;
    }
}
