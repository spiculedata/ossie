/*
 *   Copyright 2026 Spicule Ltd
 *   Apache License, Version 2.0.
 */
package bi.saiku.ossie.sql.pushdown;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.Properties;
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
     * A column whose scale exceeds a connection's 19 digits fails with an error that names its type
     * once ({@code DECIMAL(38,30)}: DuckDB's type name already carries the precision and scale).
     */
    @Test
    void scaleBeyondTheConnectionFailsNamingTheTypeOnce() throws Exception {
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
        try (Connection c = DriverManager.getConnection(factoryUrl(doc), new Properties());
                Statement st = c.createStatement()) {
            SQLException e = assertThrows(SQLException.class, () -> st.executeQuery("SELECT \"s\" FROM \"wds\""));
            String message = rootMessage(e);
            assertTrue(message.contains("Column s of warehouse table wds is DECIMAL(38,30), which"), message);
            assertFalse(message.contains("(38, 30)"), message);
            try (ResultSet rs = st.executeQuery("SELECT \"id\" FROM \"wds\"")) {
                assertTrue(rs.next());
                assertEquals(1, rs.getInt(1));
            }
        }
    }
}
