/*
 *   Copyright 2026 Spicule Ltd
 *   Apache License, Version 2.0.
 */
package bi.saiku.ossie.sql.pushdown;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import bi.saiku.ossie.sql.internal.OssieSchemaFactory;
import java.math.BigDecimal;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.Statement;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** {@link WideDecimalContract} on DuckDB. */
class DuckDbWideDecimalTest extends WideDecimalContract {

    @TempDir
    static Path dir;

    @Override
    protected String jdbcUrl() {
        return "jdbc:duckdb:" + dir.resolve("wide.duckdb").toAbsolutePath();
    }

    /** DuckDB divides DECIMALs in DOUBLE; the exact quotient comes with the DECIMAL division fix. */
    @Override
    protected boolean dividesDecimalsExactly() {
        return false;
    }

    /**
     * A column whose scale exceeds Calcite's default 19 digits is read exactly: every Ossie connection
     * allows 38 (#35).
     */
    @Test
    void aScaleOfThirtyDigitsIsReadExactly() throws Exception {
        execute(
                "DROP TABLE IF EXISTS wds",
                "CREATE TABLE wds (id INT, s DECIMAL(38, 30))",
                "INSERT INTO wds VALUES (1, 0.5)");
        String doc =
                """
                version: 0.2.0.dev0
                semantic_model:
                - name: Wide
                  datasets:
                  - name: wds
                    source: wds
                    fields:
                    - name: id
                      expression: {dialects: [{dialect: ANSI_SQL, expression: id}]}
                """;
        try (Connection c = DriverManager.getConnection(
                        factoryUrl(doc), OssieSchemaFactory.connectionProperties("0.2.0.dev0"));
                Statement st = c.createStatement()) {
            try (ResultSet rs = st.executeQuery("SELECT \"s\" FROM \"wds\"")) {
                assertTrue(rs.next());
                assertEquals(0, new BigDecimal("0.5").compareTo(rs.getBigDecimal(1)));
            }
            try (ResultSet rs = st.executeQuery("SELECT \"id\" FROM \"wds\"")) {
                assertTrue(rs.next());
                assertEquals(1, rs.getInt(1));
            }
        }
    }
}
