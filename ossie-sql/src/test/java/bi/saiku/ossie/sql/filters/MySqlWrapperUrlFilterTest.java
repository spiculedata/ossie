/*
 *   Copyright 2026 Spicule Ltd
 *   Apache License, Version 2.0.
 */
package bi.saiku.ossie.sql.filters;

import static org.junit.jupiter.api.Assertions.assertEquals;

import bi.saiku.ossie.sql.OssieEngine;
import bi.saiku.ossie.sql.OssieQuery;
import bi.saiku.ossie.sql.OssieResult;
import java.sql.Connection;
import java.sql.Driver;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.List;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * Filter values on a MySQL server reached through a driver whose URL does not start with {@code
 * jdbc:mysql:}; skipped unless {@code ossie.test.mysql.url} (or {@code OSSIE_TEST_MYSQL_URL}) is
 * set.
 */
class MySqlWrapperUrlFilterTest {

    private static final String MODEL =
            """
            version: %s
            semantic_model:
            - name: m
              datasets:
              - name: notes
                source: wrapper_notes
                fields:
                - name: note
                  expression: {dialects: [{dialect: ANSI_SQL, expression: note}]}
              metrics:
              - name: n
                expression: {dialects: [{dialect: ANSI_SQL, expression: COUNT(*)}]}
            """;

    private final LiveDatabase db = LiveDatabase.require("mysql");
    private final Driver wrapper = new WrapperDriver();

    @BeforeEach
    void seed() throws SQLException {
        DriverManager.registerDriver(wrapper);
        try (Connection c = DriverManager.getConnection(db.url(), db.user(), db.password());
                Statement st = c.createStatement()) {
            st.execute("DROP TABLE IF EXISTS wrapper_notes");
            st.execute("CREATE TABLE wrapper_notes (note VARCHAR(80))");
            st.execute("INSERT INTO wrapper_notes VALUES ('a'), ('b'), ('back\\\\slash')");
        }
    }

    @AfterEach
    void drop() throws SQLException {
        try (Connection c = DriverManager.getConnection(db.url(), db.user(), db.password());
                Statement st = c.createStatement()) {
            st.execute("DROP TABLE IF EXISTS wrapper_notes");
        }
        DriverManager.deregisterDriver(wrapper);
    }

    @ParameterizedTest
    @ValueSource(strings = {"0.1.0", "0.2.0.dev0"})
    void filterValuesMatchOnlyThemselves(String version) throws Exception {
        try (OssieEngine engine = OssieEngine.builder()
                .semanticModelYaml(MODEL.formatted(version))
                .jdbcUrl(WrapperDriver.wrap(db.url()))
                .credentials(db.user(), db.password())
                .build()) {
            assertEquals(0, count(engine, List.of("\\') OR note IN ('a", "zz")));
            assertEquals(1, count(engine, List.of("back\\slash", "zz")));
            assertEquals(2, count(engine, List.of("a", "b")));
            OssieResult raw = engine.executeSql("SELECT note FROM notes WHERE note = '\\'' OR note <> '");
            assertEquals(0, raw.getRecords().size());
        }
    }

    private static long count(OssieEngine engine, List<String> values) throws SQLException {
        OssieResult result = engine.execute(OssieQuery.builder()
                .factDataset("notes")
                .values("n")
                .filter("notes", "note", "IN", values)
                .build());
        return ((Number) result.getRecords().get(0).get("n")).longValue();
    }
}
