/*
 *   Copyright 2026 Spicule Ltd
 *   Apache License, Version 2.0.
 */
package bi.saiku.ossie.sql.pushdown;

import static org.junit.jupiter.api.Assertions.assertEquals;

import bi.saiku.ossie.OssieYamlReader;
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
import java.util.Arrays;
import java.util.List;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.TestInstance;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * A bound parameter gives the exact value of the expression it is used in, or the statement fails
 * with a clear error: Calcite gives {@code ?} the type of the value it meets ({@code b + ?} is
 * BIGINT), and a bound value that does not fit that type must not be rounded or truncated to it.
 * Comparisons with a parameter stay exact. Runs through {@link OssieEngine#openConnection} and an
 * {@code OssieSchemaFactory} connection, for 0.3 and legacy documents.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
public abstract class ParameterFitContract {

    /** Part of the error for a bound value that does not fit its parameter's type. */
    static final String FIT_ERROR = "does not fit";

    /** Calcite 1.41 refuses {@code COALESCE(x, ?)} when it validates the statement (1.42 types it). */
    static final String CALCITE_141_REFUSAL = "Illegal use of dynamic parameter";

    /** {@code [sql, bound value, exact values by id (1, 2, 3)]}. */
    private static final Object[][] VALUES = {
        {"SELECT \"b\" + ? FROM \"pf\" ORDER BY \"id\"", new BigDecimal("1.5"), Arrays.asList("2.5", "3.5", null)},
        {"SELECT \"b\" + ? FROM \"pf\" ORDER BY \"id\"", 1.5d, Arrays.asList("2.5", "3.5", null)},
        {"SELECT \"b\" * ? FROM \"pf\" ORDER BY \"id\"", new BigDecimal("0.5"), Arrays.asList("0.5", "1", null)},
        {"SELECT ? + 0 FROM \"pf\" ORDER BY \"id\"", new BigDecimal("1.5"), Arrays.asList("1.5", "1.5", "1.5")},
        {
            "SELECT CASE WHEN \"id\" = 1 THEN ? ELSE \"b\" END FROM \"pf\" ORDER BY \"id\"",
            new BigDecimal("1.5"),
            Arrays.asList("1.5", "2", null)
        },
        {"SELECT COALESCE(\"b\", ?) FROM \"pf\" ORDER BY \"id\"", new BigDecimal("1.5"), Arrays.asList("1", "2", "1.5")
        },
        {"SELECT COALESCE(\"i\", ?) FROM \"pf\" ORDER BY \"id\"", 1.5d, Arrays.asList("1", "2", "1.5")},
        {"SELECT COALESCE(\"k\", ?) FROM \"pf\" ORDER BY \"id\"", new BigDecimal("1.5"), Arrays.asList("1", "2", "1.5")
        },
        {
            "SELECT COALESCE(\"w2\", ?) FROM \"pf\" ORDER BY \"id\"",
            new BigDecimal("0.125"),
            Arrays.asList("0.12", "-3.5", "0.125")
        },
        {"SELECT \"d\" + ? FROM \"pf\" ORDER BY \"id\"", new BigDecimal("0.125"), Arrays.asList("1.375", "-1.125", null)
        },
        {"SELECT \"i\" + ? FROM \"pf\" ORDER BY \"id\"", 3000000000L, Arrays.asList("3000000001", "3000000002", null)},
    };

    /** {@code [sql, bound value, exact values by id]}: values that fit, which must run. */
    private static final Object[][] FITTING = {
        // the cast the error suggests
        {
            "SELECT \"b\" + CAST(? AS DECIMAL(19, 4)) FROM \"pf\" ORDER BY \"id\"",
            new BigDecimal("1.5"),
            Arrays.asList("2.5", "3.5", null)
        },
        {"SELECT \"b\" + ? FROM \"pf\" ORDER BY \"id\"", new BigDecimal("2"), Arrays.asList("3", "4", null)},
        {"SELECT \"b\" + ? FROM \"pf\" ORDER BY \"id\"", 2.0d, Arrays.asList("3", "4", null)},
        {"SELECT \"i\" + ? FROM \"pf\" ORDER BY \"id\"", 5L, Arrays.asList("6", "7", null)},
        {
            "SELECT COALESCE(\"d\", ?) FROM \"pf\" ORDER BY \"id\"",
            new BigDecimal("0.5"),
            Arrays.asList("1.25", "-1.25", "0.5")
        },
    };

    /** {@code [sql, bound value, ids]}: comparisons must give exactly these rows, without an error. */
    private static final Object[][] COMPARISONS = {
        {"SELECT \"id\" FROM \"pf\" WHERE \"i\" = ? ORDER BY \"id\"", new BigDecimal("1.5"), List.of()},
        {"SELECT \"id\" FROM \"pf\" WHERE \"b\" < ? ORDER BY \"id\"", new BigDecimal("1.5"), List.of(1)},
        {"SELECT \"id\" FROM \"pf\" WHERE \"k\" >= ? ORDER BY \"id\"", 1.5d, List.of(2)},
        {"SELECT \"id\" FROM \"pf\" WHERE \"d\" = ? ORDER BY \"id\"", new BigDecimal("1.255"), List.of()},
        {"SELECT \"id\" FROM \"pf\" WHERE \"d\" > ? ORDER BY \"id\"", new BigDecimal("1.245"), List.of(1)},
        {"SELECT \"id\" FROM \"pf\" WHERE \"i\" < ? ORDER BY \"id\"", 3000000000L, List.of(1, 2)},
        {"SELECT \"id\" FROM \"pf\" WHERE \"i\" = ? ORDER BY \"id\"", new BigDecimal("2"), List.of(2)},
    };

    /** 2^64 - 1: no SQL integer type here holds it. */
    private static final BigDecimal U64 = new BigDecimal("18446744073709551615");

    /** Part of the error for a value that is not a number, bound to a numeric parameter. */
    static final String NOT_A_NUMBER = "is not a number";

    /** Part of the error for a date or time value bound where the warehouse would get Calcite's internal form. */
    static final String DATETIME_ERROR = "as a string";

    /**
     * {@code [sql, bound values, exact values or null, part of the error or null]}: the statement gives
     * the exact values, or fails with an error that contains the given part. Values of every type, in
     * COALESCE, CASE, arithmetic, CAST, comparisons, IN lists and LIMIT.
     */
    private static final Object[][] TYPED = {
        // out of the range of the type the parameter binds to
        {"SELECT CAST(? AS BIGINT) FROM \"pf\" ORDER BY \"id\"", List.of(U64), null, FIT_ERROR},
        {"SELECT CAST(? AS INTEGER) FROM \"pf\" ORDER BY \"id\"", List.of(3000000000L), null, FIT_ERROR},
        {"SELECT COALESCE(\"b\", ?) FROM \"pf\" ORDER BY \"id\"", List.of(U64), null, FIT_ERROR},
        {"SELECT \"b\" + ? FROM \"pf\" ORDER BY \"id\"", List.of(U64), null, FIT_ERROR},
        {"SELECT CAST(? AS DECIMAL(10, 2)) FROM \"pf\" ORDER BY \"id\"", List.of(bd("123456789012.5")), null, FIT_ERROR
        },
        {"SELECT \"x\" + ? FROM \"pf\" ORDER BY \"id\"", List.of(bd("1e400")), null, FIT_ERROR},
        // more places than the DECIMAL holds: Calcite truncates CAST(1.255 AS DECIMAL(10, 2)) to 1.25
        {
            "SELECT CAST(? AS DECIMAL(10, 2)) FROM \"pf\" ORDER BY \"id\"",
            List.of(bd("1.255")),
            List.of("1.25", "1.25", "1.25"),
            FIT_ERROR
        },
        // strings bound to numeric parameters
        {"SELECT \"b\" + ? FROM \"pf\" ORDER BY \"id\"", List.of("1.5"), Arrays.asList("2.5", "3.5", null), FIT_ERROR},
        {"SELECT CAST(? AS INTEGER) FROM \"pf\" ORDER BY \"id\"", List.of("12"), List.of("12", "12", "12"), null},
        {"SELECT \"x\" + ? FROM \"pf\" ORDER BY \"id\"", List.of("abc"), null, NOT_A_NUMBER},
        {"SELECT CAST(? AS INTEGER) FROM \"pf\" ORDER BY \"id\"", List.of("abc"), null, NOT_A_NUMBER},
        {"SELECT CAST(? AS DECIMAL(10, 2)) FROM \"pf\" ORDER BY \"id\"", List.of("abc"), null, NOT_A_NUMBER},
        {"SELECT \"id\" FROM \"pf\" WHERE \"i\" = ? ORDER BY \"id\"", List.of("abc"), null, NOT_A_NUMBER},
        {"SELECT \"id\" FROM \"pf\" WHERE \"i\" IN (?, ?) ORDER BY \"id\"", List.of("abc", 2), null, NOT_A_NUMBER},
        // values that fit, of other types
        {
            "SELECT COALESCE(\"x\", ?) FROM \"pf\" ORDER BY \"id\"",
            List.of(bd("0.1")),
            List.of("1.5", "-2.5", "0.1"),
            null
        },
        {"SELECT COALESCE(\"s\", ?) FROM \"pf\" ORDER BY \"id\"", List.of("zz"), List.of("a", "b", "zz"), null},
        {
            "SELECT CASE WHEN \"id\" = 1 THEN ? ELSE \"s\" END FROM \"pf\" ORDER BY \"id\"",
            List.of("hello world"),
            Arrays.asList("hello world", "b", null),
            null
        },
        {"SELECT \"x\" + ? FROM \"pf\" ORDER BY \"id\"", List.of(bd("0.5")), Arrays.asList("2", "-2", null), null},
        {"SELECT \"id\" FROM \"pf\" WHERE \"b\" < ? ORDER BY \"id\"", List.of(U64), List.of("1", "2"), null},
        {"SELECT \"id\" FROM \"pf\" WHERE \"b\" > ? ORDER BY \"id\"", List.of(U64), List.of(), null},
        {"SELECT \"id\" FROM \"pf\" WHERE \"b\" IN (?, ?) ORDER BY \"id\"", List.of(U64, 2), List.of("2"), null},
        {"SELECT \"id\" FROM \"pf\" WHERE \"s\" IN (?, ?) ORDER BY \"id\"", List.of("a", "zz"), List.of("1"), null},
        // dates and timestamps: as strings with a CAST, or refused (the warehouse would get a number)
        {
            "SELECT \"id\" FROM \"pf\" WHERE \"dt\" = CAST(? AS DATE) ORDER BY \"id\"",
            List.of("2024-02-29"),
            List.of("2"),
            null
        },
        {
            "SELECT \"id\" FROM \"pf\" WHERE \"ts\" > CAST(? AS TIMESTAMP) ORDER BY \"id\"",
            List.of("2024-02-29 23:59:58"),
            List.of("2"),
            null
        },
        {
            "SELECT \"id\" FROM \"pf\" WHERE \"dt\" > ? ORDER BY \"id\"",
            List.of(java.sql.Date.valueOf("2024-01-15")),
            List.of("2"),
            DATETIME_ERROR
        },
        {
            "SELECT \"id\" FROM \"pf\" WHERE \"dt\" IN (?, ?) ORDER BY \"id\"",
            List.of(java.sql.Date.valueOf("2024-02-29"), java.sql.Date.valueOf("2030-01-01")),
            List.of("2"),
            DATETIME_ERROR
        },
        {
            "SELECT \"id\" FROM \"pf\" WHERE \"ts\" > ? ORDER BY \"id\"",
            List.of(java.sql.Timestamp.valueOf("2024-02-29 23:59:58.5")),
            List.of("2"),
            DATETIME_ERROR
        },
        {
            "SELECT CAST(? AS DATE) FROM \"pf\" ORDER BY \"id\"",
            List.of(java.sql.Date.valueOf("2025-03-04")),
            List.of("2025-03-04", "2025-03-04", "2025-03-04"),
            DATETIME_ERROR
        },
        {
            "SELECT CASE WHEN \"id\" = 1 THEN ? ELSE \"dt\" END FROM \"pf\" ORDER BY \"id\"",
            List.of(java.sql.Date.valueOf("2025-03-04")),
            Arrays.asList("2025-03-04", "2024-02-29", null),
            DATETIME_ERROR
        },
        // LIMIT and OFFSET take any BIGINT, and nothing else
        {"SELECT \"id\" FROM \"pf\" ORDER BY \"id\" LIMIT ?", List.of(1), List.of("1"), null},
        {"SELECT \"id\" FROM \"pf\" ORDER BY \"id\" LIMIT ?", List.of(1L << 40), List.of("1", "2", "3"), null},
        {"SELECT \"id\" FROM \"pf\" ORDER BY \"id\" LIMIT ?", List.of((1L << 32) + 1), List.of("1", "2", "3"), null},
        {"SELECT \"id\" FROM \"pf\" ORDER BY \"id\" LIMIT 10 OFFSET ?", List.of((1L << 32) + 1), List.of(), null},
        {"SELECT \"id\" FROM \"pf\" ORDER BY \"id\" LIMIT ?", List.of(bd("1.5")), null, FIT_ERROR},
        {"SELECT \"id\" FROM \"pf\" ORDER BY \"id\" LIMIT ?", List.of(U64), null, FIT_ERROR},
    };

    private static final String CURRENT_DOC =
            """
            version: 0.3.0.dev0
            name: Params
            datasets:
            - name: pf
              source: pf
              primary_key: [id]
              fields:
              - {name: id, expression: {sql: "id"}}
            """;

    private static final String LEGACY_DOC =
            """
            version: 0.2.0.dev0
            semantic_model:
            - name: Params
              datasets:
              - name: pf
                source: pf
                primary_key: [id]
                fields:
                - name: id
                  expression: {dialects: [{dialect: ANSI_SQL, expression: id}]}
            """;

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

    @BeforeAll
    void seed() throws SQLException {
        try (Connection c = DriverManager.getConnection(jdbcUrl(), user(), password());
                Statement st = c.createStatement()) {
            st.execute("DROP TABLE IF EXISTS pf");
            st.execute("CREATE TABLE pf (id INT, i INT, b BIGINT, k DECIMAL(10,0), d DECIMAL(10,2), w2 DECIMAL(18,2),"
                    + " x DOUBLE PRECISION, s VARCHAR(20), dt DATE, ts TIMESTAMP)");
            st.execute("INSERT INTO pf VALUES (1, 1, 1, 1, 1.25, 0.12, 1.5, 'a', DATE '2024-01-01',"
                    + " TIMESTAMP '2024-01-01 10:00:00'), (2, 2, 2, 2, -1.25, -3.50, -2.5, 'b', DATE '2024-02-29',"
                    + " TIMESTAMP '2024-02-29 23:59:59'), (3, NULL, NULL, NULL, NULL, NULL, NULL, NULL, NULL, NULL)");
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"0.3.0.dev0", "0.2.0.dev0"})
    void boundValuesAreExactOrFail(String version) throws Exception {
        String doc = version.startsWith("0.3") ? CURRENT_DOC : LEGACY_DOC;
        List<String> wrong = new ArrayList<>();
        try (OssieEngine engine = engine(doc);
                Connection viaEngine = engine.openConnection();
                Connection viaFactory = DriverManager.getConnection(factoryUrl(doc))) {
            for (Connection c : List.of(viaEngine, viaFactory)) {
                String path = c == viaEngine ? "openConnection" : "factory";
                for (Object[] v : VALUES) {
                    String what = path + " " + v[0] + " [" + v[1] + "]";
                    try {
                        List<String> actual = values(c, (String) v[0], v[1]);
                        if (!sameNumbers(actual, (List<?>) v[2])) wrong.add(what + " gave " + actual + ", not " + v[2]);
                    } catch (SQLException | RuntimeException e) {
                        String m = messages(e);
                        if (!m.contains(FIT_ERROR) && !m.contains(CALCITE_141_REFUSAL))
                            wrong.add(what + " failed: " + m);
                    }
                }
                for (Object[] v : FITTING) {
                    String what = path + " " + v[0] + " [" + v[1] + "]";
                    try {
                        List<String> actual = values(c, (String) v[0], v[1]);
                        if (!sameNumbers(actual, (List<?>) v[2])) wrong.add(what + " gave " + actual + ", not " + v[2]);
                    } catch (SQLException | RuntimeException e) {
                        if (!messages(e).contains(CALCITE_141_REFUSAL)) wrong.add(what + " failed: " + messages(e));
                    }
                }
                for (Object[] v : COMPARISONS) {
                    String what = path + " " + v[0] + " [" + v[1] + "]";
                    try {
                        List<String> actual = values(c, (String) v[0], v[1]);
                        if (!sameNumbers(actual, (List<?>) v[2])) wrong.add(what + " gave " + actual + ", not " + v[2]);
                    } catch (SQLException | RuntimeException e) {
                        wrong.add(what + " failed: " + messages(e));
                    }
                }
            }
        }
        assertEquals(List.of(), wrong, version);
    }

    @ParameterizedTest
    @ValueSource(strings = {"0.3.0.dev0", "0.2.0.dev0"})
    void boundValuesOfEveryTypeAreExactOrRefused(String version) throws Exception {
        String doc = version.startsWith("0.3") ? CURRENT_DOC : LEGACY_DOC;
        List<String> wrong = new ArrayList<>();
        try (OssieEngine engine = engine(doc);
                Connection viaEngine = engine.openConnection();
                Connection viaFactory = DriverManager.getConnection(factoryUrl(doc))) {
            for (Connection c : List.of(viaEngine, viaFactory)) {
                String path = c == viaEngine ? "openConnection" : "factory";
                for (Object[] v : TYPED) wrong.addAll(check(c, path, v));
            }
        }
        assertEquals(List.of(), wrong, version);
    }

    /** What is wrong with {@code [sql, bound values, exact values or null, error part or null]} on {@code c}. */
    private static List<String> check(Connection c, String path, Object[] v) {
        String sql = (String) v[0];
        List<?> bound = (List<?>) v[1];
        List<?> expected = (List<?>) v[2];
        String error = (String) v[3];
        String what = path + " " + sql + " " + bound;
        try {
            List<String> actual = values(c, sql, bound.toArray());
            if (expected == null) return List.of(what + " gave " + actual + ", not an error with \"" + error + "\"");
            if (!sameValues(actual, expected)) return List.of(what + " gave " + actual + ", not " + expected);
        } catch (SQLException | RuntimeException e) {
            String m = messages(e);
            boolean refusedBy141 = sql.contains("COALESCE") && m.contains(CALCITE_141_REFUSAL);
            if (!refusedBy141 && (error == null || !m.contains(error))) return List.of(what + " failed: " + m);
        }
        return List.of();
    }

    private static BigDecimal bd(String value) {
        return new BigDecimal(value);
    }

    /** Numbers compare by value, other values by their text. */
    private static boolean sameValues(List<String> actual, List<?> expected) {
        if (actual.size() != expected.size()) return false;
        for (int k = 0; k < actual.size(); k++) {
            Object e = expected.get(k);
            String a = actual.get(k);
            if (e == null || a == null) {
                if (e != a) return false;
            } else if (!a.equals(e.toString()) && !sameNumbers(List.of(a), List.of(e))) {
                return false;
            }
        }
        return true;
    }

    private static List<String> values(Connection c, String sql, Object... bound) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement(sql)) {
            for (int k = 0; k < bound.length; k++) ps.setObject(k + 1, bound[k]);
            List<String> values = new ArrayList<>();
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    Object o = rs.getObject(1);
                    values.add(o == null ? null : o.toString());
                }
            }
            return values;
        }
    }

    private static boolean sameNumbers(List<String> actual, List<?> expected) {
        if (actual.size() != expected.size()) return false;
        for (int k = 0; k < actual.size(); k++) {
            Object e = expected.get(k);
            String a = actual.get(k);
            if (e == null || a == null) {
                if (e != a) return false;
            } else if (!isNumber(a) || !isNumber(e.toString())) {
                return false;
            } else if (new BigDecimal(a).compareTo(new BigDecimal(e.toString())) != 0) {
                return false;
            }
        }
        return true;
    }

    private static boolean isNumber(String s) {
        try {
            new BigDecimal(s);
            return true;
        } catch (NumberFormatException e) {
            return false;
        }
    }

    private static String messages(Throwable t) {
        StringBuilder b = new StringBuilder();
        for (Throwable c = t; c != null; c = c.getCause())
            b.append(c.getMessage()).append(" | ");
        return b.toString();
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
        Path yaml = Files.writeString(Files.createTempFile(modelDir, "params-", ".yaml"), doc);
        String credentials =
                user() == null ? "" : ",\"jdbcUser\":\"" + user() + "\",\"jdbcPassword\":\"" + password() + "\"";
        String model = "{\"version\":\"1.0\",\"defaultSchema\":\"Params\",\"schemas\":[{\"name\":\"Params\","
                + "\"type\":\"custom\",\"factory\":\"bi.saiku.ossie.sql.internal.OssieSchemaFactory\","
                + "\"operand\":{\"ossieYaml\":\"" + yaml + "\",\"jdbcUrl\":\"" + jdbcUrl() + "\"" + credentials
                + "}}]}";
        Path json = Files.writeString(Files.createTempFile(modelDir, "params-", ".json"), model);
        String typeSystem =
                "0.3.0.dev0".equals(new OssieYamlReader().readString(doc).getVersion())
                        ? ";typeSystem=bi.saiku.ossie.sql.internal.OssieTypeSystem#INSTANCE"
                        : "";
        return "jdbc:calcite:model=" + json + ";caseSensitive=false" + typeSystem;
    }
}
