/*
 *   Copyright 2026 Spicule Ltd
 *   Apache License, Version 2.0.
 */
package bi.saiku.ossie.sql;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.Statement;
import java.util.List;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;

/**
 * Rows are keyed by column name, so two output columns of one name would lose one of them. A query
 * whose names collide, as strings or ignoring case, is rejected with {@code E_NAME_COLLISION}
 * ({@code wide_table_semantics.md}, Section 3.8.2), on the current and the legacy path.
 */
class OutputColumnNamesTest {

    private static final String JDBC_URL = "jdbc:h2:mem:output-column-names;DB_CLOSE_DELAY=-1";

    /**
     * The field {@code orders.total} and a model metric named {@code orders.total}: a dimension is
     * named {@code dataset.field} and a model metric by its name, so their columns share a name.
     */
    private static final String CURRENT =
            """
            version: 0.3.0.dev0
            name: M
            datasets:
            - name: orders
              source: NAMES_ORDERS
              primary_key: [id]
              fields:
              - {name: id, expression: {sql: ID}}
              - {name: total, expression: {sql: PRICE}}
              metrics:
              - {name: n, expression: {sql: COUNT(id)}}
            metrics:
            - {name: orders.total, expression: {sql: SUM(orders.total)}}
            """;

    /**
     * A legacy shelf names a dimension {@code dataset.field} and a metric by its model-level name,
     * so a model metric named {@code orders.total} collides with the field {@code total}.
     */
    private static final String LEGACY =
            """
            version: 0.1.0
            semantic_model:
            - name: M
              datasets:
              - name: orders
                source: NAMES_ORDERS
                primary_key: [ID]
                fields:
                - {name: id, expression: {dialects: [{dialect: ANSI_SQL, expression: ID}]}}
                - {name: total, expression: {dialects: [{dialect: ANSI_SQL, expression: PRICE}]}}
              metrics:
              - {name: orders.total, expression: {dialects: [{dialect: ANSI_SQL, expression: SUM(PRICE)}]}}
              - {name: orders.n, expression: {dialects: [{dialect: ANSI_SQL, expression: COUNT(ID)}]}}
            """;

    @BeforeAll
    static void seed() throws Exception {
        try (Connection c = DriverManager.getConnection(JDBC_URL, "sa", "");
                Statement st = c.createStatement()) {
            st.execute("CREATE TABLE NAMES_ORDERS (ID INT, PRICE DECIMAL(10,2))");
            st.execute("INSERT INTO NAMES_ORDERS VALUES (1, 10.00), (2, 5.00), (3, 5.00)");
        }
    }

    private static OssieEngine engine(String yaml) throws IOException {
        return OssieEngine.builder()
                .semanticModelYaml(yaml)
                .jdbcUrl(JDBC_URL)
                .credentials("sa", "")
                .build();
    }

    private static OssieQuery.Builder query() {
        return OssieQuery.builder().factDataset("orders");
    }

    private static void assertCollision(OssieEngine engine, OssieQuery query, String name) {
        Executable run = () -> engine.execute(query);
        OssieQueryException e = assertThrows(OssieQueryException.class, run);
        assertEquals("E_NAME_COLLISION", e.getCode(), e.getMessage());
        assertTrue(e.getMessage().contains("'" + name + "'"), e.getMessage());
    }

    @Test
    void aFieldAndAMetricOfOneNameAreRejectedInsteadOfLosingAColumn() throws Exception {
        for (String yaml : List.of(CURRENT, LEGACY)) {
            try (OssieEngine engine = engine(yaml)) {
                assertCollision(
                        engine,
                        query().rows("orders", "total").values("orders.total").build(),
                        "orders.total");
            }
        }
    }

    @Test
    void namesThatDifferOnlyInCaseCollide() throws Exception {
        for (String yaml : List.of(CURRENT, LEGACY)) {
            try (OssieEngine engine = engine(yaml)) {
                assertCollision(
                        engine,
                        query().rows("ORDERS", "total").values("orders.total").build(),
                        "orders.total");
            }
        }
    }

    @Test
    void aMetricListedTwiceCollides() throws Exception {
        for (String yaml : List.of(CURRENT, LEGACY)) {
            try (OssieEngine engine = engine(yaml)) {
                OssieQuery q =
                        query().values("orders.n").values("orders.n", "MAX").build();
                assertCollision(engine, q, "orders.n");
            }
        }
    }

    @Test
    void aDimensionListedTwiceCollides() throws Exception {
        for (String yaml : List.of(CURRENT, LEGACY)) {
            try (OssieEngine engine = engine(yaml)) {
                OssieQuery q = query().rows("orders", "id")
                        .columns("orders", "id")
                        .values("orders.n")
                        .build();
                assertCollision(engine, q, "orders.id");
            }
        }
    }

    @Test
    void distinctNamesKeepEveryColumn() throws Exception {
        for (String yaml : List.of(CURRENT, LEGACY)) {
            try (OssieEngine engine = engine(yaml)) {
                OssieResult r = engine.execute(
                        query().rows("orders", "total").values("orders.n").build());
                assertEquals(2, r.getRecords().size(), r.getGeneratedSql());
                assertEquals(2, r.getRecords().get(0).size(), r.getGeneratedSql());
            }
        }
    }
}
