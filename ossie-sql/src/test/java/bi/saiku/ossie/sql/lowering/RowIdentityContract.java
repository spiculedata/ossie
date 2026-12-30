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
 * id 3. Customers 1 and 3 are in region X, which the regions dataset declares as its primary key
 * but holds twice. Runs on every warehouse through the shelf path.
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
              - {name: reg, expression: {sql: reg}}
              metrics:
              - {name: n, expression: {sql: COUNT(id)}}
              - {name: total, expression: {sql: SUM(amount)}}
            - name: orders
              source: rid_orders
              fields:
              - {name: id, expression: {sql: id}}
              - {name: ver, expression: {sql: ver}}
              - {name: cust, expression: {sql: cust}}
            - name: regions
              source: rid_reg
              primary_key: [code]
              fields:
              - {name: code, expression: {sql: code}}
              - {name: label, expression: {sql: label}}
            relationships:
            - {name: c_o, from: customers, to: orders, from_columns: [id], to_columns: [cust]}
            - {name: c_r, from: customers, to: regions, from_columns: [reg], to_columns: [code]}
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
            st.execute("DROP TABLE IF EXISTS rid_reg");
            st.execute("CREATE TABLE rid_cust (id INT, amount INT, reg VARCHAR(4))");
            st.execute("CREATE TABLE rid_reg (code VARCHAR(4), label VARCHAR(8))");
            st.execute("CREATE TABLE rid_orders (id INT, ver INT, cust INT)");
            st.execute("INSERT INTO rid_cust VALUES (1, 10, 'X'), (2, 20, 'Y'), (3, 30, 'X'), (3, 30, 'X')");
            // the declared primary key of regions is not unique: X is two identical rows
            st.execute("INSERT INTO rid_reg VALUES ('X', 'East'), ('X', 'East'), ('Y', 'West')");
            st.execute("INSERT INTO rid_orders VALUES (1, 1, 1), (1, 2, 1), (2, 1, 2), (3, 1, 3), (3, 2, 3)");
        }
    }

    /** No primary key, and a primary key whose field is computed (no plain column to identify a row). */
    @ParameterizedTest
    @ValueSource(strings = {"", "primary_key: [key]", "primary_key: [id]"})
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
    @ValueSource(strings = {"", "primary_key: [key]", "primary_key: [id]"})
    void aFilterOnTheJoinedDatasetKeepsEachHomeRowOnce(String primaryKey) throws Exception {
        List<String> rows = rows(
                primaryKey,
                OssieQuery.builder()
                        .values("customers.n")
                        .values("customers.total")
                        .filter("orders", "id", "IN", List.of("1", "3")));
        assertEquals(List.of("3|70"), rows);
    }

    /**
     * A declared primary key is not trusted to be unique (Layer 3: "the result is that of the Layer 2
     * lowering whether or not the data satisfies the declared cardinality"): a joined dataset whose
     * key repeats does not repeat home rows, and home rows that repeat one key value still count.
     */
    @ParameterizedTest
    @ValueSource(strings = {"", "primary_key: [key]", "primary_key: [id]"})
    void aDeclaredPrimaryKeyThatRepeatsDoesNotChangeTheCount(String primaryKey) throws Exception {
        assertEquals(
                List.of("East|3|70", "West|1|20"),
                rows(
                        primaryKey,
                        OssieQuery.builder()
                                .rows("regions", "label")
                                .values("customers.n")
                                .values("customers.total")));
        assertEquals(
                List.of("3|70"),
                rows(
                        primaryKey,
                        OssieQuery.builder()
                                .values("customers.n")
                                .values("customers.total")
                                .filter("regions", "label", "IN", List.of("East"))));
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
                for (Object v : r.values()) {
                    if (v == null) cells.add("null");
                    else if (v instanceof Number)
                        cells.add(new BigDecimal(v.toString())
                                .stripTrailingZeros()
                                .toPlainString());
                    else cells.add(v.toString());
                }
                rows.add(String.join("|", cells));
            }
            rows.sort(null);
            return rows;
        }
    }
}
