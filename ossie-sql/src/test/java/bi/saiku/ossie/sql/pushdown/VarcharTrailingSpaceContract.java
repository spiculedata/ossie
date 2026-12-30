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

    @TempDir
    Path modelDir;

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

    private static String doc(String version) {
        if (version.startsWith("0.3")) {
            return "version: 0.3.0.dev0\nname: Vt\ndatasets:\n"
                    + "- name: vt_vals\n  source: vt_vals\n  primary_key: [id]\n  fields:\n"
                    + "  - {name: id, expression: {sql: \"id\"}}\n  - {name: v, expression: {sql: \"v\"}}\n"
                    + "  - {name: w, expression: {sql: \"w\"}}\n";
        }
        return "version: 0.2.0.dev0\nsemantic_model:\n- name: Vt\n  datasets:\n"
                + "  - name: vt_vals\n    source: vt_vals\n    primary_key: [id]\n    fields:\n"
                + "    - name: id\n      expression: {dialects: [{dialect: ANSI_SQL, expression: id}]}\n"
                + "    - name: v\n      expression: {dialects: [{dialect: ANSI_SQL, expression: v}]}\n"
                + "    - name: w\n      expression: {dialects: [{dialect: ANSI_SQL, expression: w}]}\n";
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
