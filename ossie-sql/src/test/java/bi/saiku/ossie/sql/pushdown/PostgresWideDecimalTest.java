/*
 *   Copyright 2026 Spicule Ltd
 *   Apache License, Version 2.0.
 */
package bi.saiku.ossie.sql.pushdown;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import bi.saiku.ossie.sql.OssieEngine;
import bi.saiku.ossie.sql.OssieQuery;
import bi.saiku.ossie.sql.filters.LiveDatabase;
import bi.saiku.ossie.sql.internal.OssieSchemaFactory;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.Properties;
import java.util.function.Consumer;
import org.apache.calcite.runtime.Hook;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * {@link WideDecimalContract} on a live PostgreSQL server; skipped unless {@code
 * ossie.test.postgres.url} (or {@code OSSIE_TEST_POSTGRES_URL}) is set.
 */
class PostgresWideDecimalTest extends WideDecimalContract {

    private final LiveDatabase db = LiveDatabase.require("postgres");

    @Override
    protected String jdbcUrl() {
        return db.url();
    }

    @Override
    protected String user() {
        return db.user();
    }

    @Override
    protected String password() {
        return db.password();
    }

    private static final String UNTYPED_CURRENT =
            """
            version: 0.3.0.dev0
            name: Wide
            datasets:
            - name: wdn
              source: wdn
              primary_key: [id]
              fields:
              - {name: id, expression: {sql: "id"}}
              - {name: label, expression: {sql: "label"}}
            - name: wdnv
              source: wdnv
              primary_key: [id]
              fields:
              - {name: id, expression: {sql: "id"}}
              - {name: label, expression: {sql: "label"}}
            """;

    private static final String UNTYPED_LEGACY =
            """
            version: 0.2.0.dev0
            semantic_model:
            - name: Wide
              datasets:
              - name: wdn
                source: wdn
                fields:
                - name: id
                  expression: {dialects: [{dialect: ANSI_SQL, expression: id}]}
                - name: label
                  expression: {dialects: [{dialect: ANSI_SQL, expression: label}]}
              - name: wdnv
                source: wdnv
                fields:
                - name: id
                  expression: {dialects: [{dialect: ANSI_SQL, expression: id}]}
                - name: label
                  expression: {dialects: [{dialect: ANSI_SQL, expression: label}]}
            """;

    /**
     * A {@code numeric} column without a precision holds values of any scale, which Calcite typed
     * {@code DECIMAL(19, 0)}: {@code COALESCE(n, 0)} of 1.2345 returned 1. A query that reads such
     * a column (a plain column, or a view column {@code n * 2}) now fails while it is planned, with
     * an error naming the column, on every path; queries over the table's other columns run as
     * before.
     */
    @ParameterizedTest
    @ValueSource(strings = {"0.3.0.dev0", "0.2.0.dev0"})
    void queriesReadingANumericWithoutPrecisionFailAndOthersRun(String version) throws Exception {
        execute(
                "DROP VIEW IF EXISTS wdnv",
                "DROP TABLE IF EXISTS wdn",
                "CREATE TABLE wdn (id INT, n NUMERIC, label VARCHAR(10))",
                "INSERT INTO wdn VALUES (1, 1.2345, 'a'), (2, 2.5, 'b')",
                "CREATE VIEW wdnv AS SELECT id, n * 2 AS n2, label FROM wdn");
        boolean current = version.equals("0.3.0.dev0");
        String doc = current ? UNTYPED_CURRENT : UNTYPED_LEGACY;
        for (String[] column : List.of(new String[] {"wdn", "n", "1.2345"}, new String[] {"wdnv", "n2", "2.469"})) {
            String table = "\"" + column[0] + "\"";
            String c = "\"" + column[1] + "\"";
            for (String sql : List.of(
                    "SELECT " + c + " FROM " + table,
                    "SELECT SUM(" + c + ") FROM " + table,
                    "SELECT COALESCE(" + c + ", 0) FROM " + table,
                    "SELECT AVG(" + c + ") FROM " + table,
                    "SELECT \"id\" FROM " + table + " WHERE " + c + " = " + column[2],
                    "SELECT SUM(" + c + ") OVER () FROM " + table)) {
                try (OssieEngine engine = engine(doc)) {
                    Exception failure = assertThrows(Exception.class, () -> engine.executeSql(sql), sql);
                    assertTrue(messagesOf(failure).contains("Column " + column[1]), messagesOf(failure));
                    for (Connection connection : connections(engine, doc, version)) {
                        try (connection) {
                            Exception e = assertThrows(Exception.class, () -> rows(connection, sql), sql);
                            String messages = messagesOf(e);
                            assertTrue(
                                    messages.contains("Column " + column[1] + " of warehouse table " + column[0]),
                                    messages);
                            assertTrue(messages.contains("without a declared precision"), messages);
                            // raised from the plan, before code generation and before the query is run
                            if (TYPES_COLUMNS_ONE_BY_ONE) {
                                assertTrue(stackOf(e).contains("UntypedGuard.check"), stackOf(e));
                            }
                        }
                    }
                }
            }
            String others = "SELECT \"id\", \"label\" FROM " + table + " WHERE \"label\" <> 'x' ORDER BY \"id\"";
            if (!TYPES_COLUMNS_ONE_BY_ONE) {
                // Calcite 1.41 rejects the whole table while reading its row type; the error still
                // names the column
                try (OssieEngine engine = engine(doc)) {
                    Exception e = assertThrows(Exception.class, () -> engine.executeSql(others), others);
                    assertTrue(messagesOf(e).contains("Column " + column[1] + " of warehouse table"), messagesOf(e));
                }
                continue;
            }
            try (OssieEngine engine = engine(doc)) {
                for (Connection connection : connections(engine, doc, version)) {
                    try (connection) {
                        assertEquals(List.of(List.of(1, "a"), List.of(2, "b")), rows(connection, others), others);
                    }
                }
                List<String> pushed = new ArrayList<>();
                try (Hook.Closeable hook =
                        Hook.QUERY_PLAN.addThread((Consumer<Object>) plan -> pushed.add(String.valueOf(plan)))) {
                    assertEquals(2, engine.executeSql(others).getRecords().size(), others);
                }
                assertEquals(
                        List.of("SELECT \"id\", \"label\"\nFROM \"" + column[0]
                                + "\"\nWHERE \"label\" <> 'x'\nORDER BY \"id\""),
                        pushed,
                        "the SQL pushed for a query that does not read " + column[1]);
                List<Object> labels = new ArrayList<>();
                engine.execute(OssieQuery.builder()
                                .factDataset(column[0])
                                .rows(column[0], "label")
                                .sortByField(column[0], "label", "ASC")
                                .build())
                        .getRecords()
                        .forEach(r -> labels.add(r.get(column[0] + ".label")));
                assertEquals(List.of("a", "b"), labels, "shelf query on " + column[0]);
            }
        }
    }

    /**
     * Whether Calcite reads a table whose DECIMAL column has no precision, so that only queries
     * reading the column fail (1.42 on); Calcite 1.41 rejects the whole table.
     */
    private static final boolean TYPES_COLUMNS_ONE_BY_ONE =
            new org.apache.calcite.jdbc.Driver().getMinorVersion() >= 42;

    /**
     * Connections for {@code doc}: the engine's, and factory connections with the properties for
     * {@code version} and, for a legacy document, with and without the Ossie type system.
     */
    private List<Connection> connections(OssieEngine engine, String doc, String version) throws Exception {
        List<Connection> connections = new ArrayList<>();
        connections.add(engine.openConnection());
        connections.add(DriverManager.getConnection(factoryUrl(doc), OssieSchemaFactory.connectionProperties(version)));
        if (!version.equals("0.3.0.dev0")) {
            Properties withTypeSystem = new Properties();
            withTypeSystem.setProperty(OssieSchemaFactory.TYPE_SYSTEM_PROPERTY, OssieSchemaFactory.TYPE_SYSTEM);
            connections.add(DriverManager.getConnection(factoryUrl(doc), withTypeSystem));
            connections.add(DriverManager.getConnection(factoryUrl(doc), new Properties()));
        }
        return connections;
    }

    private static List<List<Object>> rows(Connection c, String sql) throws SQLException {
        List<List<Object>> rows = new ArrayList<>();
        try (Statement st = c.createStatement();
                ResultSet rs = st.executeQuery(sql)) {
            while (rs.next()) {
                List<Object> row = new ArrayList<>();
                for (int i = 1; i <= rs.getMetaData().getColumnCount(); i++) row.add(rs.getObject(i));
                rows.add(row);
            }
        }
        return rows;
    }

    private static String messagesOf(Throwable t) {
        StringBuilder all = new StringBuilder();
        for (Throwable c = t; c != null; c = c.getCause())
            all.append(c.getMessage()).append('\n');
        return all.toString();
    }

    private static String stackOf(Throwable t) {
        java.io.StringWriter out = new java.io.StringWriter();
        t.printStackTrace(new java.io.PrintWriter(out));
        return out.toString();
    }
}
