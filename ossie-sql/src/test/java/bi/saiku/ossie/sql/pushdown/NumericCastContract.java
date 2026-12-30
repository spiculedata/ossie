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
import java.util.Locale;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.TestInstance;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * Casts whose Calcite result is an error or a value the warehouse cannot hold. A warehouse may fail
 * where Calcite gives a value it cannot represent (NaN, Infinity), but must never give another
 * value: MySQL and MariaDB clamp an out-of-range DECIMAL to its largest value and {@code '1e400'} to
 * the largest DOUBLE, Postgres reads {@code '0x1A'} and {@code '1_000'} as numbers, DuckDB reads
 * {@code '1_000'} as a DECIMAL or DOUBLE and {@code 'inf'} as infinity.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
public abstract class NumericCastContract {

    private static final String ERR = "ERR";

    private static final List<String> TYPES = List.of("INTEGER", "BIGINT", "DECIMAL(10, 2)", "DOUBLE", "REAL");

    /** A string and Calcite's cast of it to each of {@link #TYPES} ({@link #ERR}: Calcite fails). */
    private record StringCase(String text, String... results) {}

    private static final List<StringCase> STRINGS = List.of(
            new StringCase("0x1A", ERR, ERR, ERR, ERR, ERR),
            new StringCase("1_000", ERR, ERR, ERR, ERR, ERR),
            new StringCase("1_000.5", ERR, ERR, ERR, ERR, ERR),
            new StringCase("0o17", ERR, ERR, ERR, ERR, ERR),
            new StringCase("0b101", ERR, ERR, ERR, ERR, ERR),
            new StringCase("inf", ERR, ERR, ERR, ERR, ERR),
            new StringCase("NaN", ERR, ERR, ERR, "NaN", "NaN"),
            new StringCase("Infinity", ERR, ERR, ERR, "Infinity", "Infinity"),
            new StringCase("-Infinity", ERR, ERR, ERR, "-Infinity", "-Infinity"),
            new StringCase("1e400", ERR, ERR, ERR, "Infinity", "Infinity"),
            new StringCase("-1e400", ERR, ERR, ERR, "-Infinity", "-Infinity"),
            new StringCase("3.4e39", ERR, ERR, ERR, "3.4E39", "Infinity"),
            new StringCase("123456789", "123456789", "123456789", ERR, "1.23456789E8", "1.2345679E8"),
            new StringCase("-123456789", "-123456789", "-123456789", ERR, "-1.23456789E8", "-1.2345679E8"),
            new StringCase("9223372036854775808", ERR, ERR, ERR, "9.223372036854776E18", "9.223372E18"),
            new StringCase("99999999.99", ERR, ERR, "99999999.99", "9.999999999E7", "1.0E8"),
            new StringCase("1e-400", ERR, ERR, "0.00", "~0.0", "~0.0"),
            new StringCase(" 12 ", "12", "12", "12.00", "12.0", "12.0"),
            // Calcite truncates a string's extra places toward zero
            new StringCase("12345678.999", ERR, ERR, "12345678.99", "1.2345678999E7", "1.2345679E7"),
            new StringCase("-1.999", ERR, ERR, "-1.99", "-1.999", "-1.999"),
            new StringCase("18446744073709551615", ERR, ERR, ERR, "1.8446744073709552E19", "1.8446744E19"));

    /** {@code [expression over num_vals row 1, Calcite's result]}. */
    private static final String[][] NUMBERS = {
        {"CAST(\"d\" AS DECIMAL(5, 2))", ERR},
        {"CAST(-\"d\" AS DECIMAL(5, 2))", ERR},
        {"CAST(\"d\" AS DECIMAL(7, 2))", "12345.67"},
        {"CAST(\"f\" AS DECIMAL(5, 2))", ERR},
        {"CAST(\"b\" AS DECIMAL(10, 2))", ERR},
        {"CAST(\"i\" AS DECIMAL(5, 2))", ERR},
        {"CAST(\"i\" AS DECIMAL(8, 2))", "123456.00"},
        // numbers narrowed to an integer type they do not fit
        {"CAST(\"u\" AS BIGINT)", ERR},
        {"CAST(\"u\" AS INTEGER)", ERR},
        {"CAST(\"u\" AS DECIMAL(19, 0))", ERR},
        {"CAST(\"b\" AS INTEGER)", ERR},
        {"CAST(\"f\" AS INTEGER)", ERR},
        {"CAST(\"f\" AS BIGINT)", "10000000000"},
        {"CAST(\"d\" * 10 AS SMALLINT)", ERR},
        {"CAST(\"i\" - 111111 AS INTEGER)", "12345"},
        {"CAST(-\"u\" AS BIGINT)", ERR},
        // Calcite truncates toward zero when a cast drops places
        {"CAST(\"x\" AS DECIMAL(5, 2))", "123.45"},
        {"CAST(-\"x\" AS DECIMAL(5, 2))", "-123.45"},
        {"CAST(\"x\" AS INTEGER)", "123"},
        {"CAST(\"d\" AS INTEGER)", "12345"},
        {"CAST(-\"d\" AS INTEGER)", "-12345"},
        {"CAST(\"d\" AS BIGINT)", "12345"},
        {"CAST(\"y\" AS INTEGER)", "-2"},
        {"CAST(-\"y\" AS BIGINT)", "2"},
        {"CAST(\"y\" AS DECIMAL(5, 1))", "-2.7"},
        {"CAST(\"x\" * 2 AS DECIMAL(6, 2))", "246.91"},
        {"CAST(\"x\" / 7 AS DECIMAL(6, 2))", "17.63"},
        {"CAST(\"f\" / 3 AS DECIMAL(15, 2))", "3333333333.33"},
        {"CAST(2.5 AS BIGINT)", "2"},
        {"CAST(-2.5 AS BIGINT)", "-2"},
        {"CAST(2.7 AS INTEGER)", "2"},
        // larger than BIGINT, with a fraction
        {"CAST(\"z\" AS BIGINT)", ERR},
        {"CAST(\"z\" * 1 AS BIGINT)", ERR},
        {"CAST(\"f\" * 1e10 AS BIGINT)", ERR},
        // a DOUBLE is truncated in its shortest decimal form (0.29, not 0.28999999999999998)
        {"CAST(\"g\" AS DECIMAL(8, 2))", "0.29"},
        {"CAST(-\"g\" AS DECIMAL(8, 2))", "-0.29"},
        {"CAST(\"h\" AS DECIMAL(8, 2))", "4.35"},
        {"CAST(\"g\" AS DECIMAL(8, 1))", "0.2"},
        {"CAST(\"h\" + \"h\" AS DECIMAL(8, 2))", "8.7"},
        {"CAST(\"g\" * 100 AS INTEGER)", "28"},
        {"CASE WHEN CAST(\"h\" AS DECIMAL(8, 2)) IN (0.57, 4.35) THEN 1 ELSE 0 END", "1"},
        {"CAST(\"k\" / 3 AS DECIMAL(8, 3))", "0.19"},
        {"CAST(\"k\" / 3 * 100 AS INTEGER)", "19"},
        // a DECIMAL(38, 0) holds 38 digits, not more
        {"CAST(\"f\" * 1e40 AS DECIMAL(38, 0))", ERR},
        {"CAST(-\"f\" * 1e28 AS DECIMAL(38, 0))", ERR},
        {"CAST(\"z\" * \"z\" AS DECIMAL(38, 0))", ERR},
        // arithmetic narrowed to a DECIMAL it does not fit
        {"CAST(\"b\" * 10 AS DECIMAL(12, 2))", ERR},
        {"CAST(\"d\" * \"d\" AS DECIMAL(10, 2))", ERR},
        {"CAST(\"f\" + 1 AS DECIMAL(10, 2))", ERR},
        {"CAST(\"d\" + 1 AS DECIMAL(7, 2))", "12346.67"},
        {"\"d\" * \"d\"", "~152415567.7489"},
        {"\"d\" * \"d\" * \"d\" * \"d\"", "~23230505292219525.81345121"},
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

    /** Whether the warehouse runs CAST(... AS REAL) (MariaDB's CAST has no FLOAT: a syntax error). */
    protected boolean castsToReal() {
        return true;
    }

    /** A DECIMAL(20, 0) column holding 2^64 - 1 (MySQL / MariaDB: DECIMAL(20, 0) UNSIGNED). */
    protected String wideDecimalType() {
        return "DECIMAL(20, 0)";
    }

    /**
     * Whether a string with an exponent casts to a DECIMAL. MySQL, MariaDB and DuckDB cast a
     * DECIMAL from the string's digits (their own casts round), so one with an exponent fails
     * there, with a clear error, rather than return a rounded value.
     */
    protected boolean castsExponentToDecimal() {
        return true;
    }

    protected String doubleType() {
        return "DOUBLE";
    }

    @BeforeAll
    void seed() throws SQLException {
        try (Connection c = DriverManager.getConnection(jdbcUrl(), user(), password());
                Statement st = c.createStatement()) {
            st.execute("DROP TABLE IF EXISTS edge_vals");
            st.execute("CREATE TABLE edge_vals (id INT, s VARCHAR(40))");
            st.execute("DROP TABLE IF EXISTS num_vals");
            st.execute("CREATE TABLE num_vals (id INT, d DECIMAL(10, 2), f " + doubleType() + ", b BIGINT, i INT, u "
                    + wideDecimalType() + ", x DECIMAL(10, 3), y " + doubleType() + ", z DECIMAL(25, 2), g "
                    + doubleType()
                    + ", h " + doubleType() + ", k DECIMAL(10, 2))");
            st.execute("INSERT INTO num_vals VALUES (1, 12345.67, 1e10, 99999999999, 123456, 18446744073709551615,"
                    + " 123.456, -2.75, 100000000000000000000.25, 0.29, 4.35, 0.57)");
            try (PreparedStatement ps = c.prepareStatement("INSERT INTO edge_vals VALUES (?, ?)")) {
                for (int i = 0; i < STRINGS.size(); i++) {
                    ps.setInt(1, i + 1);
                    ps.setString(2, STRINGS.get(i).text());
                    ps.executeUpdate();
                }
            }
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"0.3.0.dev0", "0.2.0.dev0"})
    void castsGiveCalcitesValueOrFail(String version) throws Exception {
        String doc = doc(version);
        List<String> failures = new ArrayList<>();
        try (OssieEngine engine = OssieEngine.builder()
                        .semanticModelYaml(doc)
                        .jdbcUrl(jdbcUrl())
                        .credentials(user(), password())
                        .build();
                Connection factory = DriverManager.getConnection(factoryUrl(doc, version))) {
            for (int i = 0; i < STRINGS.size(); i++) {
                StringCase c = STRINGS.get(i);
                for (int t = 0; t < TYPES.size(); t++) {
                    String sql =
                            "SELECT CAST(\"s\" AS " + TYPES.get(t) + ") FROM \"edge_vals\" WHERE \"id\" = " + (i + 1);
                    String label = "CAST('" + c.text() + "' AS " + TYPES.get(t) + ")";
                    String result = c.results()[t];
                    boolean exponentFails = TYPES.get(t).startsWith("DECIMAL")
                            && c.text().toLowerCase(Locale.ROOT).contains("e")
                            && !castsExponentToDecimal();
                    String expected = exponentFails && !result.equals(ERR) ? "~" + result : result;
                    check(failures, "executeSql " + label, expected, TYPES.get(t), () -> first(engine, sql));
                    check(failures, "factory " + label, expected, TYPES.get(t), () -> first(factory, sql));
                }
            }
            for (String[] n : NUMBERS) {
                String sql = "SELECT " + n[0] + " FROM \"num_vals\" WHERE \"id\" = 1";
                check(failures, "executeSql " + n[0], n[1], "DECIMAL", () -> first(engine, sql));
                check(failures, "factory " + n[0], n[1], "DECIMAL", () -> first(factory, sql));
            }
        }
        assertEquals(List.of(), failures, version);
    }

    /** {@code [query, Calcite's result]}: casts over a UNION and of bind parameters, on the factory path. */
    private static final Object[][] QUERIES = {
        {
            "SELECT CAST(\"v\" AS BIGINT) FROM (SELECT \"z\" AS \"v\" FROM \"num_vals\""
                    + " UNION ALL SELECT CAST(1 AS DECIMAL(25, 2)) FROM (VALUES (1))) ORDER BY 1 DESC",
            null,
            ERR
        },
        {
            "SELECT CAST(\"v\" AS INTEGER) FROM (SELECT \"x\" AS \"v\" FROM \"num_vals\""
                    + " UNION ALL SELECT CAST(-1.5 AS DECIMAL(10, 3)) FROM (VALUES (1))) ORDER BY 1 DESC",
            null,
            "123"
        },
        {
            "SELECT CAST(\"x\" + CAST(? AS DECIMAL(10, 3)) AS INTEGER) FROM \"num_vals\" WHERE \"id\" = 1",
            new BigDecimal("0.1"),
            "123"
        },
        {
            "SELECT CAST(\"x\" * CAST(? AS DECIMAL(10, 3)) AS DECIMAL(8, 2)) FROM \"num_vals\" WHERE \"id\" = 1",
            new BigDecimal("-1"),
            "-123.45"
        },
    };

    @ParameterizedTest
    @ValueSource(strings = {"0.3.0.dev0", "0.2.0.dev0"})
    void unionsAndParametersGiveCalcitesValueOrFail(String version) throws Exception {
        List<String> failures = new ArrayList<>();
        try (Connection factory = DriverManager.getConnection(factoryUrl(doc(version), version))) {
            for (Object[] q : QUERIES) {
                String sql = (String) q[0];
                check(failures, "factory " + sql, (String) q[2], "DECIMAL", () -> {
                    try (PreparedStatement ps = factory.prepareStatement(sql)) {
                        if (q[1] != null) ps.setBigDecimal(1, (BigDecimal) q[1]);
                        try (ResultSet rs = ps.executeQuery()) {
                            rs.next();
                            return rs.getObject(1);
                        }
                    }
                });
            }
        }
        assertEquals(List.of(), failures, version);
    }

    private interface Evaluation {
        Object get() throws Exception;
    }

    private void check(List<String> failures, String label, String result, String type, Evaluation e) {
        // "~": the warehouse may fail (a value it cannot hold, an underflow or overflow it reports)
        boolean mayFail = result.startsWith("~")
                || result.contains("Infinity")
                || result.equals("NaN")
                || (type.equals("REAL") && !castsToReal());
        String expected = result.startsWith("~") ? result.substring(1) : result;
        Object value;
        try {
            value = e.get();
        } catch (Exception ex) {
            if (!expected.equals(ERR) && !mayFail) failures.add(label + " failed: " + rootMessage(ex));
            return;
        }
        if (expected.equals(ERR)) {
            failures.add(label + " returned " + value + ", expected an error");
        } else if (!same(expected, value, type)) {
            failures.add(label + " returned " + value + ", expected " + expected);
        }
    }

    private static boolean same(String expected, Object value, String type) {
        if (value == null) return false;
        if (type.equals("REAL") || type.equals("DOUBLE")) {
            double e = Double.parseDouble(expected);
            double v = Double.parseDouble(value.toString());
            if (Double.isNaN(e)) return Double.isNaN(v);
            return type.equals("REAL") ? (float) e == (float) v : e == v;
        }
        return new BigDecimal(expected).compareTo(new BigDecimal(value.toString())) == 0;
    }

    private static String rootMessage(Throwable e) {
        Throwable t = e;
        while (t.getCause() != null) t = t.getCause();
        return String.valueOf(t.getMessage()).lines().findFirst().orElse("");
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
            return "version: 0.3.0.dev0\nname: Nc\ndatasets:\n"
                    + "- name: edge_vals\n  source: edge_vals\n  primary_key: [id]\n  fields:\n"
                    + "  - {name: id, expression: {sql: \"id\"}}\n  - {name: s, expression: {sql: \"s\"}}\n"
                    + "- name: num_vals\n  source: num_vals\n  primary_key: [id]\n  fields:\n"
                    + "  - {name: id, expression: {sql: \"id\"}}\n  - {name: d, expression: {sql: \"d\"}}\n";
        }
        return "version: 0.2.0.dev0\nsemantic_model:\n- name: Nc\n  datasets:\n"
                + "  - name: edge_vals\n    source: edge_vals\n    primary_key: [id]\n    fields:\n"
                + "    - name: id\n      expression: {dialects: [{dialect: ANSI_SQL, expression: id}]}\n"
                + "    - name: s\n      expression: {dialects: [{dialect: ANSI_SQL, expression: s}]}\n"
                + "  - name: num_vals\n    source: num_vals\n    primary_key: [id]\n    fields:\n"
                + "    - name: id\n      expression: {dialects: [{dialect: ANSI_SQL, expression: id}]}\n"
                + "    - name: d\n      expression: {dialects: [{dialect: ANSI_SQL, expression: d}]}\n";
    }

    private String factoryUrl(String doc, String version) throws Exception {
        Path yaml = Files.writeString(Files.createTempFile(modelDir, "nc-", ".yaml"), doc);
        String credentials =
                user() == null ? "" : ",\"jdbcUser\":\"" + user() + "\",\"jdbcPassword\":\"" + password() + "\"";
        String model = "{\"version\":\"1.0\",\"defaultSchema\":\"Nc\",\"schemas\":[{\"name\":\"Nc\","
                + "\"type\":\"custom\",\"factory\":\"bi.saiku.ossie.sql.internal.OssieSchemaFactory\","
                + "\"operand\":{\"ossieYaml\":\"" + yaml + "\",\"jdbcUrl\":\"" + jdbcUrl() + "\"" + credentials
                + "}}]}";
        Path json = Files.writeString(Files.createTempFile(modelDir, "nc-", ".json"), model);
        String typeSystem =
                version.startsWith("0.3") ? ";typeSystem=bi.saiku.ossie.sql.internal.OssieTypeSystem#INSTANCE" : "";
        return "jdbc:calcite:model=" + json + ";caseSensitive=false" + typeSystem;
    }
}
