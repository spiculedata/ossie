/*
 *   Copyright 2026 Spicule Ltd
 *   Apache License, Version 2.0.
 */
package bi.saiku.ossie.sql.pushdown;

import static org.junit.jupiter.api.Assertions.assertEquals;

import bi.saiku.ossie.sql.OssieEngine;
import java.math.BigDecimal;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.TestInstance;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * Casts of strings with whitespace or other characters around the digits to INTEGER, BIGINT,
 * DECIMAL and DOUBLE. Calcite accepts a value surrounded by characters up to U+0020 (Java's {@code
 * trim}) and rejects any other character, NBSP and other Unicode spaces included. A warehouse may
 * fail where Calcite gives a value, but must never give another value: MySQL and MariaDB returned 0
 * for a string starting with NBSP or another Unicode space, MySQL returned 0 for an integer cast of
 * a string starting with a newline, and both returned 12 for {@code '12'} followed by NBSP.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
public abstract class StringCastWhitespaceContract {

    /** A string, and whether Calcite casts it to 12 (true) or fails (false). */
    private record Input(String text, boolean twelve, boolean required) {}

    private static final List<Input> INPUTS = List.of(
            new Input("12", true, true),
            new Input(" 12 ", true, true),
            new Input("\t12\t", true, true),
            new Input("12\n", true, true),
            new Input("\n12\n", true, false),
            new Input("\u000b12", true, false),
            new Input("\f12", true, false),
            new Input("\r12\r", true, false),
            new Input("\u000112", true, false),
            new Input("12\u000b", true, false),
            new Input("12\r\n", true, false),
            new Input("\u00a012", false, true),
            new Input("12\u00a0", false, true),
            new Input("\u200312", false, true),
            new Input("\u300012", false, true),
            new Input("\u008512", false, true),
            new Input("\u202f12", false, true),
            new Input("12\u2028", false, true),
            new Input("\u180e12", false, true),
            new Input("\ufeff12", false, true),
            new Input("1\u00a02", false, true),
            new Input("\u00a0", false, true));

    private static final List<String> TYPES = List.of("INTEGER", "BIGINT", "DECIMAL(10, 2)", "DOUBLE");

    @TempDir
    Path modelDir;

    protected abstract String jdbcUrl();

    protected String user() {
        return null;
    }

    protected String password() {
        return null;
    }

    /** Column type for the strings; must hold any Unicode character. */
    protected String textColumnType() {
        return "VARCHAR(40)";
    }

    @BeforeAll
    void seed() throws SQLException {
        try (Connection c = DriverManager.getConnection(jdbcUrl(), user(), password())) {
            try (Statement st = c.createStatement()) {
                st.execute("DROP TABLE IF EXISTS ws_vals");
                st.execute("CREATE TABLE ws_vals (id INT, s " + textColumnType() + ")");
            }
            try (PreparedStatement ps = c.prepareStatement("INSERT INTO ws_vals VALUES (?, ?)")) {
                for (int i = 0; i < INPUTS.size(); i++) {
                    ps.setInt(1, i + 1);
                    ps.setString(2, INPUTS.get(i).text());
                    ps.executeUpdate();
                }
            }
        }
    }

    /**
     * Each cast gives Calcite's value (12) or fails; it is never another value. Where {@code
     * required}, it must give exactly Calcite's answer: 12, or an error.
     */
    @ParameterizedTest
    @ValueSource(strings = {"0.3.0.dev0", "0.2.0.dev0"})
    void castsGiveCalcitesValueOrFail(String version) throws Exception {
        String doc = doc(version);
        List<String> failures = new ArrayList<>();
        try (OssieEngine engine = engine(doc);
                Connection factory = DriverManager.getConnection(factoryUrl(doc, version))) {
            for (int i = 0; i < INPUTS.size(); i++) {
                Input input = INPUTS.get(i);
                for (String type : TYPES) {
                    String sql = "SELECT CAST(\"s\" AS " + type + ") FROM \"ws_vals\" WHERE \"id\" = " + (i + 1);
                    check(failures, "executeSql", input, type, () -> first(engine, sql));
                    check(failures, "OssieSchemaFactory", input, type, () -> first(factory, sql));
                }
            }
        }
        assertEquals(List.of(), failures, version);
    }

    private interface Evaluation {
        Object get() throws Exception;
    }

    private static void check(List<String> failures, String path, Input input, String type, Evaluation e) {
        String label = path + " CAST(" + escaped(input.text()) + " AS " + type + ")";
        Object value;
        try {
            value = e.get();
        } catch (Exception ex) {
            if (input.twelve() && input.required()) failures.add(label + " failed: " + ex.getMessage());
            return;
        }
        if (!input.twelve()) {
            failures.add(label + " returned " + value + ", expected an error");
        } else if (value == null || new BigDecimal(value.toString()).compareTo(BigDecimal.valueOf(12)) != 0) {
            failures.add(label + " returned " + value + ", expected 12");
        }
    }

    private static String escaped(String text) {
        StringBuilder b = new StringBuilder("'");
        for (char ch : text.toCharArray()) {
            if (ch >= 0x20 && ch < 0x7f) b.append(ch);
            else b.append(String.format("\\u%04x", (int) ch));
        }
        return b.append('\'').toString();
    }

    private static Object first(OssieEngine engine, String sql) throws Exception {
        return engine.executeSql(sql).getRecords().get(0).values().iterator().next();
    }

    private static Object first(Connection c, String sql) throws SQLException {
        try (Statement st = c.createStatement();
                ResultSet rs = st.executeQuery(sql)) {
            rs.next();
            return rs.getObject(1);
        }
    }

    private static String doc(String version) {
        if (version.startsWith("0.3")) {
            return "version: 0.3.0.dev0\nname: Ws\ndatasets:\n- name: ws_vals\n  source: ws_vals\n"
                    + "  primary_key: [id]\n  fields:\n  - {name: id, expression: {sql: \"id\"}}\n"
                    + "  - {name: s, expression: {sql: \"s\"}}\n";
        }
        return "version: 0.2.0.dev0\nsemantic_model:\n- name: Ws\n  datasets:\n  - name: ws_vals\n"
                + "    source: ws_vals\n    primary_key: [id]\n    fields:\n"
                + "    - name: id\n      expression: {dialects: [{dialect: ANSI_SQL, expression: id}]}\n"
                + "    - name: s\n      expression: {dialects: [{dialect: ANSI_SQL, expression: s}]}\n";
    }

    private OssieEngine engine(String doc) throws Exception {
        return OssieEngine.builder()
                .semanticModelYaml(doc)
                .jdbcUrl(jdbcUrl())
                .credentials(user(), password())
                .build();
    }

    private String factoryUrl(String doc, String version) throws Exception {
        Path yaml = Files.writeString(Files.createTempFile(modelDir, "ws-", ".yaml"), doc);
        String credentials =
                user() == null ? "" : ",\"jdbcUser\":\"" + user() + "\",\"jdbcPassword\":\"" + password() + "\"";
        String model = "{\"version\":\"1.0\",\"defaultSchema\":\"Ws\",\"schemas\":[{\"name\":\"Ws\","
                + "\"type\":\"custom\",\"factory\":\"bi.saiku.ossie.sql.internal.OssieSchemaFactory\","
                + "\"operand\":{\"ossieYaml\":\"" + yaml + "\",\"jdbcUrl\":\"" + jdbcUrl() + "\"" + credentials
                + "}}]}";
        Path json = Files.writeString(Files.createTempFile(modelDir, "ws-", ".json"), model);
        String typeSystem =
                version.startsWith("0.3") ? ";typeSystem=bi.saiku.ossie.sql.internal.OssieTypeSystem#INSTANCE" : "";
        return "jdbc:calcite:model=" + json + ";caseSensitive=false" + typeSystem;
    }
}
