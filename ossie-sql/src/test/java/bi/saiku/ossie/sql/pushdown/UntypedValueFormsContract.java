/*
 *   Copyright 2026 Spicule Ltd
 *   Apache License, Version 2.0.
 */
package bi.saiku.ossie.sql.pushdown;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import bi.saiku.ossie.OssieYamlReader;
import bi.saiku.ossie.sql.OssieEngine;
import bi.saiku.ossie.sql.OssieQuery;
import bi.saiku.ossie.sql.OssieResult;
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
import java.util.Map;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.junit.jupiter.api.io.TempDir;

/**
 * Untyped columns whose value has several spellings, and columns of a list, map or structure type.
 *
 * <ul>
 *   <li>A {@link Form} column (a uuid, an IPv6 address, a MAC address) compared with a character
 *       literal, a bound string or a shelf {@code in} filter matches every spelling the warehouse
 *       reads as its value, and fails, rather than matching nothing, for text the warehouse does not
 *       read as one.
 *   <li>A {@link #composites} column is read and counted, but comparing it (with a sub-query, in a
 *       join, or with itself) is refused.
 *   <li>A {@link #refusedSelfComparisons} column compared with another column of its type is refused
 *       (JSON, whose equal values have different text).
 * </ul>
 *
 * <p>Each column is in table {@code uforms}, row 1 holding its value and row 2 NULL, and in {@code
 * uforms2}, a copy.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
public abstract class UntypedValueFormsContract {

    /** A column: name, warehouse type, value as a SQL literal of the warehouse. */
    protected record Column(String name, String type, String literal) {}

    /** A column compared as text, with spellings of its value and text that is not a value. */
    protected record Form(Column column, List<String> spellings, List<String> invalid) {}

    @TempDir
    Path modelDir;

    protected abstract String jdbcUrl();

    protected String user() {
        return null;
    }

    protected String password() {
        return null;
    }

    protected List<Form> forms() {
        return List.of();
    }

    protected List<Column> composites() {
        return List.of();
    }

    protected List<Column> refusedSelfComparisons() {
        return List.of();
    }

    private List<Column> columns() {
        List<Column> columns = new ArrayList<>();
        forms().forEach(f -> columns.add(f.column()));
        columns.addAll(composites());
        columns.addAll(refusedSelfComparisons());
        return columns;
    }

    @BeforeAll
    void seed() throws SQLException {
        try (Connection c = DriverManager.getConnection(jdbcUrl(), user(), password());
                Statement st = c.createStatement()) {
            for (String table : List.of("uforms", "uforms2")) {
                st.execute("DROP TABLE IF EXISTS " + table);
                StringBuilder ddl = new StringBuilder("CREATE TABLE " + table + " (id INT");
                StringBuilder row = new StringBuilder("INSERT INTO " + table + " VALUES (1");
                StringBuilder nulls = new StringBuilder("INSERT INTO " + table + " VALUES (2");
                for (Column column : columns()) {
                    ddl.append(", ").append(column.name()).append(' ').append(column.type());
                    row.append(", ").append(column.literal());
                    nulls.append(", NULL");
                }
                st.execute(ddl.append(')').toString());
                st.execute(row.append(')').toString());
                st.execute(nulls.append(')').toString());
            }
        }
    }

    @Test
    void everySpellingOfAValueMatchesOnEveryPath() throws Exception {
        assumeTrue(!forms().isEmpty(), "no column compared as text here");
        try (OssieEngine engine = engine();
                Connection open = engine.openConnection();
                Connection factory = DriverManager.getConnection(factoryUrl())) {
            for (Form form : forms()) {
                String c = "\"" + form.column().name() + "\"";
                for (String spelling : form.spellings()) {
                    String literal = "'" + spelling + "'";
                    for (String where : List.of(
                            c + " = " + literal, literal + " = " + c, c + " IN (" + literal + ", " + literal + ")")) {
                        String sql = "SELECT \"id\" FROM \"uforms\" WHERE " + where;
                        assertEquals("[[1]]", rows(engine.executeSql(sql)).toString(), where);
                        assertEquals("[[1]]", rows(open, sql).toString(), "openConnection: " + where);
                        assertEquals("[[1]]", rows(factory, sql).toString(), "factory: " + where);
                    }
                    String notEqual = "SELECT \"id\" FROM \"uforms\" WHERE " + c + " <> " + literal;
                    assertEquals("[]", rows(engine.executeSql(notEqual)).toString(), c + " <> " + literal);
                    String bound = "SELECT \"id\" FROM \"uforms\" WHERE " + c + " = ?";
                    assertEquals("[[1]]", boundRows(open, bound, spelling).toString(), "bound: " + spelling);
                    assertEquals("[[1]]", boundRows(factory, bound, spelling).toString(), "bound factory: " + spelling);
                    assertEquals("[[1]]", rows(shelfIn(engine, form, spelling)).toString(), "shelf in: " + spelling);
                }
            }
        }
    }

    @Test
    void textThatIsNotAValueFailsOnEveryPath() throws Exception {
        assumeTrue(!forms().isEmpty(), "no column compared as text here");
        try (OssieEngine engine = engine();
                Connection open = engine.openConnection();
                Connection factory = DriverManager.getConnection(factoryUrl())) {
            for (Form form : forms()) {
                String c = "\"" + form.column().name() + "\"";
                for (String text : form.invalid()) {
                    String literal = "'" + text + "'";
                    for (String where : List.of(c + " = " + literal, c + " IN (" + literal + ", " + literal + ")")) {
                        String sql = "SELECT \"id\" FROM \"uforms\" WHERE " + where;
                        assertFailsLoudly(() -> rows(engine.executeSql(sql)), where);
                        assertFailsLoudly(() -> rows(open, sql), "openConnection: " + where);
                        assertFailsLoudly(() -> rows(factory, sql), "factory: " + where);
                    }
                    String bound = "SELECT \"id\" FROM \"uforms\" WHERE " + c + " = ?";
                    assertFailsLoudly(() -> boundRows(open, bound, text), "bound: " + text);
                    assertFailsLoudly(() -> boundRows(factory, bound, text), "bound factory: " + text);
                    assertFailsLoudly(() -> rows(shelfIn(engine, form, text)), "shelf in: " + text);
                }
            }
        }
    }

    @Test
    void compositeColumnsReadButDoNotCompare() throws Exception {
        assumeTrue(!composites().isEmpty(), "no list, map or structure column here");
        try (OssieEngine engine = engine()) {
            for (Column column : composites()) {
                String a = "\"" + column.name() + "\"";
                assertEquals(
                        "[[1, 1]]",
                        rows(engine.executeSql("SELECT COUNT(" + a + ") AS n, COUNT(*) - COUNT(" + a
                                        + ") AS z FROM \"uforms\""))
                                .toString(),
                        "count " + column.name());
                for (String where : List.of(
                        a + " IN (SELECT \"y\"." + a + " FROM \"uforms2\" AS \"y\")",
                        a + " = (SELECT \"y\"." + a + " FROM \"uforms2\" AS \"y\" WHERE \"y\".\"id\" = 1)",
                        "EXISTS (SELECT 1 FROM \"uforms2\" AS \"y\" WHERE \"y\"." + a + " = \"uforms\"." + a + ")")) {
                    String sql = "SELECT \"id\" FROM \"uforms\" WHERE " + where;
                    assertRefusedComposite(assertThrows(Exception.class, () -> engine.executeSql(sql)), where);
                }
                String join = "SELECT \"x\".\"id\" FROM \"uforms\" AS \"x\" JOIN \"uforms2\" AS \"y\" ON \"x\"." + a
                        + " = \"y\"." + a;
                // Calcite compares a structure field by field in a join, which is right; otherwise refused
                try {
                    assertEquals("[[1]]", rows(engine.executeSql(join)).toString(), join);
                } catch (Exception e) {
                    assertRefusedComposite(e, join);
                }
            }
        }
    }

    @Test
    void columnsWhoseEqualValuesDifferInTextDoNotCompareWithEachOther() throws Exception {
        assumeTrue(!refusedSelfComparisons().isEmpty(), "no such column here");
        try (OssieEngine engine = engine()) {
            for (Column column : refusedSelfComparisons()) {
                String a = "\"" + column.name() + "\"";
                String join = "SELECT \"x\".\"id\" FROM \"uforms\" AS \"x\" JOIN \"uforms2\" AS \"y\" ON \"x\"." + a
                        + " = \"y\"." + a;
                Exception e = assertThrows(Exception.class, () -> engine.executeSql(join));
                assertTrue(
                        messages(e).contains("whose warehouse type has no SQL type in Ossie"),
                        join + ": " + messages(e));
            }
        }
    }

    private static void assertFailsLoudly(org.junit.jupiter.api.function.Executable query, String what) {
        Exception e = assertThrows(Exception.class, query, what + " matched nothing instead of failing");
        assertFalse(messages(e).contains("whose warehouse type has no SQL type in Ossie"), what + " was refused: " + e);
    }

    private static void assertRefusedComposite(Exception e, String what) {
        // a DuckDB list or map is untyped (ANY), and refused as such
        String all = messages(e);
        assertTrue(
                all.contains("a list, map or structure")
                        || all.contains("whose warehouse type has no SQL type in Ossie"),
                what + ": " + all);
    }

    private static String messages(Throwable e) {
        StringBuilder all = new StringBuilder();
        for (Throwable t = e; t != null; t = t.getCause())
            all.append(t.getMessage()).append('\n');
        return all.toString();
    }

    private static OssieResult shelfIn(OssieEngine engine, Form form, String text) throws SQLException {
        return engine.execute(OssieQuery.builder()
                .factDataset("uforms")
                .rows("uforms", "id")
                .values("row_count")
                .filter("uforms", form.column().name(), "in", List.of(text))
                .build());
    }

    private String doc() {
        StringBuilder fields = new StringBuilder();
        for (Column column : columns()) {
            fields.append("  - {name: ")
                    .append(column.name())
                    .append(", expression: {sql: \"")
                    .append(column.name())
                    .append("\"}}\n");
        }
        String dataset =
                """
                - name: %s
                  source: %s
                  primary_key: [id]
                  fields:
                  - {name: id, expression: {sql: "id"}}
                %s""";
        return "version: 0.3.0.dev0\nname: Forms\ndatasets:\n"
                + dataset.formatted("uforms", "uforms", fields)
                + dataset.formatted("uforms2", "uforms2", fields)
                + "metrics:\n- name: row_count\n  expression: {sql: \"COUNT(uforms.id)\"}\n";
    }

    private OssieEngine engine() throws Exception {
        return OssieEngine.builder()
                .semanticModelYaml(doc())
                .jdbcUrl(jdbcUrl())
                .credentials(user(), password())
                .build();
    }

    private String factoryUrl() throws Exception {
        String doc = doc();
        Path yaml = Files.writeString(Files.createTempFile(modelDir, "forms-", ".yaml"), doc);
        String credentials =
                user() == null ? "" : ",\"jdbcUser\":\"" + user() + "\",\"jdbcPassword\":\"" + password() + "\"";
        String model = "{\"version\":\"1.0\",\"defaultSchema\":\"Forms\",\"schemas\":[{\"name\":\"Forms\","
                + "\"type\":\"custom\",\"factory\":\"bi.saiku.ossie.sql.internal.OssieSchemaFactory\","
                + "\"operand\":{\"ossieYaml\":\"" + yaml + "\",\"jdbcUrl\":\"" + jdbcUrl() + "\"" + credentials
                + "}}]}";
        Path json = Files.writeString(Files.createTempFile(modelDir, "forms-", ".json"), model);
        String typeSystem =
                "0.3.0.dev0".equals(new OssieYamlReader().readString(doc).getVersion())
                        ? ";typeSystem=bi.saiku.ossie.sql.internal.OssieTypeSystem#INSTANCE"
                        : "";
        return "jdbc:calcite:model=" + json + ";caseSensitive=false" + typeSystem;
    }

    private static List<List<Object>> rows(OssieResult result) {
        List<List<Object>> rows = new ArrayList<>();
        for (Map<String, Object> r : result.getRecords()) {
            List<Object> row = new ArrayList<>();
            for (Map.Entry<String, Object> e : r.entrySet()) {
                if (!e.getKey().toLowerCase(Locale.ROOT).endsWith("row_count")) row.add(normalized(e.getValue()));
            }
            rows.add(row);
        }
        return rows;
    }

    private static List<List<Object>> rows(Connection c, String sql) throws SQLException {
        try (Statement st = c.createStatement();
                ResultSet rs = st.executeQuery(sql)) {
            return read(rs);
        }
    }

    private static List<List<Object>> boundRows(Connection c, String sql, String value) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement(sql)) {
            ps.setString(1, value);
            try (ResultSet rs = ps.executeQuery()) {
                return read(rs);
            }
        }
    }

    private static List<List<Object>> read(ResultSet rs) throws SQLException {
        List<List<Object>> rows = new ArrayList<>();
        int n = rs.getMetaData().getColumnCount();
        while (rs.next()) {
            List<Object> row = new ArrayList<>();
            for (int i = 1; i <= n; i++) row.add(normalized(rs.getObject(i)));
            rows.add(row);
        }
        return rows;
    }

    private static Object normalized(Object value) {
        if (value instanceof Number n && !(value instanceof java.math.BigDecimal)) return n.longValue();
        return value;
    }
}
