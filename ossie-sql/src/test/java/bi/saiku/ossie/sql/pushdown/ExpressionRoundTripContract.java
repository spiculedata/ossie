/*
 *   Copyright 2026 Spicule Ltd
 *   Apache License, Version 2.0.
 */
package bi.saiku.ossie.sql.pushdown;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.fail;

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
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * Evaluates scalar expressions over a one-row table on a warehouse and checks each value against
 * Calcite's (standard SQL) semantics, or that the expression fails, on every path an expression can
 * reach the warehouse by:
 *
 * <ul>
 *   <li>raw SQL through {@link OssieEngine#executeSql}, {@link OssieEngine#openConnection} and a
 *       Saiku-shaped {@code OssieSchemaFactory} connection, for a 0.3.0.dev0 and a legacy
 *       0.2.0.dev0 document;
 *   <li>a 0.3.0.dev0 computed field and a legacy OSSIE_SQL_2026 computed field (shelf path);
 *   <li>a legacy ANSI_SQL metric, {@code MAX(expression)} (shelf path).
 * </ul>
 *
 * <p>Expressions name the table's columns bare; each path qualifies or quotes them as it needs.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
public abstract class ExpressionRoundTripContract {

    /** Expected outcome of a case that must fail on the warehouse instead of returning a value. */
    protected static final Object ERROR = new Object() {
        @Override
        public String toString() {
            return "an error";
        }
    };

    /** A column of the one-row table: name, SQL type, SQL literal of its value. */
    protected record Column(String name, String type, String literal) {}

    /** An expression and its expected value (a String, a Number, null, or {@link #ERROR}). */
    protected record Case(String expression, Object expected) {}

    @TempDir
    Path modelDir;

    protected abstract String jdbcUrl();

    protected String user() {
        return null;
    }

    protected String password() {
        return null;
    }

    /** Name of the one-row table (distinct per contract, as live tests share a database). */
    protected abstract String table();

    protected abstract List<Column> columns();

    protected abstract List<Case> cases();

    /** SQL type the warehouse is given for {@code type}; lets an engine spell a type its own way. */
    protected String columnType(String type) {
        return type;
    }

    @BeforeAll
    void seed() throws SQLException {
        StringBuilder ddl = new StringBuilder("CREATE TABLE " + table() + " (id INT");
        StringBuilder row = new StringBuilder("INSERT INTO " + table() + " VALUES (1");
        for (Column c : columns()) {
            ddl.append(", ").append(c.name()).append(' ').append(columnType(c.type()));
            row.append(", ").append(c.literal());
        }
        try (Connection c = DriverManager.getConnection(jdbcUrl(), user(), password());
                Statement st = c.createStatement()) {
            st.execute("DROP TABLE IF EXISTS " + table());
            st.execute(ddl.append(")").toString());
            st.execute(row.append(")").toString());
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"0.3.0.dev0", "0.2.0.dev0"})
    void rawSql(String version) throws Exception {
        String doc = version.startsWith("0.3") ? currentDoc() : legacyDoc();
        List<String> failures = new ArrayList<>();
        try (OssieEngine engine = engine(doc);
                Connection open = engine.openConnection();
                Connection factory = DriverManager.getConnection(factoryUrl(doc, version))) {
            for (Case c : cases()) {
                String sql = "SELECT " + quoted(c.expression()) + " AS r FROM \"" + table() + "\"";
                check(failures, "executeSql " + version, c, () -> first(engine.executeSql(sql)));
                check(failures, "openConnection " + version, c, () -> first(open, sql));
                check(failures, "OssieSchemaFactory " + version, c, () -> first(factory, sql));
            }
        }
        assertNoFailures(failures);
    }

    @Test
    void currentComputedField() throws Exception {
        List<String> failures = new ArrayList<>();
        try (OssieEngine engine = engine(currentDoc())) {
            for (int i = 0; i < cases().size(); i++) {
                String field = "r" + i;
                check(failures, "0.3.0.dev0 field", cases().get(i), () -> field(engine, table() + "." + field, field));
            }
        }
        assertNoFailures(failures);
    }

    @Test
    void legacyPortableField() throws Exception {
        List<String> failures = new ArrayList<>();
        try (OssieEngine engine = engine(legacyDoc())) {
            for (int i = 0; i < cases().size(); i++) {
                String field = "r" + i;
                check(failures, "0.2.0.dev0 field", cases().get(i), () -> field(engine, table() + "." + field, field));
            }
        }
        assertNoFailures(failures);
    }

    @Test
    void legacyMetric() throws Exception {
        List<String> failures = new ArrayList<>();
        try (OssieEngine engine = engine(legacyDoc())) {
            for (int i = 0; i < cases().size(); i++) {
                String metric = "m" + i;
                check(failures, "0.2.0.dev0 metric MAX", cases().get(i), () -> metric(engine, metric));
            }
        }
        assertNoFailures(failures);
    }

    protected String currentDoc() {
        StringBuilder doc =
                new StringBuilder("version: 0.3.0.dev0\nname: Exprs\ndatasets:\n- name: " + table() + "\n  source: "
                        + table() + "\n  primary_key: [id]\n  fields:\n  - {name: id, expression: {sql: \"id\"}}\n");
        for (Column c : columns())
            doc.append("  - {name: ")
                    .append(c.name())
                    .append(", expression: {sql: \"")
                    .append(c.name())
                    .append("\"}}\n");
        for (int i = 0; i < cases().size(); i++)
            doc.append("  - {name: r")
                    .append(i)
                    .append(", expression: {sql: ")
                    .append(yaml(cases().get(i).expression()))
                    .append("}}\n");
        return doc.toString();
    }

    protected String legacyDoc() {
        StringBuilder doc =
                new StringBuilder("version: 0.2.0.dev0\nsemantic_model:\n- name: Exprs\n  datasets:\n  - name: "
                        + table() + "\n    source: " + table() + "\n    primary_key: [id]\n    fields:\n");
        doc.append(legacyEntry("      ", "id", "ANSI_SQL", "id"));
        for (Column c : columns()) doc.append(legacyEntry("      ", c.name(), "ANSI_SQL", c.name()));
        for (int i = 0; i < cases().size(); i++)
            doc.append(legacyEntry(
                    "      ", "r" + i, "OSSIE_SQL_2026", cases().get(i).expression()));
        doc.append("  metrics:\n");
        for (int i = 0; i < cases().size(); i++)
            doc.append(legacyEntry(
                    "  ", "m" + i, "ANSI_SQL", "MAX(" + qualified(cases().get(i).expression()) + ")"));
        return doc.toString();
    }

    private static String legacyEntry(String indent, String name, String dialect, String expression) {
        return indent + "- name: " + name + "\n" + indent + "  expression: {dialects: [{dialect: " + dialect
                + ", expression: " + yaml(expression) + "}]}\n";
    }

    private static String yaml(String text) {
        return "\"" + text.replace("\\", "\\\\").replace("\"", "\\\"") + "\"";
    }

    /** {@code expression} with its column names double-quoted, for raw SQL. */
    private String quoted(String expression) {
        return replaceColumns(expression, name -> "\"" + name + "\"");
    }

    /** {@code expression} with its column names qualified by the table, for legacy metrics. */
    private String qualified(String expression) {
        return replaceColumns(expression, name -> table() + "." + name);
    }

    private String replaceColumns(String expression, java.util.function.UnaryOperator<String> replacement) {
        // column names outside string literals only
        Pattern token = Pattern.compile("'(?:[^']|'')*'|\\b[A-Za-z_][A-Za-z0-9_]*\\b");
        Matcher m = token.matcher(expression);
        StringBuilder out = new StringBuilder();
        while (m.find()) {
            String t = m.group();
            boolean column = columns().stream().anyMatch(c -> c.name().equals(t));
            m.appendReplacement(out, Matcher.quoteReplacement(column ? replacement.apply(t) : t));
        }
        m.appendTail(out);
        return out.toString();
    }

    protected OssieEngine engine(String doc) throws Exception {
        return OssieEngine.builder()
                .semanticModelYaml(doc)
                .jdbcUrl(jdbcUrl())
                .credentials(user(), password())
                .build();
    }

    protected String factoryUrl(String doc, String version) throws Exception {
        Path yaml = Files.writeString(Files.createTempFile(modelDir, "exprs-", ".yaml"), doc);
        String credentials =
                user() == null ? "" : ",\"jdbcUser\":\"" + user() + "\",\"jdbcPassword\":\"" + password() + "\"";
        String model = "{\"version\":\"1.0\",\"defaultSchema\":\"Exprs\",\"schemas\":[{\"name\":\"Exprs\","
                + "\"type\":\"custom\",\"factory\":\"bi.saiku.ossie.sql.internal.OssieSchemaFactory\","
                + "\"operand\":{\"ossieYaml\":\"" + yaml + "\",\"jdbcUrl\":\"" + jdbcUrl() + "\"" + credentials
                + "}}]}";
        Path json = Files.writeString(Files.createTempFile(modelDir, "exprs-", ".json"), model);
        String typeSystem =
                version.startsWith("0.3") ? ";typeSystem=bi.saiku.ossie.sql.internal.OssieTypeSystem#INSTANCE" : "";
        return "jdbc:calcite:model=" + json + ";caseSensitive=false" + typeSystem;
    }

    private Object field(OssieEngine engine, String key, String field) throws SQLException {
        OssieResult r = engine.execute(OssieQuery.builder()
                .factDataset(table())
                .rows(table(), "id")
                .rows(table(), field)
                .build());
        Map<String, Object> row = r.getRecords().get(0);
        if (!row.containsKey(key)) throw new AssertionError("no column " + key + " in " + row.keySet());
        return row.get(key);
    }

    private Object metric(OssieEngine engine, String metric) throws SQLException {
        OssieResult r = engine.execute(
                OssieQuery.builder().factDataset(table()).values(metric).build());
        return r.getRecords().get(0).get(metric);
    }

    private static Object first(OssieResult result) {
        Map<String, Object> row = result.getRecords().get(0);
        return row.values().iterator().next();
    }

    private static Object first(Connection c, String sql) throws SQLException {
        try (Statement st = c.createStatement();
                ResultSet rs = st.executeQuery(sql)) {
            rs.next();
            return rs.getObject(1);
        }
    }

    private interface Evaluation {
        Object value() throws Exception;
    }

    private static void check(List<String> failures, String path, Case c, Evaluation evaluation) {
        Object actual;
        try {
            actual = evaluation.value();
        } catch (Exception e) {
            if (c.expected() != ERROR) failures.add(path + ": " + c.expression() + " failed: " + rootMessage(e));
            return;
        }
        if (c.expected() == ERROR) {
            failures.add(path + ": " + c.expression() + " returned " + show(actual) + ", expected an error");
        } else if (!normalized(c.expected()).equals(normalized(actual))) {
            failures.add(
                    path + ": " + c.expression() + " returned " + show(actual) + ", expected " + show(c.expected()));
        }
    }

    private static void assertNoFailures(List<String> failures) {
        if (!failures.isEmpty()) fail(failures.size() + " wrong:\n" + String.join("\n", failures));
        assertEquals(List.of(), failures);
    }

    private static String normalized(Object value) {
        if (value instanceof Number n)
            return new BigDecimal(n.toString()).stripTrailingZeros().toPlainString();
        return show(value);
    }

    private static String show(Object value) {
        return value instanceof String s ? "'" + s + "'" : String.valueOf(value);
    }

    private static String rootMessage(Throwable t) {
        while (t.getCause() != null) t = t.getCause();
        return String.valueOf(t.getMessage()).lines().findFirst().orElse("");
    }
}
