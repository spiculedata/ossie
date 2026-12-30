/*
 *   Copyright 2026 Spicule Ltd
 *   Apache License, Version 2.0.
 */
package bi.saiku.ossie.sql.pushdown;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import bi.saiku.ossie.sql.OssieEngine;
import bi.saiku.ossie.sql.filters.LiveDatabase;
import java.math.BigDecimal;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.sql.Statement;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * MySQL {@code DECIMAL(p, s) UNSIGNED} columns: typed as {@code DECIMAL(p, s)} up to the 38 digits
 * a connection allows; a wider one is never computed with as a narrower type.
 */
class MySqlWideUnsignedDecimalTest {

    private static final String MODEL =
            """
            version: 0.2.0.dev0
            semantic_model:
            - name: m
              datasets:
              - {name: t, source: wud}
            """;

    private final LiveDatabase db = LiveDatabase.require("mysql");

    @BeforeEach
    void seed() throws SQLException {
        execute(
                "DROP TABLE IF EXISTS wud",
                "CREATE TABLE wud (id INT, ok DECIMAL(30, 2) UNSIGNED, wide DECIMAL(50, 2) UNSIGNED)",
                "INSERT INTO wud VALUES (1, 1234567890123456789012345.67, 123456789012345678901234567890123456789012.25)");
    }

    @AfterEach
    void drop() throws SQLException {
        execute("DROP TABLE IF EXISTS wud");
    }

    @Test
    void aColumnTheConnectionCanTypeIsExact() throws Exception {
        try (OssieEngine engine = engine()) {
            Object value = engine.executeSql("SELECT COALESCE(ok, 0) AS v FROM t")
                    .getRecords()
                    .get(0)
                    .values()
                    .iterator()
                    .next();
            assertEquals(0, new BigDecimal("1234567890123456789012345.67").compareTo(new BigDecimal(value.toString())));
        }
    }

    @Test
    void aWiderColumnIsNotComputedWithAsANarrowerType() throws Exception {
        try (OssieEngine engine = engine()) {
            assertThrows(Exception.class, () -> engine.executeSql("SELECT COALESCE(wide, 0) + 1 AS v FROM t"));
            assertEquals(1, engine.executeSql("SELECT id FROM t").getRecords().size());
        }
    }

    private OssieEngine engine() throws Exception {
        return OssieEngine.builder()
                .semanticModelYaml(MODEL)
                .jdbcUrl(db.url())
                .credentials(db.user(), db.password())
                .build();
    }

    private void execute(String... statements) throws SQLException {
        try (Connection c = DriverManager.getConnection(db.url(), db.user(), db.password());
                Statement st = c.createStatement()) {
            for (String sql : statements) st.execute(sql);
        }
    }
}
