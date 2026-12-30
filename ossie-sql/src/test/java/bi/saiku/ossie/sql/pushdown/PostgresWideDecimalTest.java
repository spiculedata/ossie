/*
 *   Copyright 2026 Spicule Ltd
 *   Apache License, Version 2.0.
 */
package bi.saiku.ossie.sql.pushdown;

import bi.saiku.ossie.sql.filters.LiveDatabase;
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

    /**
     * A {@code numeric} column without a precision holds values of any scale, which Calcite typed
     * {@code DECIMAL(19, 0)}: {@code COALESCE(n, 0)} of 1.2345 returned 1. It now fails clearly.
     */
    @ParameterizedTest
    @ValueSource(strings = {"0.3.0.dev0", "0.2.0.dev0"})
    void numericWithoutPrecisionFailsClearly(String version) throws Exception {
        execute(
                "DROP TABLE IF EXISTS wdn",
                "CREATE TABLE wdn (id INT, n NUMERIC)",
                "INSERT INTO wdn VALUES (1, 1.2345)");
        String doc = version.equals("0.3.0.dev0")
                ? """
                  version: 0.3.0.dev0
                  name: Wide
                  datasets:
                  - name: wdn
                    source: wdn
                    primary_key: [id]
                    fields:
                    - {name: id, expression: {sql: "id"}}
                  """
                : """
                  version: 0.2.0.dev0
                  semantic_model:
                  - name: Wide
                    datasets:
                    - name: wdn
                      source: wdn
                      fields:
                      - name: id
                        expression: {dialects: [{dialect: ANSI_SQL, expression: id}]}
                  """;
        assertFailsOnEveryPath(
                doc, version, "SELECT COALESCE(\"n\", 0) FROM \"wdn\"", "Column n", "without a declared precision");
    }
}
