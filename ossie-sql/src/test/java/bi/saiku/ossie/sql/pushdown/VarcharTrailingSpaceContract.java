/*
 *   Copyright 2026 Spicule Ltd
 *   Apache License, Version 2.0.
 */
package bi.saiku.ossie.sql.pushdown;

import static org.junit.jupiter.api.Assertions.assertEquals;

import bi.saiku.ossie.sql.OssieEngine;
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
 * Trailing spaces in a {@code VARCHAR} value count in comparisons, as in Calcite, on every
 * warehouse and path, also where the column's collation pads with spaces (MariaDB's defaults,
 * MySQL's {@code utf8mb4_bin}), under which {@code 'abc' = 'abc  '} holds.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
public abstract class VarcharTrailingSpaceContract {

    /** {@code [WHERE condition on vt_vals, ids it keeps]}. Rows: 'abc', 'abc  ', 'abd', NULL. */
    private static final Object[][] FILTERS = {
        {"\"v\" = 'abc'", List.of(1)},
        {"\"v\" = 'abc '", List.of()},
        {"\"v\" = 'abc  '", List.of(2)},
        {"'abc' = \"v\"", List.of(1)},
        {"\"v\" <> 'abc'", List.of(2, 3)},
        {"\"v\" IN ('abc', 'x')", List.of(1)},
        {"\"v\" IN ('abc  ', 'x')", List.of(2)},
        {"\"v\" NOT IN ('abc', 'x')", List.of(2, 3)},
        {"\"v\" < 'abc '", List.of(1)},
        {"\"v\" <= 'abc'", List.of(1)},
        {"\"v\" > 'abc'", List.of(2, 3)},
        {"\"v\" >= 'abc  '", List.of(2, 3)},
        {"\"v\" BETWEEN 'abc ' AND 'abd'", List.of(2, 3)},
        {"\"v\" = \"w\"", List.of(1)},
        {"\"v\" IS NOT DISTINCT FROM 'abc'", List.of(1)},
        {"\"v\" IS DISTINCT FROM 'abc'", List.of(2, 3, 4)},
        {"UPPER(\"v\") = 'ABC'", List.of(1)},
        {"\"v\" || '' = 'abc'", List.of(1)},
        {"\"v\" LIKE 'abc'", List.of(1)},
        {"\"v\" LIKE 'abc%'", List.of(1, 2)},
        {"CASE WHEN \"v\" = 'abc' THEN 1 ELSE 0 END = 1", List.of(1)},
    };

    /**
     * {@code [WHERE condition on vt_coll, ids it keeps, whether only for a PAD SPACE collation]}, on
     * MySQL and MariaDB. Rows: 'ß', 'ss', 'é', 'e' + U+0301, 'Abc ', 'abc' + TAB, 'abc'. Each keeps
     * the same rows under Calcite's binary comparison and under the column's collation, unless the
     * two strings differ only by trailing characters: there Calcite's rule (a proper prefix is
     * smaller) decides. A case- or accent-insensitive collation must not make the length decide.
     */
    private static final Object[][] COLLATION_FILTERS = {
        {"\"v\" < 'ss' AND \"id\" IN (1, 2)", List.of(), false},
        {"\"v\" > 'é' AND \"id\" IN (3, 4)", List.of(), false},
        {"\"v\" <= 'abc' AND \"id\" IN (5, 7)", List.of(5, 7), true},
        {"\"v\" > 'abc' AND \"id\" IN (5, 7)", List.of(), true},
        {"\"v\" > 'abc' AND \"id\" IN (6, 7)", List.of(6), false},
        {"\"v\" >= 'abc' AND \"id\" IN (6, 7)", List.of(6, 7), false},
        {"\"v\" < 'abc' AND \"id\" IN (6, 7)", List.of(), false},
        {"\"v\" <= 'abc' AND \"id\" IN (6, 7)", List.of(7), false},
        {"\"v\" BETWEEN 'abc' AND 'abc ' AND \"id\" IN (6, 7)", List.of(6, 7), false},
        {"'abc' < \"v\" AND \"id\" IN (6, 7)", List.of(6), false},
        {"\"v\" = 'abc' AND \"id\" IN (6, 7)", List.of(7), false},
        {"\"v\" <> 'abc' AND \"id\" IN (6, 7)", List.of(6), false},
        {"\"v\" < 'abc ' AND \"id\" IN (6, 7)", List.of(6, 7), false},
        {"\"v\" >= 'abc ' AND \"id\" IN (6, 7)", List.of(), false},
        {"\"v\" > 'ab' AND \"id\" IN (6, 7)", List.of(6, 7), false},
        {"\"v\" BETWEEN 'ab' AND 'abc' AND \"id\" IN (6, 7)", List.of(7), false},
    };

    /**
     * {@code [WHERE condition on vt_l1 with {c} for the column, ids it keeps]}, on MySQL and MariaDB
     * columns of another character set than the connection's (latin1_bin, latin1's default
     * collation, CHAR(6) latin1_bin). Rows: 'Ã', 'é', 'é' + TAB, 'caf', 'café', 'café' + TAB, 'Ã©'
     * (UTF-8 'é' stored as latin1). Whether one string begins the other is decided on characters,
     * not on bytes in two encodings.
     */
    private static final Object[][] CHARSET_FILTERS = {
        {"{c} < 'é' AND \"id\" IN (1, 7)", List.of(1, 7)},
        {"{c} > 'é' AND \"id\" IN (1, 7)", List.of()},
        {"{c} >= 'Ã' AND \"id\" IN (1, 7)", List.of(1, 7)},
        {"{c} = 'é' AND \"id\" IN (2, 7)", List.of(2)},
        {"{c} < 'é\t' AND \"id\" IN (2, 3)", List.of(2)},
        {"{c} > 'café' AND \"id\" IN (5, 6)", List.of(6)},
        {"{c} <= 'café' AND \"id\" IN (4, 5, 6)", List.of(4, 5)},
        {"{c} BETWEEN 'café' AND 'café ' AND \"id\" IN (5, 6)", List.of(5, 6)},
    };

    @TempDir
    Path modelDir;

    /** The types of vt_l1's columns l0, l1 and lc: MySQL and MariaDB test latin1 columns. */
    protected List<String> otherCharsetTypes() {
        return List.of("VARCHAR(10)", "VARCHAR(10)", "CHAR(6)");
    }

    /** Whether {@link #COLLATION_FILTERS} run: MySQL and MariaDB, whose collations are tested. */
    protected boolean testsCollation() {
        return false;
    }

    /** Whether the column's collation pads with spaces (MariaDB's defaults, MySQL's utf8mb4_bin). */
    protected boolean padsSpaces() {
        return false;
    }

    protected abstract String jdbcUrl();

    protected String user() {
        return null;
    }

    protected String password() {
        return null;
    }

    /** The type of the compared columns. */
    protected String varcharType() {
        return "VARCHAR(10)";
    }

    @BeforeAll
    void seed() throws SQLException {
        try (Connection c = DriverManager.getConnection(jdbcUrl(), user(), password());
                Statement st = c.createStatement()) {
            st.execute("DROP TABLE IF EXISTS vt_vals");
            st.execute("CREATE TABLE vt_vals (id INT PRIMARY KEY, v " + varcharType() + ", w " + varcharType() + ")");
            st.execute("INSERT INTO vt_vals VALUES (1, 'abc', 'abc'), (2, 'abc  ', 'abc'), (3, 'abd', 'abc'),"
                    + " (4, NULL, 'abc')");
            st.execute("DROP TABLE IF EXISTS vt_coll");
            st.execute("CREATE TABLE vt_coll (id INT PRIMARY KEY, v " + varcharType() + ")");
            List<String> values = List.of("ß", "ss", "é", "e\u0301", "Abc ", "abc\t", "abc");
            try (java.sql.PreparedStatement ps = c.prepareStatement("INSERT INTO vt_coll VALUES (?, ?)")) {
                for (int i = 0; i < values.size(); i++) {
                    ps.setInt(1, i + 1);
                    ps.setString(2, values.get(i));
                    ps.executeUpdate();
                }
            }
            List<String> types = otherCharsetTypes();
            st.execute("DROP TABLE IF EXISTS vt_l1");
            st.execute("CREATE TABLE vt_l1 (id INT PRIMARY KEY, l0 " + types.get(0) + ", l1 " + types.get(1) + ", lc "
                    + types.get(2) + ")");
            List<String> latin1 = List.of("Ã", "é", "é\t", "caf", "café", "café\t", "Ã©");
            try (java.sql.PreparedStatement ps = c.prepareStatement("INSERT INTO vt_l1 VALUES (?, ?, ?, ?)")) {
                for (int i = 0; i < latin1.size(); i++) {
                    ps.setInt(1, i + 1);
                    for (int k = 2; k <= 4; k++) ps.setString(k, latin1.get(i));
                    ps.executeUpdate();
                }
            }
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"0.3.0.dev0", "0.2.0.dev0"})
    void trailingSpacesCountInComparisons(String version) throws Exception {
        String doc = doc(version);
        List<String> failures = new ArrayList<>();
        try (OssieEngine engine = OssieEngine.builder()
                        .semanticModelYaml(doc)
                        .jdbcUrl(jdbcUrl())
                        .credentials(user(), password())
                        .build();
                Connection factory = DriverManager.getConnection(factoryUrl(doc, version))) {
            for (Object[] f : FILTERS) {
                String sql = "SELECT \"id\" FROM \"vt_vals\" WHERE " + f[0] + " ORDER BY 1";
                List<Integer> viaEngine = new ArrayList<>();
                for (Map<String, Object> row : engine.executeSql(sql).getRecords())
                    viaEngine.add(((Number) row.values().iterator().next()).intValue());
                List<Integer> viaFactory = new ArrayList<>();
                try (Statement st = factory.createStatement();
                        ResultSet rs = st.executeQuery(sql)) {
                    while (rs.next()) viaFactory.add(rs.getInt(1));
                }
                if (!f[1].equals(viaEngine)) failures.add("executeSql WHERE " + f[0] + " -> " + viaEngine);
                if (!f[1].equals(viaFactory)) failures.add("OssieSchemaFactory WHERE " + f[0] + " -> " + viaFactory);
            }
        }
        assertEquals(List.of(), failures, version);
    }

    @ParameterizedTest
    @ValueSource(strings = {"0.3.0.dev0", "0.2.0.dev0"})
    void collationDecidesOnlyBeyondTrailingCharacters(String version) throws Exception {
        org.junit.jupiter.api.Assumptions.assumeTrue(testsCollation(), "collations tested on MySQL and MariaDB");
        String doc = doc(version);
        List<String> failures = new ArrayList<>();
        try (OssieEngine engine = OssieEngine.builder()
                        .semanticModelYaml(doc)
                        .jdbcUrl(jdbcUrl())
                        .credentials(user(), password())
                        .build();
                Connection factory = DriverManager.getConnection(factoryUrl(doc, version))) {
            for (Object[] f : COLLATION_FILTERS) {
                if ((Boolean) f[2] && !padsSpaces()) continue;
                check(engine, factory, "vt_coll", (String) f[0], f[1], failures);
            }
            for (Object[] f : CHARSET_FILTERS) {
                for (String column : List.of("l0", "l1", "lc")) {
                    String where = ((String) f[0]).replace("{c}", "\"" + column + "\"");
                    check(engine, factory, "vt_l1", where, f[1], failures);
                }
            }
        }
        assertEquals(List.of(), failures, version);
    }

    private static void check(
            OssieEngine engine, Connection factory, String table, String where, Object expected, List<String> failures)
            throws Exception {
        String sql = "SELECT \"id\" FROM \"" + table + "\" WHERE " + where + " ORDER BY 1";
        List<Integer> viaEngine = new ArrayList<>();
        for (Map<String, Object> row : engine.executeSql(sql).getRecords())
            viaEngine.add(((Number) row.values().iterator().next()).intValue());
        List<Integer> viaFactory = new ArrayList<>();
        try (Statement st = factory.createStatement();
                ResultSet rs = st.executeQuery(sql)) {
            while (rs.next()) viaFactory.add(rs.getInt(1));
        }
        String label = where.replace("\t", "\\t");
        if (!expected.equals(viaEngine)) failures.add("executeSql WHERE " + label + " -> " + viaEngine);
        if (!expected.equals(viaFactory)) failures.add("OssieSchemaFactory WHERE " + label + " -> " + viaFactory);
    }

    private static String doc(String version) {
        if (version.startsWith("0.3")) {
            return "version: 0.3.0.dev0\nname: Vt\ndatasets:\n"
                    + "- name: vt_vals\n  source: vt_vals\n  primary_key: [id]\n  fields:\n"
                    + "  - {name: id, expression: {sql: \"id\"}}\n  - {name: v, expression: {sql: \"v\"}}\n"
                    + "  - {name: w, expression: {sql: \"w\"}}\n"
                    + "- name: vt_coll\n  source: vt_coll\n  primary_key: [id]\n  fields:\n"
                    + "  - {name: id, expression: {sql: \"id\"}}\n  - {name: v, expression: {sql: \"v\"}}\n"
                    + "- name: vt_l1\n  source: vt_l1\n  primary_key: [id]\n  fields:\n"
                    + "  - {name: id, expression: {sql: \"id\"}}\n  - {name: l0, expression: {sql: \"l0\"}}\n"
                    + "  - {name: l1, expression: {sql: \"l1\"}}\n  - {name: lc, expression: {sql: \"lc\"}}\n";
        }
        return "version: 0.2.0.dev0\nsemantic_model:\n- name: Vt\n  datasets:\n"
                + "  - name: vt_vals\n    source: vt_vals\n    primary_key: [id]\n    fields:\n"
                + "    - name: id\n      expression: {dialects: [{dialect: ANSI_SQL, expression: id}]}\n"
                + "    - name: v\n      expression: {dialects: [{dialect: ANSI_SQL, expression: v}]}\n"
                + "    - name: w\n      expression: {dialects: [{dialect: ANSI_SQL, expression: w}]}\n"
                + "  - name: vt_coll\n    source: vt_coll\n    primary_key: [id]\n    fields:\n"
                + "    - name: id\n      expression: {dialects: [{dialect: ANSI_SQL, expression: id}]}\n"
                + "    - name: v\n      expression: {dialects: [{dialect: ANSI_SQL, expression: v}]}\n"
                + "  - name: vt_l1\n    source: vt_l1\n    primary_key: [id]\n    fields:\n"
                + "    - name: id\n      expression: {dialects: [{dialect: ANSI_SQL, expression: id}]}\n"
                + "    - name: l0\n      expression: {dialects: [{dialect: ANSI_SQL, expression: l0}]}\n"
                + "    - name: l1\n      expression: {dialects: [{dialect: ANSI_SQL, expression: l1}]}\n"
                + "    - name: lc\n      expression: {dialects: [{dialect: ANSI_SQL, expression: lc}]}\n";
    }

    private String factoryUrl(String doc, String version) throws Exception {
        Path yaml = Files.writeString(Files.createTempFile(modelDir, "vt-", ".yaml"), doc);
        String credentials =
                user() == null ? "" : ",\"jdbcUser\":\"" + user() + "\",\"jdbcPassword\":\"" + password() + "\"";
        String model = "{\"version\":\"1.0\",\"defaultSchema\":\"Vt\",\"schemas\":[{\"name\":\"Vt\","
                + "\"type\":\"custom\",\"factory\":\"bi.saiku.ossie.sql.internal.OssieSchemaFactory\","
                + "\"operand\":{\"ossieYaml\":\"" + yaml + "\",\"jdbcUrl\":\"" + jdbcUrl() + "\"" + credentials
                + "}}]}";
        Path json = Files.writeString(Files.createTempFile(modelDir, "vt-", ".json"), model);
        String typeSystem =
                version.startsWith("0.3") ? ";typeSystem=bi.saiku.ossie.sql.internal.OssieTypeSystem#INSTANCE" : "";
        return "jdbc:calcite:model=" + json + ";caseSensitive=false" + typeSystem;
    }
}
