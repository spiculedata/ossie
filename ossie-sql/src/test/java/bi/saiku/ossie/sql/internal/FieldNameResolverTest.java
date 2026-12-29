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
            metrics:
            - {name: twice, expression: {sql: AGG(orders.net_total) + AGG(orders.raw_count)}}
            - {name: agg_field, expression: {sql: AGG(orders.amount)}}
            - {name: agg_expr, expression: {sql: AGG(orders.amount + 1)}}
            - {name: broken, expression: {sql: 'SUM(orders.amount'}}
            - {name: three_part, expression: {sql: SUM(x.orders.amount)}}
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
    void fieldsFallBackToAnsiThenToTheirName() throws Exception {
        assertEquals("\"orders\".\"ORDER_TOTAL\"", resolver().field("orders", "legacy_amount"));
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
    void structuredSourcesResolveToTheirTableAndOthersAreRejected() throws Exception {
        SemanticModel model = new OssieYamlReader()
                .readString(MODEL)
                .getEffectiveSemanticModels()
                .get(0);
        assertEquals("FCT_ORDERS", DatasetSources.tableName(model.getDatasets().get(0)));
        assertEquals("NOTES", DatasetSources.tableName(model.getDatasets().get(1)));
        DatasetSources.requireSupported(model);
    }
}
