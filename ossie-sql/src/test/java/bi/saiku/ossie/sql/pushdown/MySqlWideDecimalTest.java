/*
 *   Copyright 2026 Spicule Ltd
 *   Apache License, Version 2.0.
 */
package bi.saiku.ossie.sql.pushdown;

import bi.saiku.ossie.sql.filters.LiveDatabase;
import org.junit.jupiter.api.Test;

/**
 * {@link WideDecimalContract} on a live MySQL server; skipped unless {@code ossie.test.mysql.url}
 * (or {@code OSSIE_TEST_MYSQL_URL}) is set. MySQL's {@code CAST} to a narrower DECIMAL clamps.
 */
class MySqlWideDecimalTest extends WideDecimalContract {

    private final LiveDatabase db = LiveDatabase.require("mysql");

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

    @Override
    protected boolean castsClamp() {
        return true;
    }

    /** A DECIMAL(65, 30) column has more digits than any connection allows: a clear error. */
    @Test
    void columnWiderThan38DigitsFailsClearly() throws Exception {
        execute(
                "DROP TABLE IF EXISTS wd65",
                "CREATE TABLE wd65 (id INT, x DECIMAL(65,30))",
                "INSERT INTO wd65 VALUES (1, 12345678901234567890123456789012345.5)");
        String doc =
                """
                version: 0.2.0.dev0
                semantic_model:
                - name: Wide
                  datasets:
                  - name: wd65
                    source: wd65
                    fields:
                    - name: id
                      expression: {dialects: [{dialect: ANSI_SQL, expression: id}]}
                """;
        assertFailsOnEveryPath(
                doc, "0.2.0.dev0", "SELECT COALESCE(\"x\", 0) FROM \"wd65\"", "Column x", "DECIMAL(65, 30)");
    }
}
