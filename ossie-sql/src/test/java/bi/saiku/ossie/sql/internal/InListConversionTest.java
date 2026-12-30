/*
 *   Copyright 2026 Spicule Ltd
 *   Apache License, Version 2.0.
 */
package bi.saiku.ossie.sql.internal;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.Properties;
import java.util.stream.Collectors;
import java.util.stream.IntStream;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

/**
 * Long IN lists stay predicates on connections with an Ossie schema, and other Calcite connections
 * in the same JVM keep Calcite's default of converting them to a join with {@code VALUES}.
 */
class InListConversionTest {

    private static final String H2_URL = "jdbc:h2:mem:in_list_conversion;DB_CLOSE_DELAY=-1";

    private static final String DOC =
            """
            version: 0.3.0.dev0
            name: Il
            datasets:
            - name: t
              source: il_vals
              primary_key: [id]
              fields:
              - {name: id, expression: {sql: id}}
              - {name: c, expression: {sql: c}}
            """;

    /** 25 values: above Calcite's default threshold of 20. */
    private static final String LIST =
            IntStream.range(0, 25).mapToObj(i -> "'v" + i + "'").collect(Collectors.joining(", "));

    @BeforeAll
    static void seed() throws SQLException {
        try (Connection c = DriverManager.getConnection(H2_URL, "sa", "");
                Statement st = c.createStatement()) {
            st.execute("CREATE TABLE IF NOT EXISTS il_vals (id INT PRIMARY KEY, c CHAR(8))");
        }
    }

    @Test
    void longInListOnOssieConnectionStaysAPredicate() throws SQLException {
        try (Connection calcite = ossieConnection()) {
            String plan = logicalPlan(calcite, "SELECT COUNT(*) FROM \"t\" WHERE \"t\".\"c\" IN (" + LIST + ")");
            assertTrue(plan.contains("OR(="), plan);
            assertFalse(plan.contains("LogicalValues"), plan);
        }
    }

    @Test
    void longInListOnOtherConnectionsKeepsCalcitesDefault() throws SQLException {
        try (Connection ossie = ossieConnection();
                Connection plain = DriverManager.getConnection("jdbc:calcite:")) {
            String sql = "SELECT COUNT(*) FROM (VALUES ('a'), ('b')) AS x (c) WHERE c IN (" + LIST + ")";
            logicalPlan(ossie, "SELECT COUNT(*) FROM \"t\" WHERE \"t\".\"c\" IN (" + LIST + ")");
            String plan = logicalPlan(plain, sql);
            assertTrue(plan.contains("IN(") && plan.contains("LogicalValues(tuples=[[{ 'v0"), plan);
        }
    }

    private static Connection ossieConnection() throws SQLException {
        Properties props = OssieSchemaFactory.connectionProperties("0.3.0.dev0");
        props.setProperty(
                "model",
                "inline:{\"version\":\"1.0\",\"defaultSchema\":\"Il\",\"schemas\":[{\"name\":\"Il\",\"type\":\"custom\","
                        + "\"factory\":\"" + OssieSchemaFactory.class.getName() + "\",\"operand\":{"
                        + "\"" + OssieSchemaFactory.OP_OSSIE_YAML_INLINE + "\":\"" + DOC.replace("\n", "\\n") + "\","
                        + "\"" + OssieSchemaFactory.OP_JDBC_URL + "\":\"" + H2_URL + "\","
                        + "\"" + OssieSchemaFactory.OP_JDBC_USER + "\":\"sa\","
                        + "\"" + OssieSchemaFactory.OP_JDBC_PASSWORD + "\":\"\"}}]}");
        props.setProperty("caseSensitive", "false");
        return DriverManager.getConnection("jdbc:calcite:", props);
    }

    /** The plan as Calcite converts the query, before it optimizes it. */
    private static String logicalPlan(Connection c, String sql) throws SQLException {
        try (Statement st = c.createStatement();
                ResultSet rs = st.executeQuery("EXPLAIN PLAN WITHOUT IMPLEMENTATION FOR " + sql)) {
            StringBuilder plan = new StringBuilder();
            while (rs.next()) plan.append(rs.getString(1));
            return plan.toString();
        }
    }
}
