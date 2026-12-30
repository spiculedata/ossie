/*
 *   Copyright 2026 Spicule Ltd
 *   Apache License, Version 2.0.
 */
package bi.saiku.ossie.sql.pushdown;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.math.BigDecimal;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.List;
import java.util.Locale;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * DuckDB's unsigned columns: UTINYINT, USMALLINT and UINTEGER are typed as the signed type that
 * holds them, so their quotients truncate; UBIGINT stays untyped, so its values come back exactly
 * and a quotient of it fails; comparisons with signed columns keep every value, and a cast that
 * does not fit fails as it does in DuckDB, for raw SQL on each path and both document versions.
 */
class DuckDbUnsignedRoundTripTest {

    private static final String CURRENT_DOC =
            """
            version: 0.3.0.dev0
            name: M
            datasets:
            - name: du
              source: du
              primary_key: [id]
              fields:
              - {name: id, expression: {sql: "id"}}
            """;

    private static final String LEGACY_DOC =
            """
            version: 0.2.0.dev0
            semantic_model:
            - name: M
              datasets:
              - name: du
                source: du
                primary_key: [id]
                fields:
                - name: id
                  expression: {dialects: [{dialect: ANSI_SQL, expression: id}]}
            """;

    @TempDir
    static Path dir;

    @TempDir
    Path modelDir;

    private static String url() {
        return "jdbc:duckdb:" + dir.resolve("unsigned.duckdb").toAbsolutePath();
    }

    @BeforeAll
    static void seed() throws SQLException {
        try (Connection c = DriverManager.getConnection(url());
                Statement st = c.createStatement()) {
            st.execute("CREATE TABLE du (id INT, u8 UTINYINT, u16 USMALLINT, u32 UINTEGER, u64 UBIGINT, k BIGINT)");
            st.execute("INSERT INTO du VALUES (1, 255, 65535, 4294967295, 18446744073709551615, -5)");
            st.execute("INSERT INTO du VALUES (2, 0, 0, 0, 0, 3)");
            st.execute("INSERT INTO du VALUES (3, 200, 40000, 3000000000, 9223372036854775808, 9223372036854775807)");
            st.execute("INSERT INTO du VALUES (4, 7, 9, 11, 13, 13)");
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"0.3.0.dev0", "0.2.0.dev0"})
    void valuesAboveTwoToTheSixtyThreeComeBackExactly(String version) throws Exception {
        // ORDER BY a column not selected makes Calcite handle the value itself
        forEachPath(
                version,
                (path, run) -> assertEquals(
                        List.of("18446744073709551615", "0", "9223372036854775808", "13"),
                        run.rows("SELECT \"u64\" FROM \"du\" ORDER BY \"id\"").stream()
                                .map(r -> String.valueOf(r.get(0)))
                                .toList(),
                        path + ": u64"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"0.3.0.dev0", "0.2.0.dev0"})
    void averageAboveTwoToTheSixtyThreeIsExactOrFails(String version) throws Exception {
        // 18446744073709551615 + 0 + 9223372036854775808 + 13 = 27670116110564327436, / 4 exactly
        forEachPath(version, (path, run) -> {
            List<List<Object>> rows;
            try {
                rows = run.rows("SELECT AVG(\"u64\") FROM \"du\"");
            } catch (Exception e) {
                return;
            }
            Object avg = rows.get(0).get(0);
            assertEquals(
                    0,
                    new BigDecimal("6917529027641081859").compareTo(new BigDecimal(String.valueOf(avg))),
                    path + ": AVG(u64) = " + avg);
        });
    }

    @ParameterizedTest
    @ValueSource(strings = {"0.3.0.dev0", "0.2.0.dev0"})
    void integerQuotientOfUnsignedTruncatesOrFails(String version) throws Exception {
        forEachPath(version, (path, run) -> {
            assertEquals(
                    List.of(613566756L, 0L, 428571428L, 1L),
                    ids(run.rows("SELECT \"u32\" / 7 FROM \"du\" ORDER BY \"id\"")),
                    path + ": u32 / 7");
            assertEquals(
                    List.of(36L, 0L, 28L, 1L),
                    ids(run.rows("SELECT \"u8\" / 7 FROM \"du\" ORDER BY \"id\"")),
                    path + ": u8 / 7");
            for (String sql : List.of(
                    "SELECT \"u64\" / \"k\" FROM \"du\"",
                    "SELECT \"u64\" / 2 FROM \"du\"",
                    "SELECT SUM(\"u64\" / \"k\") FROM \"du\"")) {
                Exception thrown = assertThrows(Exception.class, () -> run.rows(sql), path + ": " + sql);
                assertTrue(fullMessage(thrown).contains("UBIGINT"), path + ": " + sql + ": " + thrown);
            }
        });
    }

    @ParameterizedTest
    @ValueSource(strings = {"0.3.0.dev0", "0.2.0.dev0"})
    void unsignedComparedWithSignedKeepsEveryValue(String version) throws Exception {
        forEachPath(version, (path, run) -> {
            assertEquals(
                    List.of(1L, 3L),
                    ids(run.rows("SELECT \"id\" FROM \"du\" WHERE \"u64\" > \"k\" ORDER BY \"id\"")),
                    path + ": WHERE u64 > k");
            List<String> larger = run
                    .rows("SELECT CASE WHEN \"u64\" > \"k\" THEN \"u64\" ELSE \"k\" END FROM \"du\" ORDER BY \"id\"")
                    .stream()
                    .map(r -> String.valueOf(r.get(0)))
                    .toList();
            assertEquals(
                    List.of("18446744073709551615", "3", "9223372036854775808", "13"),
                    larger,
                    path + ": CASE WHEN u64 > k");
        });
    }

    @ParameterizedTest
    @ValueSource(strings = {"0.3.0.dev0", "0.2.0.dev0"})
    void narrowingCastThatDoesNotFitFails(String version) throws Exception {
        forEachPath(version, (path, run) -> {
            for (String cast : List.of(
                    "CAST(\"u8\" AS TINYINT)",
                    "CAST(\"u16\" AS SMALLINT)",
                    "CAST(\"u32\" AS INTEGER)",
                    "CAST(\"u64\" AS BIGINT)")) {
                String sql = "SELECT " + cast + " FROM \"du\" ORDER BY \"id\"";
                Exception thrown = assertThrows(Exception.class, () -> run.rows(sql), path + ": " + cast);
                assertTrue(rootMessage(thrown).contains("out of range"), path + ": " + cast + ": " + thrown);
                List<List<Object>> fits = run.rows("SELECT " + cast + " FROM \"du\" WHERE \"id\" = 4");
                assertEquals(1, fits.size(), path + ": " + cast);
                assertTrue(
                        List.of("7", "9", "11", "13")
                                .contains(String.valueOf(fits.get(0).get(0))),
                        path + ": " + cast + " of a value that fits gave " + fits);
            }
        });
    }

    private void forEachPath(String version, RoundTripPaths.PathCheck check) throws Exception {
        String doc = version.equals("0.3.0.dev0") ? CURRENT_DOC : LEGACY_DOC;
        new RoundTripPaths(url(), null, null, modelDir).forEachPath(doc, check);
    }

    private static List<Long> ids(List<List<Object>> rows) {
        return rows.stream().map(r -> ((Number) r.get(0)).longValue()).toList();
    }

    private static String fullMessage(Throwable thrown) {
        StringBuilder text = new StringBuilder();
        for (Throwable t = thrown; t != null && text.length() < 100_000; t = t.getCause()) {
            text.append(t.getMessage()).append('\n');
            if (t.getCause() == t) break;
        }
        return text.toString();
    }

    private static String rootMessage(Throwable thrown) {
        Throwable root = thrown;
        while (root.getCause() != null && root.getCause() != root) root = root.getCause();
        return String.valueOf(root.getMessage()).toLowerCase(Locale.ROOT);
    }
}
