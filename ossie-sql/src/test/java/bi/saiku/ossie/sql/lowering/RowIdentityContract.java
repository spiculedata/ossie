/*
 *   Copyright 2026 Spicule Ltd
 *   Apache License, Version 2.0.
 */
package bi.saiku.ossie.sql.lowering;

import static org.junit.jupiter.api.Assertions.assertEquals;

import bi.saiku.ossie.sql.OssieEngine;
import bi.saiku.ossie.sql.OssieQuery;
import bi.saiku.ossie.sql.OssieResult;
import java.math.BigDecimal;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.TestInstance;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * A home row counts once in each group it matches, even when the home dataset declares no primary
 * key (or a computed one) and the data violates a relationship's declared cardinality (Layer 3
 * Section 4: "When the data violates it, the result is still that of the Layer 2 lowering, in which
 * a home row counts once in each group it matches after the filter"). Customer 1 matches two order
 * rows with id 1; customer 3 is two identical rows (two source rows) matching two order rows with
 * id 3. Runs on every warehouse through the shelf path.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
public abstract class RowIdentityContract {

    private static final String DOC =
            """
            version: 0.3.0.dev0
            name: Rid
            datasets:
            - name: customers
              source: rid_cust
              %s
              fields:
              - {name: id, expression: {sql: id}}
              - {name: key, expression: {sql: "id + 0"}}
              - {name: amount, expression: {sql: amount}}
              metrics:
              - {name: n, expression: {sql: COUNT(id)}}
              - {name: total, expression: {sql: SUM(amount)}}
            - name: orders
              source: rid_orders
              fields:
              - {name: id, expression: {sql: id}}
              - {name: ver, expression: {sql: ver}}
              - {name: cust, expression: {sql: cust}}
            relationships:
            - {name: c_o, from: customers, to: orders, from_columns: [id], to_columns: [cust]}
            metrics:
            - {name: model_total, expression: {sql: SUM(customers.amount)}}
            """;

    protected abstract String jdbcUrl();

    protected String user() {
        return null;
    }

    protected String password() {
        return null;
    }

    @BeforeAll
    void seed() throws SQLException {
        try (Connection c = DriverManager.getConnection(jdbcUrl(), user(), password());
                Statement st = c.createStatement()) {
            st.execute("DROP TABLE IF EXISTS rid_cust");
            st.execute("DROP TABLE IF EXISTS rid_orders");
            st.execute("CREATE TABLE rid_cust (id INT, amount INT)");
            st.execute("CREATE TABLE rid_orders (id INT, ver INT, cust INT)");
            st.execute("INSERT INTO rid_cust VALUES (1, 10), (2, 20), (3, 30), (3, 30)");
            st.execute("INSERT INTO rid_orders VALUES (1, 1, 1), (1, 2, 1), (2, 1, 2), (3, 1, 3), (3, 2, 3)");
        }
    }

    /** No primary key, and a primary key whose field is computed (no plain column to identify a row). */
    @ParameterizedTest
    @ValueSource(strings = {"", "primary_key: [key]"})
    void eachHomeRowCountsOncePerGroup(String primaryKey) throws Exception {
        List<String> rows = rows(
                primaryKey,
                OssieQuery.builder()
                        .rows("orders", "id")
                        .values("customers.n")
                        .values("customers.total")
                        .values("model_total"));
        assertEquals(List.of("1|1|10|10", "2|1|20|20", "3|2|60|60"), rows);
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "primary_key: [key]"})
    void aFilterOnTheJoinedDatasetKeepsEachHomeRowOnce(String primaryKey) throws Exception {
        List<String> rows = rows(
                primaryKey,
                OssieQuery.builder()
                        .values("customers.n")
                        .values("customers.total")
                        .filter("orders", "id", "IN", List.of("1", "3")));
        assertEquals(List.of("3|70"), rows);
    }

    private List<String> rows(String primaryKey, OssieQuery.Builder query) throws Exception {
        try (OssieEngine engine = OssieEngine.builder()
                .semanticModelYaml(DOC.formatted(primaryKey))
                .jdbcUrl(jdbcUrl())
                .credentials(user(), password())
                .build()) {
            OssieResult result = engine.execute(query.factDataset("customers").build());
            List<String> rows = new ArrayList<>();
            for (Map<String, Object> r : result.getRecords()) {
                List<String> cells = new ArrayList<>();
                for (Object v : r.values())
                    cells.add(
                            v == null
                                    ? "null"
                                    : new BigDecimal(v.toString())
                                            .stripTrailingZeros()
                                            .toPlainString());
                rows.add(String.join("|", cells));
            }
            rows.sort(null);
            return rows;
        }
    }
}
