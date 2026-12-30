/*
 *   Copyright 2026 Spicule Ltd
 *   Apache License, Version 2.0.
 */
package bi.saiku.ossie.sql.factory;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import bi.saiku.ossie.sql.OssieEngine;
import bi.saiku.ossie.sql.internal.OssieConnections;
import bi.saiku.ossie.sql.internal.OssieSchemaFactory;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.Properties;
import java.util.stream.Stream;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

/**
 * The warehouse sub-schema ({@code __<model>_jdbc}) of an Ossie connection is read-only:
 * INSERT, UPDATE, DELETE and MERGE into a model's source table fail with a message saying so, and
 * leave the table as it was, on {@link OssieEngine#openConnection()} and on a connection opened
 * over {@link OssieSchemaFactory}, for documents of every version. Modifications of the model's
 * dataset tables are refused alike, and DDL through the sub-schema fails and changes nothing.
 */
public abstract class ReadOnlyWarehouseContract {

    private static final String TABLE = "ro_vals";
    private static final String MODEL = "Ro";
    private static final String READ_ONLY = "the Ossie warehouse sub-schema is read-only";

    private static final String CURRENT_DOC =
            """
            version: 0.3.0.dev0
            name: Ro
            datasets:
            - name: t
              source: ro_vals
              primary_key: [k]
              fields:
              - {name: k, expression: {sql: k}}
              - {name: label, expression: {sql: label}}
            """;

    private static final String LEGACY_DOC =
            """
            version: 0.2.0.dev0
            semantic_model:
            - name: Ro
              datasets:
              - name: t
                source: ro_vals
                primary_key: [k]
                fields:
                - name: k
                  expression: {dialects: [{dialect: ANSI_SQL, expression: k}]}
                - name: label
                  expression: {dialects: [{dialect: ANSI_SQL, expression: label}]}
            """;

    protected abstract String jdbcUrl();

    protected String user() {
        return null;
    }

    protected String password() {
        return null;
    }

    @BeforeEach
    void seed() throws SQLException {
        try (Connection c = warehouse();
                Statement st = c.createStatement()) {
            st.execute("DROP TABLE IF EXISTS ro_copy");
            st.execute("DROP TABLE IF EXISTS " + TABLE);
            st.execute("CREATE TABLE " + TABLE + " (k VARCHAR(8) PRIMARY KEY, label VARCHAR(20))");
            st.execute("INSERT INTO " + TABLE + " VALUES ('A', 'first'), ('B', 'second')");
        }
    }

    static Stream<Arguments> connections() {
        return Stream.of("0.3.0.dev0", "0.2.0.dev0")
                .flatMap(version -> Stream.of(Arguments.of(version, "engine"), Arguments.of(version, "factory")));
    }

    @ParameterizedTest(name = "{0} {1}")
    @MethodSource("connections")
    void modificationsThroughTheWarehouseSubSchemaAreRefused(String version, String path) throws Exception {
        String table = "\"" + OssieConnections.warehouseSchemaName(MODEL) + "\".\"" + TABLE + "\"";
        List<String> statements = List.of(
                "INSERT INTO " + table + " (\"k\", \"label\") VALUES ('Z', 'added')",
                "INSERT INTO " + table + " (\"k\", \"label\") SELECT 'Y', \"label\" FROM " + table
                        + " WHERE \"k\" = 'A'",
                "UPDATE " + table + " SET \"label\" = 'changed' WHERE \"k\" = 'A'",
                "DELETE FROM " + table + " WHERE \"k\" = 'A'",
                "DELETE FROM " + table,
                "MERGE INTO " + table + " AS d USING (VALUES ('A', 'merged'), ('Z', 'merged')) AS s (\"k\", \"label\")"
                        + " ON d.\"k\" = s.\"k\" WHEN MATCHED THEN UPDATE SET \"label\" = s.\"label\""
                        + " WHEN NOT MATCHED THEN INSERT (\"k\", \"label\") VALUES (s.\"k\", s.\"label\")");
        List<String> before = warehouseRows();
        try (OssieEngine engine = engine(version);
                Connection c = path.equals("engine") ? engine.openConnection() : factoryConnection(version)) {
            List<String> problems = new ArrayList<>();
            for (String sql : statements) {
                String outcome = outcome(c, sql);
                List<String> after = warehouseRows();
                if (!outcome.contains(READ_ONLY)) problems.add(sql + " -> " + outcome);
                if (!after.equals(before)) {
                    problems.add(sql + " changed the table to " + after);
                    seed();
                }
            }
            assertEquals(List.of(), problems);
        }
    }

    /** {@code sql}'s update count, or the messages of the exception it fails with. */
    private static String outcome(Connection c, String sql) {
        try {
            executeUpdate(c, sql);
            return "succeeded";
        } catch (SQLException e) {
            return messages(e).replace('\n', ' ');
        }
    }

    @ParameterizedTest(name = "{0} {1}")
    @MethodSource("connections")
    void ddlThroughTheWarehouseSubSchemaChangesNothing(String version, String path) throws Exception {
        String schema = "\"" + OssieConnections.warehouseSchemaName(MODEL) + "\"";
        List<String> statements = List.of(
                "CREATE TABLE " + schema + ".\"ro_copy\" AS SELECT * FROM " + schema + ".\"" + TABLE + "\"",
                "DROP TABLE " + schema + ".\"" + TABLE + "\"");
        List<String> before = warehouseRows();
        try (OssieEngine engine = engine(version);
                Connection c = path.equals("engine") ? engine.openConnection() : factoryConnection(version)) {
            for (String sql : statements) {
                assertThrows(SQLException.class, () -> executeUpdate(c, sql), sql);
                assertEquals(before, warehouseRows(), sql);
            }
        }
        try (Connection c = warehouse();
                ResultSet rs = c.getMetaData().getTables(null, null, "%", null)) {
            while (rs.next()) {
                assertTrue(!rs.getString("TABLE_NAME").equalsIgnoreCase("ro_copy"), "ro_copy was created");
            }
        }
    }

    @ParameterizedTest(name = "{0} {1}")
    @MethodSource("connections")
    void modificationsThroughTheModelsDatasetsChangeNothing(String version, String path) throws Exception {
        String table = "\"" + MODEL + "\".\"t\"";
        List<String> statements = List.of(
                "INSERT INTO " + table + " (\"k\", \"label\") VALUES ('Z', 'added')",
                "UPDATE " + table + " SET \"label\" = 'changed'",
                "DELETE FROM " + table);
        List<String> before = warehouseRows();
        try (OssieEngine engine = engine(version);
                Connection c = path.equals("engine") ? engine.openConnection() : factoryConnection(version)) {
            for (String sql : statements) {
                String outcome = outcome(c, sql);
                assertTrue(outcome.contains("Ossie model tables are read-only"), sql + " -> " + outcome);
                assertEquals(before, warehouseRows(), sql);
            }
        }
    }

    private static void executeUpdate(Connection c, String sql) throws SQLException {
        try (Statement st = c.createStatement()) {
            st.executeUpdate(sql);
        }
    }

    /** The messages of {@code t} and its causes, one per line. */
    private static String messages(Throwable t) {
        List<String> messages = new ArrayList<>();
        for (Throwable x = t; x != null; x = x.getCause()) messages.add(String.valueOf(x.getMessage()));
        return String.join("\n", messages);
    }

    private OssieEngine engine(String version) throws Exception {
        return OssieEngine.builder()
                .semanticModelYaml(doc(version))
                .jdbcUrl(jdbcUrl())
                .credentials(user(), password())
                .build();
    }

    private Connection factoryConnection(String version) throws SQLException {
        List<String> operand = new ArrayList<>(List.of(
                json(OssieSchemaFactory.OP_OSSIE_YAML_INLINE) + ":" + json(doc(version)),
                json(OssieSchemaFactory.OP_JDBC_URL) + ":" + json(jdbcUrl())));
        if (user() != null) operand.add(json(OssieSchemaFactory.OP_JDBC_USER) + ":" + json(user()));
        if (password() != null) operand.add(json(OssieSchemaFactory.OP_JDBC_PASSWORD) + ":" + json(password()));
        Properties props = OssieSchemaFactory.connectionProperties(version);
        props.setProperty(
                "model",
                "inline:{\"version\":\"1.0\",\"defaultSchema\":\"" + MODEL + "\",\"schemas\":[{\"name\":\"" + MODEL
                        + "\",\"type\":\"custom\",\"factory\":\"" + OssieSchemaFactory.class.getName()
                        + "\",\"operand\":{" + String.join(",", operand) + "}}]}");
        props.setProperty("caseSensitive", "false");
        return DriverManager.getConnection("jdbc:calcite:", props);
    }

    private static String doc(String version) {
        return version.equals("0.3.0.dev0") ? CURRENT_DOC : LEGACY_DOC;
    }

    private Connection warehouse() throws SQLException {
        return DriverManager.getConnection(jdbcUrl(), user(), password());
    }

    private List<String> warehouseRows() throws SQLException {
        try (Connection c = warehouse();
                Statement st = c.createStatement();
                ResultSet rs = st.executeQuery("SELECT k, label FROM " + TABLE + " ORDER BY k")) {
            List<String> rows = new ArrayList<>();
            while (rs.next()) rows.add(rs.getString(1) + "|" + rs.getString(2));
            return rows;
        }
    }

    private static String json(String s) {
        return "\"" + s.replace("\\", "\\\\").replace("\"", "\\\"").replace("\n", "\\n") + "\"";
    }
}
