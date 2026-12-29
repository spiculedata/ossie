/*
 *   Copyright 2026 Spicule Ltd
 *   Apache License, Version 2.0.
 */
package bi.saiku.ossie.sql.internal;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import bi.saiku.ossie.OssieYamlReader;
import bi.saiku.ossie.model.SemanticModel;
import java.util.List;
import org.junit.jupiter.api.Test;

class FieldNameResolverTest {

    private static final String MODEL =
            """
            version: 0.3.0.dev0
            name: Shop
            datasets:
            - name: orders
              source: {kind: table, identifier: [ANALYTICS, FCT_ORDERS]}
              fields:
              - {name: id, expression: {sql: ID}}
              - {name: amount, expression: {sql: ORDER_TOTAL}}
              - {name: net, expression: {sql: ORDER_TOTAL - DISCOUNT}}
              - name: legacy_amount
                expression:
                  nonportable_dialects: [{dialect: ANSI_SQL, expression: ORDER_TOTAL}]
              - {name: bare}
              - {name: qualified, expression: {sql: t.ORDER_TOTAL}}
              - {name: customer_ref, expression: {sql: CUSTOMER_ID}}
              - {name: as_of, expression: {sql: CURRENT_DATE}}
              - {name: quoted_col, expression: {sql: '"CURRENT_DATE"'}}
              - {name: sub, expression: {sql: '(SELECT MAX(ID) FROM FCT_ORDERS)'}}
              metrics:
              - {name: net_total, expression: {sql: SUM(net) * 2}}
              - {name: raw_count, expression: {sql: COUNT(*)}}
              - {name: by_source, expression: {sql: SUM(SOURCE.DISCOUNT)}}
            - name: notes
              source: NOTES
              fields:
              - {name: source, expression: {sql: ORIGIN}}
              metrics:
              - {name: origins, expression: {sql: COUNT(DISTINCT source)}}
              - {name: raw, expression: {sql: MAX(source.ORIGIN)}}
            - name: customers
              source: DIM_CUSTOMERS
              fields:
              - {name: id, expression: {sql: ID}}
              metrics:
              - {name: customer_count, expression: {sql: COUNT(id)}}
            - name: addresses
              source: ADDRESSES
              fields:
              - {name: id, expression: {sql: ID}}
              - {name: customer_ref, expression: {sql: CUSTOMER_ID}}
              metrics:
              - {name: address_count, expression: {sql: COUNT(id)}}
            - name: islands
              source: ISLANDS
              fields:
              - {name: id, expression: {sql: ID}}
            relationships:
            - {name: orders_to_customers, from: orders, to: customers, from_columns: [customer_ref],
               to_columns: [id], cardinality: ManyToOne}
            - {name: addresses_to_customers, from: Addresses, to: CUSTOMERS, from_columns: [customer_ref],
               to_columns: [id], cardinality: ManyToOne}
            metrics:
            - {name: per_customer, expression: {sql: AGG(orders.net_total) / COUNT(DISTINCT customers.id)}}
            - {name: fan_out, expression: {sql: AGG(customers.customer_count) / COUNT(orders.id)}}
            - {name: agg_distinct, expression: {sql: AGG(DISTINCT orders.net_total)}}
            - {name: agg_filter, expression: {sql: 'AGG(orders.net_total) FILTER (WHERE orders.id > 1)'}}
            - {name: stamped, expression: {sql: MAX(CURRENT_TIMESTAMP) IS NOT NULL OR SUM(orders.amount) > 0}}
            - {name: in_sub, expression: {sql: 'SUM(orders.amount) + (SELECT 1)'}}
            - {name: twice, expression: {sql: AGG(orders.net_total) + AGG(orders.raw_count)}}
            - {name: agg_field, expression: {sql: AGG(orders.amount)}}
            - {name: agg_expr, expression: {sql: AGG(orders.amount + 1)}}
            - {name: broken, expression: {sql: 'SUM(orders.amount'}}
            - {name: three_part, expression: {sql: SUM(x.orders.amount)}}
            - {name: chain_fan_out, expression: {sql: AGG(orders.net_total) / COUNT(addresses.id)}}
            - {name: reverse_chain_fan_out, expression: {sql: AGG(addresses.address_count) + COUNT(orders.id)}}
            - {name: unjoinable, expression: {sql: SUM(orders.amount) / COUNT(islands.id)}}
            - name: ansi_only
              expression:
                nonportable_dialects: [{dialect: ANSI_SQL, expression: 'SUM(orders.amount)'}]
            """;

    private static FieldNameResolver resolver() throws Exception {
        SemanticModel model = new OssieYamlReader()
                .readString(MODEL)
                .getEffectiveSemanticModels()
                .get(0);
        return new FieldNameResolver(model);
    }

    @Test
    void computedFieldKeepsPrecedenceWhenSubstituted() throws Exception {
        assertEquals(
                "SUM(\"orders\".\"ORDER_TOTAL\" - \"orders\".\"DISCOUNT\") * 2",
                resolver().metric("orders.net_total").sql());
    }

    @Test
    void starAndSourceQualifierAreHandled() throws Exception {
        assertEquals("COUNT(*)", resolver().metric("orders.raw_count").sql());
        assertEquals(
                "SUM(\"orders\".\"DISCOUNT\")",
                resolver().metric("orders.by_source").sql());
    }

    @Test
    void aFieldNamedSourceShadowsTheSourceQualifier() throws Exception {
        assertEquals(
                "COUNT(DISTINCT \"notes\".\"ORIGIN\")",
                resolver().metric("notes.origins").sql());
        assertThrows(IllegalArgumentException.class, () -> resolver().metric("notes.raw"));
    }

    @Test
    void modelMetricInlinesDatasetMetricsAndReportsDatasets() throws Exception {
        ShelfExpressions.ResolvedSql twice = resolver().metric("twice");
        assertTrue(
                twice.sql().startsWith("SUM(\"orders\".\"ORDER_TOTAL\" - \"orders\".\"DISCOUNT\") * 2"), twice.sql());
        assertEquals(List.of("orders"), twice.datasets());
    }

    @Test
    void aggOnlyAcceptsADatasetMetric() throws Exception {
        var e = assertThrows(IllegalArgumentException.class, () -> resolver().metric("agg_field"));
        assertTrue(e.getMessage().contains("not a metric"), e.getMessage());
        e = assertThrows(IllegalArgumentException.class, () -> resolver().metric("agg_expr"));
        assertTrue(e.getMessage().contains("AGG(dataset.metric)"), e.getMessage());
    }

    @Test
    void badExpressionsAreReported() throws Exception {
        var e = assertThrows(IllegalArgumentException.class, () -> resolver().metric("broken"));
        assertTrue(e.getMessage().contains("unparseable"), e.getMessage());
        e = assertThrows(IllegalArgumentException.class, () -> resolver().metric("three_part"));
        assertTrue(e.getMessage().contains("dataset.field"), e.getMessage());
        e = assertThrows(IllegalArgumentException.class, () -> resolver().metric("nope"));
        assertTrue(e.getMessage().contains("not found"), e.getMessage());
    }

    @Test
    void nonPortableDialectEntriesAreOpaque() throws Exception {
        var e = assertThrows(IllegalArgumentException.class, () -> resolver().field("orders", "legacy_amount"));
        assertTrue(e.getMessage().contains("no portable sql"), e.getMessage());
        assertTrue(e.getMessage().contains("opaque"), e.getMessage());
        e = assertThrows(IllegalArgumentException.class, () -> resolver().keyColumn("orders", "legacy_amount"));
        assertTrue(e.getMessage().contains("opaque"), e.getMessage());
        e = assertThrows(IllegalArgumentException.class, () -> resolver().metric("ansi_only"));
        assertTrue(e.getMessage().contains("opaque"), e.getMessage());
    }

    @Test
    void aFieldWithoutAnExpressionReadsTheColumnItsNameNames() throws Exception {
        assertEquals("\"orders\".\"bare\"", resolver().field("orders", "bare"));
        var e = assertThrows(IllegalArgumentException.class, () -> resolver().field("orders", "qualified"));
        assertTrue(e.getMessage().contains("unqualified"), e.getMessage());
        e = assertThrows(IllegalArgumentException.class, () -> resolver().field("ghosts", "id"));
        assertTrue(e.getMessage().contains("ghosts"), e.getMessage());
    }

    @Test
    void keyColumnsAreBareSourceColumns() throws Exception {
        assertEquals("ID", resolver().keyColumn("orders", "id"));
        assertEquals("bare", resolver().keyColumn("orders", "bare"));
        var e = assertThrows(IllegalArgumentException.class, () -> resolver().keyColumn("orders", "net"));
        assertTrue(e.getMessage().contains("computed"), e.getMessage());
    }

    @Test
    void structuredSourcesResolveToTheirTableAndOtherKindsAreRejected() throws Exception {
        SemanticModel model = new OssieYamlReader()
                .readString(MODEL)
                .getEffectiveSemanticModels()
                .get(0);
        assertEquals("FCT_ORDERS", DatasetSources.tableName(model.getDatasets().get(0)));
        assertEquals("NOTES", DatasetSources.tableName(model.getDatasets().get(1)));
        DatasetSources.requireSupported(model);
        SemanticModel withQuery = new OssieYamlReader()
                .readString(MODEL.replace("source: NOTES", "source: {kind: query, sql: select 1}"))
                .getEffectiveSemanticModels()
                .get(0);
        var e = assertThrows(IllegalArgumentException.class, () -> DatasetSources.requireSupported(withQuery));
        assertTrue(e.getMessage().contains("query"), e.getMessage());
    }

    @Test
    void niladicFunctionsAreNotColumns() throws Exception {
        assertEquals("CURRENT_DATE", resolver().field("orders", "as_of"));
        assertEquals("\"orders\".\"CURRENT_DATE\"", resolver().field("orders", "quoted_col"));
        assertTrue(resolver().metric("stamped").sql().contains("MAX(CURRENT_TIMESTAMP)"));
    }

    @Test
    void aggTakesNoQuantifierFilterOrWindow() throws Exception {
        var e = assertThrows(IllegalArgumentException.class, () -> resolver().metric("agg_distinct"));
        assertTrue(e.getMessage().contains("DISTINCT"), e.getMessage());
        e = assertThrows(IllegalArgumentException.class, () -> resolver().metric("agg_filter"));
        assertTrue(e.getMessage().contains("FILTER"), e.getMessage());
    }

    @Test
    void aggOfTheOneSideJoinedToTheManySideIsRejectedAsFanOut() throws Exception {
        assertTrue(resolver().metric("per_customer").sql().startsWith("SUM("));
        var e = assertThrows(IllegalArgumentException.class, () -> resolver().metric("fan_out"));
        assertTrue(e.getMessage().contains("fan"), e.getMessage());
        assertTrue(e.getMessage().contains("orders"), e.getMessage());
    }

    @Test
    void subqueriesAreRejected() throws Exception {
        var e = assertThrows(IllegalArgumentException.class, () -> resolver().field("orders", "sub"));
        assertTrue(e.getMessage().contains("subquer"), e.getMessage());
        e = assertThrows(IllegalArgumentException.class, () -> resolver().metric("in_sub"));
        assertTrue(e.getMessage().contains("subquer"), e.getMessage());
    }

    @Test
    void fanOutIsCheckedAlongRelationshipChains() throws Exception {
        // orders -> customers is many-to-one, but customers -> addresses is one-to-many.
        var e = assertThrows(IllegalArgumentException.class, () -> resolver().metric("chain_fan_out"));
        assertTrue(e.getMessage().contains("fan out"), e.getMessage());
        assertTrue(e.getMessage().contains("addresses"), e.getMessage());
        assertTrue(e.getMessage().contains("addresses_to_customers"), e.getMessage());
        // addresses -> customers -> orders also reaches a many side.
        assertThrows(IllegalArgumentException.class, () -> resolver().metric("reverse_chain_fan_out"));
    }

    @Test
    void aModelMetricReportsItsJoinPlanAndAggregatedDatasets() throws Exception {
        ShelfExpressions.ResolvedSql chain = resolver().metric("per_customer");
        assertEquals(List.of("orders", "customers"), chain.datasets());
        assertEquals(List.of("orders"), chain.aggDatasets());
    }

    @Test
    void datasetsWithNoJoinPathAreRejected() throws Exception {
        var e = assertThrows(bi.saiku.ossie.sql.OssieJoinPathException.class, () -> resolver()
                .metric("unjoinable"));
        assertTrue(e.getMessage().contains("islands"), e.getMessage());
        assertTrue(e.getMessage().contains("orders"), e.getMessage());
        assertTrue(e.getMessage().contains("unjoinable"), e.getMessage());
    }

    @Test
    void joinPlansBridgeIntermediateDatasetsCaseInsensitively() throws Exception {
        SemanticModel model = new OssieYamlReader()
                .readString(MODEL)
                .getEffectiveSemanticModels()
                .get(0);
        JoinGraph graph = new JoinGraph(model);
        assertEquals(
                List.of("orders", "customers", "addresses"), graph.joinPlan("query", List.of("ORDERS", "addresses")));
        assertEquals(List.of("orders"), graph.joinPlan("query", List.of("orders", "Orders")));
        assertThrows(
                bi.saiku.ossie.sql.OssieJoinPathException.class,
                () -> graph.joinPlan("query", List.of("orders", "islands")));
    }

    @Test
    void aDatasetJoinedToTheOthersByMoreThanOneRelationshipIsRejected() throws Exception {
        String twoPaths = MODEL.replace(
                "relationships:\n",
                "relationships:\n- {name: orders_to_addresses, from: orders, to: addresses, from_columns: [customer_ref],"
                        + " to_columns: [customer_ref], cardinality: ManyToOne}\n");
        SemanticModel model = new OssieYamlReader()
                .readString(twoPaths)
                .getEffectiveSemanticModels()
                .get(0);
        JoinGraph graph = new JoinGraph(model);
        var e = assertThrows(
                IllegalArgumentException.class,
                () -> graph.joinPlan("query", List.of("orders", "customers", "addresses")));
        assertTrue(e.getMessage().contains("orders -> addresses"), e.getMessage());
        assertEquals(List.of("orders", "addresses"), graph.joinPlan("query", List.of("orders", "addresses")));
    }

    private static final String DIAMOND =
            """
            version: 0.3.0.dev0
            name: Diamond
            datasets:
            - {name: orders, source: O, fields: [{name: c, expression: {sql: C}}, {name: s, expression: {sql: S}}]}
            - {name: customers, source: C, fields: [{name: id, expression: {sql: ID}}, {name: k, expression: {sql: K}}]}
            - {name: stores, source: S, fields: [{name: id, expression: {sql: ID}}, {name: k, expression: {sql: K}}]}
            - {name: countries, source: K, fields: [{name: id, expression: {sql: ID}}]}
            relationships:
            - {name: r1, from: orders, to: customers, from_columns: [c], to_columns: [id]}
            - {name: r2, from: customers, to: countries, from_columns: [k], to_columns: [id]}
            - {name: r3, from: orders, to: stores, from_columns: [s], to_columns: [id]}
            - {name: r4, from: stores, to: countries, from_columns: [k], to_columns: [id]}
            """;

    private static JoinGraph graph(String yaml) throws Exception {
        return new JoinGraph(new OssieYamlReader()
                .readString(yaml)
                .getEffectiveSemanticModels()
                .get(0));
    }

    @Test
    void equallyShortJoinPathsAreRejectedWhicheverIsDeclaredFirst() throws Exception {
        String swapped = DIAMOND.replace("- {name: r1,", "- {name: r0,")
                        .replace("- {name: r0, from: orders, to: customers, from_columns: [c], to_columns: [id]}\n", "")
                + "- {name: r0, from: orders, to: customers, from_columns: [c], to_columns: [id]}\n";
        for (String yaml : List.of(DIAMOND, swapped)) {
            var e = assertThrows(bi.saiku.ossie.sql.OssieJoinPathException.class, () -> graph(yaml)
                    .joinPlan("query", List.of("orders", "countries")));
            assertTrue(e.getMessage().contains("customers"), e.getMessage());
            assertTrue(e.getMessage().contains("stores"), e.getMessage());
        }
    }

    @Test
    void aNamedIntermediateDatasetDisambiguatesTheJoinPath() throws Exception {
        assertEquals(
                List.of("orders", "customers", "countries"),
                graph(DIAMOND).joinPlan("query", List.of("orders", "countries", "customers")));
        assertEquals(
                List.of("orders", "stores", "countries"),
                graph(DIAMOND).joinPlan("query", List.of("orders", "stores", "countries")));
    }
}
