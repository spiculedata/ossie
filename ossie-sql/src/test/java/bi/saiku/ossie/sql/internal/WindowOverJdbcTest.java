/*
 *   Copyright 2026 Spicule Ltd
 *   Apache License, Version 2.0.
 */
package bi.saiku.ossie.sql.internal;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.Properties;
import javax.sql.DataSource;
import org.apache.calcite.adapter.jdbc.JdbcSchema;
import org.apache.calcite.jdbc.CalciteConnection;
import org.apache.calcite.schema.SchemaPlus;
import org.apache.calcite.sql.SqlDialect;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

/**
 * A window function over a JDBC table whose dialect supports window functions (Postgres, MySQL,
 * DuckDB) must plan on every supported Calcite version. Calcite 1.42 fails these in the planner
 * unless the planner hook installed by {@link OssieSchemaFactory} is present. The warehouse here is
 * H2, reached through Ossie's DuckDB dialect (Calcite's Postgres dialect), so the test needs no
 * other database.
 */
class WindowOverJdbcTest {

    private static final String H2_URL = "jdbc:h2:mem:window_over_jdbc;DB_CLOSE_DELAY=-1";

    @BeforeAll
    static void createTable() throws Exception {
        try (Connection c = DriverManager.getConnection(H2_URL, "sa", "");
                Statement st = c.createStatement()) {
            st.execute("CREATE TABLE \"orders\" (\"id\" INT, \"amount\" INT)");
            st.execute("INSERT INTO \"orders\" VALUES (1, 10), (2, 30), (3, 20)");
        }
        Class.forName(OssieSchemaFactory.class.getName()); // installs the planner hook
    }

    private static List<String> query(SqlDialect dialect, String sql) throws Exception {
        Properties props = new Properties();
        props.setProperty("lex", "JAVA");
        try (Connection calcite = DriverManager.getConnection("jdbc:calcite:", props)) {
            SchemaPlus root = calcite.unwrap(CalciteConnection.class).getRootSchema();
            DataSource ds = JdbcSchema.dataSource(H2_URL, "org.h2.Driver", "sa", "");
            root.add("w", JdbcSchema.create(root, "w", ds, metaData -> dialect, null, "PUBLIC"));
            List<String> rows = new ArrayList<>();
            try (Statement st = calcite.createStatement();
                    ResultSet rs = st.executeQuery(sql)) {
                while (rs.next()) rows.add(rs.getInt(1) + "|" + rs.getLong(2));
            }
            return rows;
        }
    }

    @Test
    void rankOverJdbcTableWithWindowCapableDialect() throws Exception {
        List<String> rows = query(
                OssieSqlDialects.DUCKDB,
                "SELECT id, RANK() OVER (ORDER BY amount DESC) AS r FROM w.orders ORDER BY id");
        assertEquals(List.of("1|3", "2|1", "3|2"), rows);
    }

    @Test
    void runningSumOverJdbcTableWithWindowCapableDialect() throws Exception {
        List<String> rows = query(
                OssieSqlDialects.DUCKDB, "SELECT id, SUM(amount) OVER (ORDER BY id) AS s FROM w.orders ORDER BY id");
        assertEquals(List.of("1|10", "2|40", "3|60"), rows);
    }
}
