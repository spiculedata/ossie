/*
 *   Copyright 2026 Spicule Ltd
 *   Apache License, Version 2.0.
 */
package bi.saiku.ossie.sql.unsigned;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import bi.saiku.ossie.sql.OssieEngine;
import bi.saiku.ossie.sql.OssieQuery;
import bi.saiku.ossie.sql.OssieResult;
import java.math.BigDecimal;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Disabled;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * Unsigned integer columns come back with their values, never wrapped: a 64-bit unsigned value of
 * 2^63 or more is exact where the document's type system has 20 digits (0.3 documents) and
 * otherwise exact or an error, for raw SQL on each path, the shelf, and both document versions.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
public abstract class UnsignedReadContract {

    static final String MAX_SIGNED = "9223372036854775807";
    static final String TWO_TO_63 = "9223372036854775808";
    static final String MAX_UNSIGNED = "18446744073709551615";

    private static final String CURRENT_DOC =
            """
            version: 0.3.0.dev0
            name: U
            datasets:
            - name: ub
              source: ub
              primary_key: [id]
              fields:
              - {name: id, expression: {sql: "id"}}
              - {name: u, expression: {sql: "u"}}
              metrics:
              - {name: sum_u, expression: {sql: "SUM(u)"}}
              - {name: max_u, expression: {sql: "MAX(u)"}}
            """;

    private static final String LEGACY_DOC =
            """
            version: 0.2.0.dev0
            semantic_model:
            - name: U
              datasets:
              - name: ub
                source: ub
                primary_key: [id]
                fields:
                - name: id
                  expression: {dialects: [{dialect: ANSI_SQL, expression: id}]}
                - name: u
                  expression: {dialects: [{dialect: ANSI_SQL, expression: u}]}
              metrics:
              - name: sum_u
                expression: {dialects: [{dialect: ANSI_SQL, expression: "SUM(ub.u)"}]}
              - name: max_u
                expression: {dialects: [{dialect: ANSI_SQL, expression: "MAX(ub.u)"}]}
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

    /** The warehouse's 64-, 32-, 16- and 8-bit unsigned integer types. */
    protected abstract String[] unsignedTypes();

    /** The warehouse's 128-bit integer type, or null if it has none. */
    protected String hugeintType() {
        return null;
    }

    /**
     * Whether a 0.3 document must return every value (the column has a type Calcite knows); otherwise
     * an error is accepted where the value is not exact, as for legacy documents.
     */
    protected boolean currentDocumentIsExact() {
        return true;
    }

    @BeforeAll
    void seed() throws SQLException {
        String[] types = unsignedTypes();
        String huge = hugeintType();
        try (Connection c = DriverManager.getConnection(jdbcUrl(), user(), password());
                Statement st = c.createStatement()) {
            st.execute("DROP TABLE IF EXISTS ub");
            st.execute("CREATE TABLE ub (id INT, u " + types[0] + ", ui " + types[1] + ", k BIGINT, us " + types[2]
                    + ", ut " + types[3] + (huge == null ? "" : ", h " + huge) + ")");
            String[][] rows = {
                {"1", "0", "0", "0", "0", "0", "0"},
                {"2", MAX_SIGNED, "2147483647", MAX_SIGNED, "32767", "127", "170141183460469231731687303715884105727"},
                {"3", TWO_TO_63, "2147483648", "-1", "32768", "128", "-170141183460469231731687303715884105728"},
                {"4", MAX_UNSIGNED, "4294967295", "5", "65535", "255", "18446744073709551616"},
                {"5", "NULL", "NULL", "NULL", "NULL", "NULL", "NULL"}
            };
            for (String[] r : rows) {
                st.execute("INSERT INTO ub VALUES (" + String.join(", ", Arrays.copyOf(r, 6))
                        + (huge == null ? "" : ", " + r[6]) + ")");
            }
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"0.3.0.dev0", "0.2.0.dev0"})
    void unsignedBigintValuesAreNeverWrapped(String version) throws Exception {
        forEachPath(version, (path, run) -> {
            check(
                    version,
                    path,
                    run,
                    "SELECT \"u\" FROM \"ub\" ORDER BY \"id\"",
                    "0",
                    MAX_SIGNED,
                    TWO_TO_63,
                    MAX_UNSIGNED,
                    null);
            check(
                    version,
                    path,
                    run,
                    "SELECT \"u\" FROM \"ub\" WHERE \"u\" IS NOT NULL ORDER BY \"u\"",
                    "0",
                    MAX_SIGNED,
                    TWO_TO_63,
                    MAX_UNSIGNED);
            check(
                    version,
                    path,
                    run,
                    "SELECT \"u\" FROM \"ub\" WHERE \"u\" IS NOT NULL ORDER BY \"u\" DESC",
                    MAX_UNSIGNED,
                    TWO_TO_63,
                    MAX_SIGNED,
                    "0");
            check(version, path, run, "SELECT \"id\" FROM \"ub\" WHERE \"u\" = " + MAX_UNSIGNED, "4");
            check(version, path, run, "SELECT \"id\" FROM \"ub\" WHERE \"u\" = " + TWO_TO_63, "3");
            check(version, path, run, "SELECT \"id\" FROM \"ub\" WHERE \"u\" > \"k\" ORDER BY \"id\"", "3", "4");
            check(
                    version,
                    path,
                    run,
                    "SELECT \"u\" FROM \"ub\" WHERE \"u\" IS NOT NULL GROUP BY \"u\" ORDER BY \"u\"",
                    "0",
                    MAX_SIGNED,
                    TWO_TO_63,
                    MAX_UNSIGNED);
            checkRows(
                    version,
                    path,
                    run,
                    "SELECT MIN(\"u\"), MAX(\"u\") FROM \"ub\"",
                    List.of(Arrays.asList("0", MAX_UNSIGNED)));
            check(version, path, run, "SELECT SUM(\"u\") FROM \"ub\"", "36893488147419103230");
            check(version, path, run, "SELECT COUNT(DISTINCT \"u\") FROM \"ub\"", "4");
            check(version, path, run, "SELECT AVG(\"u\") FROM \"ub\" WHERE \"id\" IN (3, 4)", "13835058055282163711.5");
            check(version, path, run, "SELECT AVG(\"u\") FROM \"ub\" WHERE \"id\" = 4", MAX_UNSIGNED);
            check(version, path, run, "SELECT \"u\" * 2 FROM \"ub\" WHERE \"id\" = 2", "18446744073709551614");
            check(version, path, run, "SELECT \"u\" + 0.5 FROM \"ub\" WHERE \"id\" = 4", "18446744073709551615.5");
            if (!version.equals("0.3.0.dev0")) {
                // DECIMAL(19, 0) cannot hold 2^64 - 1: an error, never MySQL's clamped
                // 9999999999999999999. Expected red on MySQL / MariaDB until #42 (DecimalCastGuard)
                // is merged: since #35 a legacy document's cast is MySQL's own CAST, as a 0.3 one's is
                check(
                        version,
                        path,
                        run,
                        "SELECT CAST(\"u\" AS DECIMAL(19, 0)) FROM \"ub\" WHERE \"id\" = 4",
                        MAX_UNSIGNED);
            }
            check(version, path, run, "SELECT \"id\" FROM \"ub\" WHERE \"u\" > 9.5E18 ORDER BY \"id\"", "4");
            check(
                    version,
                    path,
                    run,
                    "SELECT \"id\" FROM \"ub\" WHERE \"u\" IN (" + TWO_TO_63 + ", 0) ORDER BY \"id\"",
                    "1",
                    "3");
            check(
                    version,
                    path,
                    run,
                    "SELECT \"b\".\"id\" FROM \"ub\" AS \"a\" JOIN \"ub\" AS \"b\" ON \"a\".\"u\" = \"b\".\"u\""
                            + " ORDER BY \"a\".\"id\"",
                    "1",
                    "2",
                    "3",
                    "4");
            check(
                    version,
                    path,
                    run,
                    "SELECT \"b\".\"id\" FROM \"ub\" AS \"a\" JOIN \"ub\" AS \"b\" ON \"a\".\"u\" = \"b\".\"k\""
                            + " ORDER BY \"a\".\"id\"",
                    "1",
                    "2");
        });
    }

    @ParameterizedTest
    @ValueSource(strings = {"0.3.0.dev0", "0.2.0.dev0"})
    void unsignedBigintValuesBelowTwoToTheSixtyThreeAreExactInEveryVersion(String version) throws Exception {
        // checked as for a 0.3 document (exact) whatever the version: these values fit a BIGINT
        forEachPath(version, (path, run) -> {
            check(
                    "0.3.0.dev0",
                    path,
                    run,
                    "SELECT \"u\" FROM \"ub\" WHERE \"id\" IN (1, 2, 5) ORDER BY \"id\"",
                    "0",
                    MAX_SIGNED,
                    null);
            check(
                    "0.3.0.dev0",
                    path,
                    run,
                    "SELECT \"u\" FROM \"ub\" WHERE \"id\" <= 2 GROUP BY \"u\" ORDER BY \"u\" DESC",
                    MAX_SIGNED,
                    "0");
        });
    }

    /** Whether a BIGINT UNSIGNED column is typed DECIMAL(20, 0) (MySQL, MariaDB). */
    protected boolean typesUnsignedBigintAsDecimal() {
        return true;
    }

    @Test
    void legacyDocumentReadsTwoToTheSixtyFourMinusOneExactlyAsDecimal() throws Exception {
        // documents of every version have the Ossie type system's 38-digit DECIMAL (#35), so a legacy
        // document types BIGINT UNSIGNED DECIMAL(20, 0) like a 0.3 one: every value is exact
        Assumptions.assumeTrue(typesUnsignedBigintAsDecimal(), "BIGINT UNSIGNED is not typed on this warehouse");
        forEachPath("0.2.0.dev0", (path, run) -> {
            String sql = "SELECT \"u\" FROM \"ub\" WHERE \"id\" = 4";
            Object value = run.rows(sql).get(0).get(0);
            assertTrue(
                    value instanceof BigDecimal,
                    path + ": " + sql + " gave a " + value.getClass().getName());
            check("0.3.0.dev0", path, run, sql, MAX_UNSIGNED);
            check(
                    "0.3.0.dev0",
                    path,
                    run,
                    "SELECT \"u\" FROM \"ub\" ORDER BY \"id\"",
                    "0",
                    MAX_SIGNED,
                    TWO_TO_63,
                    MAX_UNSIGNED,
                    null);
            check("0.3.0.dev0", path, run, "SELECT SUM(\"u\") FROM \"ub\"", "36893488147419103230");
            check(
                    "0.3.0.dev0",
                    path,
                    run,
                    "SELECT \"u\" FROM \"ub\" WHERE \"u\" IS NOT NULL GROUP BY \"u\" ORDER BY \"u\" DESC",
                    MAX_UNSIGNED,
                    TWO_TO_63,
                    MAX_SIGNED,
                    "0");
        });
    }

    @ParameterizedTest
    @ValueSource(strings = {"0.3.0.dev0", "0.2.0.dev0"})
    void narrowingCastOfAnUnsignedColumnIsExactOrFails(String version) throws Exception {
        String small = " FROM \"ub\" WHERE \"id\" IN (1, 2, 5) ORDER BY \"id\"";
        String all = " FROM \"ub\" ORDER BY \"id\"";
        forEachPath(version, (path, run) -> {
            // a value that does not fit fails, never wraps (MySQL's CAST AS SIGNED reinterprets the bits)
            for (String cast : List.of(
                    "CAST(\"u\" AS BIGINT)",
                    "CAST(\"u\" AS INTEGER)",
                    "CAST(\"ui\" AS INTEGER)",
                    "CAST(\"us\" AS SMALLINT)",
                    "CAST(\"ut\" AS TINYINT)")) {
                failsClearly(path, run, "SELECT " + cast + all);
                // no row has a negative value: no rows, or an error (DuckDB compares the uncast column)
                noRowsOrFailsClearly(path, run, "SELECT \"id\" FROM \"ub\" WHERE " + cast + " < 0");
            }
            // values that fit come back exact, in both versions
            check("0.3.0.dev0", path, run, "SELECT CAST(\"u\" AS BIGINT)" + small, "0", MAX_SIGNED, null);
            check("0.3.0.dev0", path, run, "SELECT CAST(\"ui\" AS INTEGER)" + small, "0", "2147483647", null);
            check("0.3.0.dev0", path, run, "SELECT CAST(\"us\" AS SMALLINT)" + small, "0", "32767", null);
            check("0.3.0.dev0", path, run, "SELECT CAST(\"ut\" AS TINYINT)" + small, "0", "127", null);
            check(
                    "0.3.0.dev0",
                    path,
                    run,
                    "SELECT CAST(\"ui\" AS BIGINT)" + all,
                    "0",
                    "2147483647",
                    "2147483648",
                    "4294967295",
                    null);
        });
    }

    /**
     * A 0.3 document's explicit cast of 2^64 - 1 to DECIMAL(19, 0) must fail too; MySQL clamps it to
     * 9999999999999999999. That is MySQL's clamp of any narrowing DECIMAL cast, not specific to
     * unsigned columns, and is fixed by the general DECIMAL cast check (WP-F).
     */
    @Test
    @Disabled("needs the general narrowing DECIMAL cast check (WP-F); enable once both have landed")
    void narrowingDecimalCastOfAnUnsignedValueFails() throws Exception {
        forEachPath(
                "0.3.0.dev0",
                (path, run) ->
                        failsClearly(path, run, "SELECT CAST(\"u\" AS DECIMAL(19, 0)) FROM \"ub\" WHERE \"id\" = 4"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"0.3.0.dev0", "0.2.0.dev0"})
    void unsignedIntValuesAreExact(String version) throws Exception {
        // a 32-bit unsigned value fits a BIGINT, so it is exact in both document versions
        forEachPath(version, (path, run) -> {
            check(
                    "0.3.0.dev0",
                    path,
                    run,
                    "SELECT \"ui\" FROM \"ub\" ORDER BY \"id\"",
                    "0",
                    "2147483647",
                    "2147483648",
                    "4294967295",
                    null);
            check("0.3.0.dev0", path, run, "SELECT MAX(\"ui\") FROM \"ub\"", "4294967295");
        });
    }

    @ParameterizedTest
    @ValueSource(strings = {"0.3.0.dev0", "0.2.0.dev0"})
    void hugeintValuesAreExactOrFail(String version) throws Exception {
        Assumptions.assumeTrue(hugeintType() != null, "no 128-bit integers");
        forEachPath(
                version,
                (path, run) -> exactOrError(
                        path,
                        run,
                        "SELECT \"h\" FROM \"ub\" ORDER BY \"id\"",
                        Arrays.asList(
                                "0",
                                "170141183460469231731687303715884105727",
                                "-170141183460469231731687303715884105728",
                                "18446744073709551616",
                                null)));
    }

    @ParameterizedTest
    @ValueSource(strings = {"0.3.0.dev0", "0.2.0.dev0"})
    void shelfReturnsUnsignedBigintValues(String version) throws Exception {
        boolean current = version.equals("0.3.0.dev0");
        String prefix = current ? "ub." : "";
        try (OssieEngine engine = engine(doc(version))) {
            Run rowsByShelf = sql -> rows(engine.execute(OssieQuery.builder()
                    .factDataset("ub")
                    .rows("ub", "id")
                    .rows("ub", "u")
                    .sortByField("ub", "id", "ASC")
                    .build()));
            List<List<String>> expectedRows = List.of(
                    Arrays.asList("1", "0"),
                    Arrays.asList("2", MAX_SIGNED),
                    Arrays.asList("3", TWO_TO_63),
                    Arrays.asList("4", MAX_UNSIGNED),
                    Arrays.asList("5", null));
            checkRows(version, "shelf rows", rowsByShelf, "", expectedRows);
            Run metrics = sql -> rows(engine.execute(OssieQuery.builder()
                    .factDataset("ub")
                    .values(prefix + "sum_u")
                    .values(prefix + "max_u")
                    .build()));
            checkRows(
                    version,
                    "shelf metrics",
                    metrics,
                    "",
                    List.of(Arrays.asList("36893488147419103230", MAX_UNSIGNED)));
        }
    }

    // ---- helpers ----

    /** A query on one path. */
    interface Run {
        List<List<Object>> rows(String sql) throws Exception;
    }

    interface PathCheck {
        void accept(String path, Run run) throws Exception;
    }

    private void check(String version, String path, Run run, String sql, String... expected) throws Exception {
        List<List<String>> rows = new ArrayList<>();
        for (String v : expected) rows.add(Arrays.asList(v));
        checkRows(version, path, run, sql, rows);
    }

    /** {@code sql} gives {@code expected}; for a legacy document (or an untyped column) an error is accepted too. */
    private void checkRows(String version, String path, Run run, String sql, List<List<String>> expected)
            throws Exception {
        boolean mustBeExact = version.equals("0.3.0.dev0") && currentDocumentIsExact();
        List<List<Object>> rows;
        try {
            rows = run.rows(sql);
        } catch (Exception e) {
            if (mustBeExact) throw new AssertionError(path + ": " + sql + " failed", e);
            assertTrue(namesTheProblem(e), path + ": " + sql + " failed with an unclear error: " + messages(e));
            return;
        }
        List<List<String>> actual =
                rows.stream().map(UnsignedReadContract::normalized).toList();
        assertEquals(expected, actual, path + ": " + sql);
    }

    /**
     * Whether {@code e} says a value did not fit: Ossie's guard on a legacy document, the driver's
     * range check, or the warehouse refusing a cast.
     */
    protected boolean namesTheProblem(Exception e) {
        String text = messages(e);
        return text.contains("2^63")
                || text.contains("out of range")
                || text.contains("outside of valid range")
                || text.contains("Could not cast value")
                || text.contains("does not fit");
    }

    static String messages(Throwable e) {
        StringBuilder text = new StringBuilder();
        for (Throwable t = e; t != null; t = t.getCause()) {
            text.append(t.getMessage()).append(" | ");
            for (Throwable s : t.getSuppressed()) text.append(s.getMessage()).append(" | ");
        }
        return text.toString();
    }

    private void failsClearly(String path, Run run, String sql) {
        Exception e = assertThrows(Exception.class, () -> run.rows(sql), path + ": " + sql + " gave a value");
        assertTrue(namesTheProblem(e), path + ": " + sql + " failed with an unclear error: " + messages(e));
    }

    private void noRowsOrFailsClearly(String path, Run run, String sql) {
        try {
            assertEquals(List.of(), run.rows(sql), path + ": " + sql);
        } catch (Exception e) {
            assertTrue(namesTheProblem(e), path + ": " + sql + " failed with an unclear error: " + messages(e));
        }
    }

    private static void exactOrError(String path, Run run, String sql, List<String> expected) {
        List<List<Object>> rows;
        try {
            rows = run.rows(sql);
        } catch (Exception e) {
            return;
        }
        assertEquals(expected, column(rows), path + ": " + sql);
    }

    private static List<String> column(List<List<Object>> rows) {
        return rows.stream().map(r -> normalized(r).get(0)).toList();
    }

    /** Each value as a plain decimal string (drivers return Long, BigInteger or BigDecimal), null as null. */
    private static List<String> normalized(List<Object> row) {
        List<String> out = new ArrayList<>();
        for (Object v : row) {
            out.add(
                    v == null
                            ? null
                            : new BigDecimal(String.valueOf(v))
                                    .stripTrailingZeros()
                                    .toPlainString());
        }
        return out;
    }

    private void forEachPath(String version, PathCheck check) throws Exception {
        String doc = doc(version);
        try (OssieEngine engine = engine(doc)) {
            check.accept("executeSql", sql -> rows(engine.executeSql(sql)));
            try (Connection c = engine.openConnection()) {
                check.accept("openConnection", sql -> rows(c, sql));
            }
        }
        try (Connection c = DriverManager.getConnection(factoryUrl(doc))) {
            check.accept("OssieSchemaFactory", sql -> rows(c, sql));
        }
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
        Path yaml = Files.writeString(Files.createTempFile(modelDir, "u-", ".yaml"), doc);
        String credentials =
                user() == null ? "" : ",\"jdbcUser\":\"" + user() + "\",\"jdbcPassword\":\"" + password() + "\"";
        String model = "{\"version\":\"1.0\",\"defaultSchema\":\"U\",\"schemas\":[{\"name\":\"U\","
                + "\"type\":\"custom\",\"factory\":\"bi.saiku.ossie.sql.internal.OssieSchemaFactory\","
                + "\"operand\":{\"ossieYaml\":\"" + yaml + "\",\"jdbcUrl\":\"" + jdbcUrl() + "\"" + credentials
                + "}}]}";
        Path json = Files.writeString(Files.createTempFile(modelDir, "u-", ".json"), model);
        String typeSystem =
                ";typeSystem=bi.saiku.ossie.sql.internal.OssieTypeSystem#INSTANCE"; // every version since #35
        return "jdbc:calcite:model=" + json + ";caseSensitive=false" + typeSystem;
    }

    private static List<List<Object>> rows(Connection c, String sql) throws SQLException {
        try (Statement st = c.createStatement();
                ResultSet rs = st.executeQuery(sql)) {
            int n = rs.getMetaData().getColumnCount();
            List<List<Object>> rows = new ArrayList<>();
            while (rs.next()) {
                List<Object> row = new ArrayList<>();
                for (int k = 1; k <= n; k++) row.add(rs.getObject(k));
                rows.add(row);
            }
            return rows;
        }
    }

    private static List<List<Object>> rows(OssieResult result) {
        List<List<Object>> rows = new ArrayList<>();
        for (Map<String, Object> r : result.getRecords()) rows.add(new ArrayList<>(r.values()));
        return rows;
    }
}
