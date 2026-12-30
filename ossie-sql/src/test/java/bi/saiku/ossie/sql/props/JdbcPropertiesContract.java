/*
 *   Copyright 2026 Spicule Ltd
 *   Apache License, Version 2.0.
 */
package bi.saiku.ossie.sql.props;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import bi.saiku.ossie.sql.OssieEngine;
import bi.saiku.ossie.sql.OssieQuery;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.Properties;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;

/**
 * Properties given to {@link OssieEngine.Builder#jdbcProperties} reach the warehouse driver: a
 * property that sets the session's default schema changes the table an unqualified source reads
 * (the default schema's {@code xp_src} holds 100, the other schema's 7), and a value the driver
 * rejects fails the query. Before, they were dropped, so such a setting was silently ignored.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
public abstract class JdbcPropertiesContract {

    private static final String DOC =
            """
            version: 0.3.0.dev0
            name: Xp
            datasets:
            - name: d
              source: xp_src
              fields:
              - {name: v, expression: {sql: v}}
              metrics:
              - {name: total, expression: {sql: SUM(v)}}
            """;

    protected abstract String jdbcUrl();

    protected String user() {
        return null;
    }

    protected String password() {
        return null;
    }

    /** Driver properties that make {@code xp_other} the session's default schema; null if untested. */
    protected abstract Properties otherSchemaProperties();

    /** Driver properties with a value the driver rejects. */
    protected abstract Properties rejectedProperties();

    @BeforeAll
    void seed() throws SQLException {
        try (Connection c = DriverManager.getConnection(jdbcUrl(), user(), password());
                Statement st = c.createStatement()) {
            st.execute("DROP TABLE IF EXISTS xp_src");
            st.execute("CREATE TABLE xp_src (v INT)");
            st.execute("INSERT INTO xp_src VALUES (60), (40)");
            if (otherSchemaProperties() == null) return;
            st.execute("CREATE SCHEMA IF NOT EXISTS xp_other");
            st.execute("DROP TABLE IF EXISTS xp_other.xp_src");
            st.execute("CREATE TABLE xp_other.xp_src (v INT)");
            st.execute("INSERT INTO xp_other.xp_src VALUES (3), (4)");
        }
    }

    @Test
    void withoutPropertiesTheDefaultSchemaIsRead() throws Exception {
        assertTotals(new Properties(), 100);
    }

    @Test
    void aDefaultSchemaPropertyReachesTheDriver() throws Exception {
        Properties props = otherSchemaProperties();
        Assumptions.assumeTrue(props != null, "no second schema on this warehouse");
        assertTotals(props, 7);
    }

    @Test
    void aValueTheDriverRejectsFailsTheQuery() throws Exception {
        try (OssieEngine engine = engine(rejectedProperties())) {
            assertThrows(Exception.class, () -> shelfTotal(engine));
            assertThrows(Exception.class, () -> engine.executeSql("SELECT SUM(\"v\") FROM \"d\""));
        }
    }

    private void assertTotals(Properties props, int expected) throws Exception {
        try (OssieEngine engine = engine(props)) {
            assertEquals(expected, shelfTotal(engine), "shelf");
            Object raw = engine.executeSql("SELECT SUM(\"v\") AS s FROM \"d\"")
                    .getRecords()
                    .get(0)
                    .get("S");
            assertEquals(expected, ((Number) raw).intValue(), "executeSql");
            try (Connection c = engine.openConnection();
                    Statement st = c.createStatement();
                    ResultSet rs = st.executeQuery("SELECT SUM(\"v\") FROM \"d\"")) {
                rs.next();
                assertEquals(expected, rs.getInt(1), "openConnection");
            }
        }
    }

    private static int shelfTotal(OssieEngine engine) throws Exception {
        Object total = engine.execute(
                        OssieQuery.builder().factDataset("d").values("d.total").build())
                .getRecords()
                .get(0)
                .get("d.total");
        return ((Number) total).intValue();
    }

    private OssieEngine engine(Properties props) throws Exception {
        return OssieEngine.builder()
                .semanticModelYaml(DOC)
                .jdbcUrl(jdbcUrl())
                .credentials(user(), password())
                .jdbcProperties(props)
                .build();
    }

    static Properties of(String key, String value) {
        Properties props = new Properties();
        props.setProperty(key, value);
        return props;
    }
}
