/*
 *   Copyright 2026 Spicule Ltd
 *   Apache License, Version 2.0.
 */
package bi.saiku.ossie.sql;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;

/**
 * Shelf queries on {@code 0.3.0.dev0} documents follow the Layer 3 wide-table lowering of the
 * Apache Ossie specification ({@code wide_table_semantics.md} Section 5): each metric is split
 * into components, each home dataset is evaluated in its own branch with {@code LEFT JOIN}s along
 * directed (to-one) paths, and branches are combined over the union of their keys, a missing
 * branch row giving each component its empty-input value.
 */
class WideTableLoweringTest {

    /** Orders with a NULL and an orphan customer key, lines on the to-many side of orders. */
    static final String SHOP =
            """
            version: 0.3.0.dev0
            name: Shop
            datasets:
            - name: orders
              source: W_ORDERS
              primary_key: [order_id]
              fields:
              - {name: order_id, expression: {sql: ID}}
              - {name: customer_id, expression: {sql: CUSTOMER_ID}}
              - {name: amount, expression: {sql: AMOUNT}}
              - {name: qty, expression: {sql: QTY}}
              metrics:
              - {name: total_amount, expression: {sql: SUM(amount)}}
              - {name: order_count, expression: {sql: COUNT(order_id)}}
              - {name: distinct_customers, expression: {sql: COUNT(DISTINCT customer_id)}}
            - name: customers
              source: W_CUSTOMERS
              primary_key: [customer_id]
              fields:
              - {name: customer_id, expression: {sql: ID}}
              - {name: region, expression: {sql: REGION}}
              metrics:
              - {name: customer_count, expression: {sql: COUNT(customer_id)}}
            - name: order_lines
              source: W_LINES
              primary_key: [line_id]
              fields:
              - {name: line_id, expression: {sql: ID}}
              - {name: order_id, expression: {sql: ORDER_ID}}
              - {name: product, expression: {sql: PRODUCT}}
              - {name: line_amt, expression: {sql: LINE_AMT}}
            relationships:
            - {name: orders_to_customers, from: orders, to: customers, from_columns: [customer_id],
               to_columns: [customer_id], cardinality: ManyToOne}
            - {name: lines_to_orders, from: order_lines, to: orders, from_columns: [order_id],
               to_columns: [order_id], cardinality: ManyToOne}
            metrics:
            - {name: revenue, expression: {sql: SUM(orders.amount)}}
            - name: revenue_per_customer
              expression: {sql: AGG(orders.total_amount) / COUNT(DISTINCT customers.customer_id)}
            - {name: avg_order, expression: {sql: AGG(orders.total_amount) / AGG(orders.order_count)}}
            - {name: line_revenue, expression: {sql: SUM(order_lines.line_amt)}}
            - {name: unaggregated, expression: {sql: SUM(orders.amount) * customers.customer_id}}
            - {name: two_dataset_sum, expression: {sql: SUM(orders.amount * customers.customer_id)}}
            - {name: star_count, expression: {sql: COUNT(*)}}
            - name: foreign_filter
              expression: {sql: "SUM(orders.amount) FILTER (WHERE customers.region = 'EAST')"}
            - {name: windowed, expression: {sql: SUM(orders.amount) OVER ()}}
            """;

    /** The data of Appendix B.1 / B.2 / B.4, plus a NULL-customer order and two date roles. */
    static final String APPENDIX =
            """
            version: 0.3.0.dev0
            name: Appendix
            datasets:
            - name: customers
              source: B_CUSTOMERS
              primary_key: [customer_id]
              fields:
              - {name: customer_id, expression: {sql: ID}}
              - {name: region, expression: {sql: REGION}}
              metrics:
              - {name: customer_count, expression: {sql: COUNT(customer_id)}}
            - name: orders
              source: B_ORDERS
              primary_key: [order_id]
              fields:
              - {name: order_id, expression: {sql: ID}}
              - {name: customer_id, expression: {sql: CUSTOMER_ID}}
              - {name: amount, expression: {sql: AMOUNT}}
              - {name: odate, expression: {sql: ODATE}}
              - {name: sdate, expression: {sql: SDATE}}
              metrics:
              - {name: total_revenue, expression: {sql: SUM(amount)}}
              - {name: rev0, expression: {sql: "COALESCE(SUM(amount), 0)"}}
              - {name: avg_amt, expression: {sql: "SUM(amount) / NULLIF(COUNT(*), 0)"}}
            - name: returns
              source: B_RETURNS
              primary_key: [return_id]
              fields:
              - {name: return_id, expression: {sql: ID}}
              - {name: customer_id, expression: {sql: CUSTOMER_ID}}
              - {name: amount, expression: {sql: AMOUNT}}
              metrics:
              - {name: total_returns, expression: {sql: SUM(amount)}}
              - {name: ret0, expression: {sql: "COALESCE(SUM(amount), 0)"}}
            - name: visits
              source: B_VISITS
              primary_key: [visit_id]
              fields:
              - {name: visit_id, expression: {sql: ID}}
              - {name: customer_id, expression: {sql: CUSTOMER_ID}}
              metrics:
              - {name: visit_count, expression: {sql: COUNT(*)}}
            - name: tickets
              source: B_TICKETS
              primary_key: [ticket_id]
              fields:
              - {name: ticket_id, expression: {sql: ID}}
              metrics:
              - {name: ticket_count, expression: {sql: COUNT(*)}}
            - name: dates
              source: B_DATES
              primary_key: [date_id]
              fields:
              - {name: date_id, expression: {sql: ID}}
              - {name: yr, expression: {sql: YR}}
            relationships:
            - {name: orders_to_customers, from: orders, to: customers, from_columns: [customer_id],
               to_columns: [customer_id]}
            - {name: returns_to_customers, from: returns, to: customers, from_columns: [customer_id],
               to_columns: [customer_id]}
            - {name: visits_to_customers, from: visits, to: customers, from_columns: [customer_id],
               to_columns: [customer_id]}
            - {name: order_date, from: orders, to: dates, from_columns: [odate], to_columns: [date_id]}
            - {name: ship_date, from: orders, to: dates, from_columns: [sdate], to_columns: [date_id]}
            metrics:
            - name: revenue_per_customer
              expression: {sql: SUM(orders.amount) / COUNT(DISTINCT customers.customer_id)}
            - {name: net_agg, expression: {sql: 'AGG(orders.rev0) - AGG("returns".ret0)'}}
            """;

    /**
     * A relationship declared ManyToOne from customers to orders whose data violates it: order id 1
     * has two versions, so customer 1 matches two order rows with the same id.
     */
    static final String VIOLATED =
            """
            version: 0.3.0.dev0
            name: Violated
            datasets:
            - name: customers
              source: V_CUSTOMERS
              primary_key: [id]
              fields:
              - {name: id, expression: {sql: ID}}
              - {name: amount, expression: {sql: AMOUNT}}
              metrics:
              - {name: n, expression: {sql: COUNT(id)}}
              - {name: total, expression: {sql: SUM(amount)}}
            - name: orders
              source: V_ORDERS
              fields:
              - {name: id, expression: {sql: ID}}
              - {name: cust, expression: {sql: CUST}}
            relationships:
            - {name: c_o, from: customers, to: orders, from_columns: [id], to_columns: [cust]}
            """;

    private static Path warehouseDir;
    private static String jdbcUrl;

    @BeforeAll
    static void seedH2() throws Exception {
        warehouseDir = Files.createTempDirectory("ossie-wide-table-");
        jdbcUrl = "jdbc:h2:" + warehouseDir.resolve("w").toAbsolutePath() + ";AUTO_SERVER=TRUE";
        try (Connection conn = DriverManager.getConnection(jdbcUrl, "sa", "");
                Statement st = conn.createStatement()) {
            st.execute("CREATE TABLE W_CUSTOMERS (ID INT, REGION VARCHAR(10))");
            st.execute("CREATE TABLE W_ORDERS (ID INT, CUSTOMER_ID INT, AMOUNT DECIMAL(10,2), QTY INT)");
            st.execute("CREATE TABLE W_LINES (ID INT, ORDER_ID INT, PRODUCT VARCHAR(10), LINE_AMT DECIMAL(10,2))");
            st.execute("INSERT INTO W_CUSTOMERS VALUES (1,'EAST'),(2,'EAST'),(3,'WEST'),(4,'NORTH')");
            st.execute("INSERT INTO W_ORDERS VALUES (1,1,100.00,1),(2,1,50.00,2),(3,2,200.00,3),(4,3,300.00,4),"
                    + "(5,NULL,1000.00,5),(6,99,7.00,NULL),(7,3,NULL,1)");
            st.execute("INSERT INTO W_LINES VALUES (1,1,'p1',60),(2,1,'p2',40),(3,2,'p1',10),(4,2,'p2',20),"
                    + "(5,2,'p3',20),(6,3,'p1',200),(7,4,'p2',300)");

            st.execute("CREATE TABLE B_CUSTOMERS (ID VARCHAR(4), REGION VARCHAR(10))");
            st.execute(
                    "CREATE TABLE B_ORDERS (ID VARCHAR(4), CUSTOMER_ID VARCHAR(4), AMOUNT INT, ODATE INT, SDATE INT)");
            st.execute("CREATE TABLE B_RETURNS (ID VARCHAR(4), CUSTOMER_ID VARCHAR(4), AMOUNT INT)");
            st.execute("CREATE TABLE B_VISITS (ID VARCHAR(4), CUSTOMER_ID VARCHAR(4))");
            st.execute("CREATE TABLE B_TICKETS (ID VARCHAR(4))");
            st.execute("CREATE TABLE B_DATES (ID INT, YR INT)");
            st.execute("INSERT INTO B_CUSTOMERS VALUES ('C1','EAST'),('C2','EAST'),('C3','WEST'),('C4','NORTH')");
            st.execute("INSERT INTO B_ORDERS VALUES ('O1','C1',100,1,1),('O2','C1',200,1,2),('O3','C2',50,2,2),"
                    + "('O4','C3',300,2,2)");
            st.execute("INSERT INTO B_RETURNS VALUES ('R1','C1',25),('R2','C4',10)");
            st.execute("INSERT INTO B_VISITS VALUES ('V1','C4'),('V2','C4'),('V3','C3')");
            st.execute("INSERT INTO B_TICKETS VALUES ('T1'),('T2'),('T3')");
            st.execute("INSERT INTO B_DATES VALUES (1,2023),(2,2024)");

            st.execute("CREATE TABLE V_CUSTOMERS (ID INT, AMOUNT INT)");
            st.execute("CREATE TABLE V_ORDERS (ID INT, VER INT, CUST INT)");
            st.execute("INSERT INTO V_CUSTOMERS VALUES (1,10),(2,20)");
            st.execute("INSERT INTO V_ORDERS VALUES (1,1,1),(1,2,1),(2,1,2)");
        }
    }

    @AfterAll
    static void teardown() throws IOException {
        try (var walk = Files.walk(warehouseDir)) {
            walk.sorted(java.util.Comparator.reverseOrder()).map(Path::toFile).forEach(java.io.File::delete);
        }
    }

    // --- Section 5.4: LEFT JOIN from the home dataset keeps unmatched rows in a NULL group -----

    @Test
    void aDatasetMetricKeepsOrdersWithoutAMatchingCustomerInTheNullGroup() throws Exception {
        assertRows(
                SHOP,
                shop().rows("customers", "region").values("orders.total_amount"),
                "EAST|350",
                "WEST|300",
                "null|1007");
    }

    @Test
    void aModelMetricKeepsOrdersWithoutAMatchingCustomerInTheNullGroup() throws Exception {
        assertRows(SHOP, shop().rows("customers", "region").values("revenue"), "EAST|350", "WEST|300", "null|1007");
    }

    @Test
    void anIntermediateDatasetIsLeftJoinedAlongTheDirectedPath() throws Exception {
        assertRows(
                SHOP,
                shop().factDataset("order_lines").rows("customers", "region").values("line_revenue"),
                "EAST|350",
                "WEST|300");
    }

    @Test
    void aFilterOnAToOneDatasetAppliesInTheBranch() throws Exception {
        assertRows(SHOP, shop().values("revenue").filter("customers", "region", "EQ", "EAST"), "350");
    }

    // --- Section 5.3: reachability along to-one steps only --------------------------------------

    @Test
    void aFilterOnTheManySideOfTheHomeDatasetIsRejected() throws Exception {
        assertCode(
                SHOP,
                shop().values("revenue").filter("order_lines", "product", "IN", List.of("p1", "p2")),
                "E_UNSUPPORTED_FILTER_PATH",
                "order_lines",
                "revenue");
        assertCode(
                SHOP,
                shop().values("orders.total_amount").filter("order_lines", "product", "EQ", "p1"),
                "E_UNSUPPORTED_FILTER_PATH",
                "order_lines",
                "orders.total_amount");
    }

    @Test
    void aDimensionOnTheManySideOfTheHomeDatasetIsRejected() throws Exception {
        assertCode(
                SHOP,
                shop().rows("order_lines", "product").values("revenue"),
                "E_NO_PATH",
                "order_lines.product",
                "revenue");
    }

    @Test
    void aDimensionThatOnlySomeMetricsReachIsRejected() throws Exception {
        assertCode(
                APPENDIX,
                appendix()
                        .rows("customers", "region")
                        .values("orders.total_revenue")
                        .values("tickets.ticket_count"),
                "E_PARTIAL_DIMENSION_REACHABILITY",
                "customers.region",
                "tickets.ticket_count");
    }

    @Test
    void unconnectedMetricsWithoutDimensionsGiveOneRow() throws Exception {
        assertRows(APPENDIX, appendix().values("orders.total_revenue").values("tickets.ticket_count"), "650|3");
    }

    // --- Sections 5.2 / 5.5: components, branches and their combination -------------------------

    @Test
    void componentsOfAModelMetricAreEvaluatedOverTheirOwnHomeDatasets() throws Exception {
        // AGG(orders.total_amount) = 1657 over all orders; COUNT(DISTINCT customers.customer_id)
        // counts all four customers, including C4 which has no orders.
        assertRows(SHOP, shop().values("revenue_per_customer"), "414.25");
        // Appendix B.1: 650 / 4.
        assertRows(APPENDIX, appendix().values("revenue_per_customer"), "162.5");
    }

    @Test
    void componentsInOneBranchAreEvaluatedTogether() throws Exception {
        assertRows(SHOP, shop().values("avg_order"), "236.714286");
    }

    @Test
    void aDatasetMetricOfADimensionDatasetCountsItsOwnRows() throws Exception {
        assertRows(SHOP, shop().values("customers.customer_count"), "4");
    }

    @Test
    void threeBranchesAreCombinedOverTheUnionOfTheirKeys() throws Exception {
        // Appendix B.2: EAST has no visits (COUNT(*) -> 0), NORTH has no orders (SUM -> NULL).
        assertRows(
                APPENDIX,
                appendix()
                        .rows("customers", "region")
                        .values("orders.total_revenue")
                        .values("returns.total_returns")
                        .values("visits.visit_count"),
                "EAST|350|25|0",
                "WEST|300|null|1",
                "NORTH|null|10|2");
    }

    @Test
    void aNullGroupDiffersFromAMissingBranchRow() throws Exception {
        // The NULL region group comes from orders without a customer; the customers branch has no
        // row for it, so COUNT takes its empty-input value 0. NORTH has no orders: SUM gives NULL.
        assertRows(
                SHOP,
                shop().rows("customers", "region").values("orders.total_amount").values("customers.customer_count"),
                "EAST|350|2",
                "WEST|300|1",
                "NORTH|null|1",
                "null|1007|0");
    }

    @Test
    void aMissingBranchRowGivesTheEmptyInputValueOfAComputedComponent() throws Exception {
        // COALESCE(SUM(amount), 0) over no rows is 0, not NULL (Section 5.2).
        assertRows(
                APPENDIX,
                appendix().rows("customers", "region").values("orders.rev0").values("returns.total_returns"),
                "EAST|350|25",
                "WEST|300|null",
                "NORTH|0|10");
        // The specification's example SUM(revenue) / NULLIF(COUNT(*), 0) gives NULL over no rows.
        assertRows(
                APPENDIX,
                appendix().rows("customers", "region").values("orders.avg_amt").values("returns.total_returns"),
                "EAST|116.666667|25",
                "WEST|300|null",
                "NORTH|null|10");
        // A model metric over two such components.
        assertRows(
                APPENDIX,
                appendix().rows("customers", "region").values("net_agg"),
                "EAST|325",
                "WEST|300",
                "NORTH|-10");
    }

    @Test
    void aHomeRowCountsOnceInEachGroupWhenTheDataViolatesTheDeclaredCardinality() throws Exception {
        // Section 4 / S2: customer 1 matches two order rows with id 1, but counts once in group 1.
        assertRows(
                VIOLATED,
                OssieQuery.builder()
                        .factDataset("customers")
                        .rows("orders", "id")
                        .values("customers.n")
                        .values("customers.total"),
                "1|1|10",
                "2|1|20");
    }

    @Test
    void aBranchJoiningOnDeclaredPrimaryKeysStillCountsEachHomeRowOnce() throws Exception {
        try (OssieEngine engine = engine(SHOP)) {
            // orders -> customers matches customers' primary key, but the key is not trusted to be
            // unique in the data (Layer 3: the Layer 2 result whether or not the data satisfies it).
            String sql = engine.compile(
                    shop().rows("customers", "region").values("revenue").build());
            assertTrue(sql.contains("SELECT DISTINCT \"orders\".\"__rid\""), sql);
            // a branch that joins nothing has no row to repeat
            String alone = engine.compile(shop().values("revenue").build());
            assertFalse(alone.contains("DISTINCT"), alone);
        }
        try (OssieEngine engine = engine(VIOLATED)) {
            String sql = engine.compile(OssieQuery.builder()
                    .factDataset("customers")
                    .rows("orders", "id")
                    .values("customers.n")
                    .build());
            assertTrue(sql.contains("SELECT DISTINCT"), sql);
        }
    }

    @Test
    void aMetricViewOverSeveralHomeDatasetsIsNotRegistered() throws Exception {
        try (OssieEngine engine = engine(SHOP)) {
            // Its components need separate branches, which a single-SELECT metric view cannot express.
            assertThrows(
                    java.sql.SQLException.class, () -> engine.executeSql("SELECT * FROM \"revenue_per_customer\""));
            OssieResult r = engine.executeSql("SELECT * FROM \"revenue\"");
            assertEquals(List.of("1657"), cells(r));
        }
    }

    // --- Section 8: codes and their order -----------------------------------------------------

    @Test
    void namesAndPartsAreReportedWithTheirCodes() throws Exception {
        assertCode(SHOP, shop(), "E_EMPTY_AGGREGATION_QUERY");
        assertCode(SHOP, shop().values("no_such_metric"), "E_NAME_NOT_FOUND", "no_such_metric");
        assertCode(SHOP, shop().rows("customers", "nope").values("revenue"), "E_NAME_NOT_FOUND", "nope");
        assertCode(SHOP, shop().rows("nowhere", "region").values("revenue"), "E_NAME_NOT_FOUND", "nowhere");
        assertCode(SHOP, shop().values("orders.amount"), "E_FIELD_IN_METRICS", "orders.amount");
        assertCode(
                SHOP,
                shop().rows("orders", "total_amount").values("revenue"),
                "E_METRIC_IN_DIMENSIONS",
                "total_amount");
        assertCode(SHOP, shop().values("revenue").filter(null, "AMOUNT", "EQ", "1"), "E_INVALID_QUERY", "AMOUNT");
    }

    @Test
    void theFirstMatchingErrorIsRaised() throws Exception {
        // A path error (Section 8 row 13) wins over an unsupported override (row 18).
        assertCode(SHOP, shop().rows("order_lines", "product").values("revenue_per_customer", "AVG"), "E_NO_PATH");
        // A name error (row 4) wins over a rejected model metric (row 10).
        assertCode(SHOP, shop().values("unaggregated").values("no_such_metric"), "E_NAME_NOT_FOUND");
    }

    @Test
    void aFilterThatKeepsNoRowsGivesNoGroupsOrOneEmptyRow() throws Exception {
        assertRows(
                APPENDIX,
                appendix()
                        .rows("customers", "region")
                        .values("orders.total_revenue")
                        .filter("orders", "amount", "GT", "100000"));
        assertRows(
                APPENDIX,
                appendix()
                        .values("orders.total_revenue")
                        .values("visits.visit_count")
                        .filter("customers", "region", "EQ", "nowhere"),
                "null|0");
    }

    @Test
    void everyFilterAppliesInEveryBranch() throws Exception {
        // Customers 1 and 2 (EAST): orders 350, two customers.
        assertRows(
                SHOP,
                shop().values("revenue_per_customer")
                        .filter("customers", "region", "IN", List.of("EAST", "WEST"))
                        .filter("customers", "customer_id", "NEQ", "3"),
                "175");
    }

    @Test
    void aDimensionFilteredToOneValueIsReturnedFromEveryBranch() throws Exception {
        // Calcite projects the bound filter value in place of the dimension in each branch.
        assertRows(
                SHOP,
                shop().rows("customers", "region")
                        .rows("orders", "customer_id")
                        .values("revenue")
                        .values("line_revenue")
                        .filter("customers", "region", "EQ", "EAST"),
                "EAST|1|150|150",
                "EAST|2|200|200");
    }

    @Test
    void sortsAndLimitApplyToTheCombinedResult() throws Exception {
        try (OssieEngine engine = engine(SHOP)) {
            OssieResult r = engine.execute(shop().rows("customers", "region")
                    .values("orders.total_amount")
                    .values("customers.customer_count")
                    .sortByMetric("orders.total_amount", "ASC")
                    .limit(2)
                    .build());
            assertEquals(List.of("WEST|300|1", "EAST|350|2"), cells(r), r.getGeneratedSql());
        }
    }

    // --- Section 5.2: rejected model metrics ---------------------------------------------------

    @Test
    void aFieldOutsideEveryAggregateIsRejected() throws Exception {
        assertCode(SHOP, shop().values("unaggregated"), "E_UNAGGREGATED_FINER_GRAIN_REFERENCE", "unaggregated");
    }

    @Test
    void anAggregateOverSeveralDatasetsIsRejected() throws Exception {
        assertCode(SHOP, shop().values("two_dataset_sum"), "E_AMBIGUOUS_MEASURE_GRAIN", "two_dataset_sum");
        assertCode(SHOP, shop().values("star_count"), "E_AMBIGUOUS_MEASURE_GRAIN", "star_count");
        assertCode(SHOP, shop().values("foreign_filter"), "E_AMBIGUOUS_MEASURE_GRAIN", "foreign_filter");
    }

    @Test
    void aWindowedModelMetricIsRejected() throws Exception {
        assertCode(SHOP, shop().values("windowed"), "E_DEFERRED_WINDOWED_METRIC", "windowed");
    }

    // --- Section 4: paths ---------------------------------------------------------------------

    @Test
    void twoRelationshipsToTheSameDatasetAreAmbiguous() throws Exception {
        assertCode(
                APPENDIX, appendix().rows("dates", "yr").values("orders.total_revenue"), "E_AMBIGUOUS_PATH", "dates");
        assertCode(
                APPENDIX,
                appendix().values("orders.total_revenue").filter("dates", "yr", "EQ", "2024"),
                "E_AMBIGUOUS_PATH",
                "dates");
    }

    @Test
    void twoPathsAreAmbiguousEvenWhenOneIsShorter() throws Exception {
        String yaml = SHOP.replace(
                "metrics:\n- {name: revenue,",
                """
                - {name: lines_to_customers, from: order_lines, to: customers, from_columns: [order_id],
                   to_columns: [customer_id], cardinality: ManyToOne}
                metrics:
                - {name: revenue,""");
        assertCode(
                yaml,
                shop().factDataset("order_lines").rows("customers", "region").values("line_revenue"),
                "E_AMBIGUOUS_PATH",
                "customers");
    }

    // --- Section 5.6: dimension-only queries -------------------------------------------------

    @Test
    void aDimensionOnlyQueryReturnsDistinctTuplesFromTheAnchor() throws Exception {
        // Anchor customers: every region once, NORTH included, whatever the fact dataset.
        assertRows(SHOP, shop().rows("customers", "region"), "EAST", "WEST", "NORTH");
        // Anchor orders: orders without a matching customer are kept with a NULL region.
        assertRows(
                SHOP,
                shop().rows("orders", "order_id").rows("customers", "region"),
                "1|EAST",
                "2|EAST",
                "3|EAST",
                "4|WEST",
                "5|null",
                "6|null",
                "7|WEST");
    }

    @Test
    void aDimensionOnlyQueryWithoutAnAnchorIsRejected() throws Exception {
        assertCode(
                APPENDIX,
                appendix().rows("returns", "return_id").rows("orders", "order_id"),
                "E_NO_ANCHOR",
                "returns",
                "orders");
    }

    @Test
    void aDimensionOnlyFilterTheAnchorCannotReachIsRejected() throws Exception {
        assertCode(
                APPENDIX,
                appendix().rows("customers", "region").filter("orders", "amount", "GT", "100"),
                "E_UNSUPPORTED_FILTER_PATH",
                "orders");
    }

    // --- Engine extensions ----------------------------------------------------------------

    @Test
    void anAggregationOverrideAppliesToASingleComponentMetric() throws Exception {
        try (OssieEngine engine = engine(SHOP)) {
            String sql = engine.compile(shop().values("revenue", "MAX").build());
            assertTrue(sql.contains("MAX(\"orders\".\"AMOUNT\")"), sql);
        }
        assertRows(SHOP, shop().values("revenue", "MAX"), "1000");
    }

    @Test
    void anAggregationOverrideOnASeveralComponentMetricIsRejected() throws Exception {
        assertCode(SHOP, shop().values("revenue_per_customer", "AVG"), "E_UNSUPPORTED_QUERY", "revenue_per_customer");
        // SUM over COUNT(DISTINCT x) would become SUM(DISTINCT x).
        assertCode(
                SHOP, shop().values("orders.distinct_customers", "SUM"), "E_UNSUPPORTED_QUERY", "distinct_customers");
    }

    // --- helpers --------------------------------------------------------------------------

    private static OssieQuery.Builder shop() {
        return OssieQuery.builder().factDataset("orders");
    }

    private static OssieQuery.Builder appendix() {
        return OssieQuery.builder().factDataset("orders");
    }

    private static OssieEngine engine(String yaml) throws IOException {
        return OssieEngine.builder()
                .semanticModelYaml(yaml)
                .jdbcUrl(jdbcUrl)
                .credentials("sa", "")
                .build();
    }

    private static void assertRows(String yaml, OssieQuery.Builder query, String... expected) throws Exception {
        try (OssieEngine engine = engine(yaml)) {
            OssieResult r = engine.execute(query.build());
            List<String> actual = new ArrayList<>(cells(r));
            List<String> wanted = new ArrayList<>(List.of(expected));
            actual.sort(null);
            wanted.sort(null);
            assertEquals(wanted, actual, r.getGeneratedSql());
        }
    }

    private static void assertCode(String yaml, OssieQuery.Builder query, String code, String... mentions)
            throws Exception {
        try (OssieEngine engine = engine(yaml)) {
            Executable compile = () -> engine.compile(query.build());
            IllegalArgumentException e = assertThrows(IllegalArgumentException.class, compile);
            assertTrue(e.getMessage().contains(code), e.getMessage());
            for (String mention : mentions) assertTrue(e.getMessage().contains(mention), e.getMessage());
        }
    }

    private static List<String> cells(OssieResult r) {
        List<String> rows = new ArrayList<>();
        for (Map<String, Object> record : r.getRecords()) {
            List<String> cells = new ArrayList<>();
            for (Object v : record.values()) cells.add(norm(v));
            rows.add(String.join("|", cells));
        }
        return rows;
    }

    private static String norm(Object v) {
        if (v == null) return "null";
        if (!(v instanceof Number n)) return v.toString();
        BigDecimal bd =
                new BigDecimal(n.toString()).setScale(6, RoundingMode.HALF_UP).stripTrailingZeros();
        return bd.signum() == 0 ? "0" : bd.toPlainString();
    }
}
