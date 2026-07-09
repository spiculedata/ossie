/*
 *   Copyright 2026 Spicule Ltd
 *   Apache License, Version 2.0.
 */
package bi.saiku.ossie;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import bi.saiku.ossie.model.OssieDocument;
import bi.saiku.ossie.model.SemanticModel;
import java.util.Map;
import org.junit.jupiter.api.Test;

class OssieSynonymIndexTest {

    private final OssieYamlReader reader = new OssieYamlReader();

    private static final String YAML_WITH_SYNONYMS =
            """
            version: 0.2.0.dev0
            semantic_model:
            - name: Sales
              datasets:
              - name: store_sales
                source: public.store_sales
                ai_context:
                  synonyms: [sales transactions, POS data]
                fields:
                - name: c_state
                  expression:
                    dialects:
                    - dialect: ANSI_SQL
                      expression: C_STATE
                  ai_context:
                    synonyms: [state, region]
                - name: c_country
                  expression:
                    dialects:
                    - dialect: ANSI_SQL
                      expression: C_COUNTRY
                  ai_context:
                    synonyms: [country]
              metrics:
              - name: net_revenue
                expression:
                  dialects:
                  - dialect: ANSI_SQL
                    expression: SUM(store_sales.amount)
                ai_context:
                  synonyms: [revenue, turnover, top-line]
              - name: order_count
                expression:
                  dialects:
                  - dialect: ANSI_SQL
                    expression: COUNT(*)
                ai_context:
                  synonyms: [orders]
            """;

    private SemanticModel loadModel() throws Exception {
        OssieDocument doc = reader.readString(YAML_WITH_SYNONYMS);
        return doc.getSemanticModel().get(0);
    }

    @Test
    void metricSynonymsResolveCanonicalName() throws Exception {
        Map<String, String> idx = OssieSynonymIndex.buildMetricIndex(loadModel());
        assertEquals("net_revenue", idx.get("revenue"));
        assertEquals("net_revenue", idx.get("turnover"));
        assertEquals("net_revenue", idx.get("top-line"));
        assertEquals("order_count", idx.get("orders"));
    }

    @Test
    void metricLookupIsCaseInsensitive() throws Exception {
        Map<String, String> idx = OssieSynonymIndex.buildMetricIndex(loadModel());
        assertEquals("net_revenue", idx.get("revenue"));
        assertEquals("net_revenue", OssieSynonymIndex.resolve("REVENUE", idx));
        assertEquals("net_revenue", OssieSynonymIndex.resolve("Revenue", idx));
        assertEquals("net_revenue", OssieSynonymIndex.resolve("ReVeNuE", idx));
    }

    @Test
    void fieldSynonymsQualifyByDataset() throws Exception {
        Map<String, String> idx = OssieSynonymIndex.buildFieldIndex(loadModel());
        assertEquals("store_sales.c_state", idx.get("state"));
        assertEquals("store_sales.c_state", idx.get("region"));
        assertEquals("store_sales.c_country", idx.get("country"));
    }

    @Test
    void datasetSynonymsResolveCanonicalName() throws Exception {
        Map<String, String> idx = OssieSynonymIndex.buildDatasetIndex(loadModel());
        assertEquals("store_sales", idx.get("sales transactions"));
        assertEquals("store_sales", idx.get("pos data"));
    }

    @Test
    void resolveReturnsInputWhenNotASynonym() throws Exception {
        Map<String, String> idx = OssieSynonymIndex.buildMetricIndex(loadModel());
        // Canonical name doesn't get rewritten.
        assertEquals("net_revenue", OssieSynonymIndex.resolve("net_revenue", idx));
        // Nor does an unknown name.
        assertEquals("unrelated", OssieSynonymIndex.resolve("unrelated", idx));
    }

    @Test
    void resolveHandlesNullsWithoutThrowing() {
        assertNull(OssieSynonymIndex.resolve(null, Map.of("x", "y")));
        assertEquals("orig", OssieSynonymIndex.resolve("orig", null));
        assertEquals("orig", OssieSynonymIndex.resolve("orig", Map.of()));
    }

    @Test
    void emptyModelYieldsEmptyIndices() {
        // No datasets, no metrics — every index is empty but non-null.
        SemanticModel empty = new SemanticModel();
        assertTrue(OssieSynonymIndex.buildFieldIndex(empty).isEmpty());
        assertTrue(OssieSynonymIndex.buildMetricIndex(empty).isEmpty());
        assertTrue(OssieSynonymIndex.buildDatasetIndex(empty).isEmpty());
    }

    @Test
    void nullModelYieldsEmptyIndices() {
        assertTrue(OssieSynonymIndex.buildFieldIndex(null).isEmpty());
        assertTrue(OssieSynonymIndex.buildMetricIndex(null).isEmpty());
        assertTrue(OssieSynonymIndex.buildDatasetIndex(null).isEmpty());
    }

    @Test
    void firstDeclaredWinsOnCollision() throws Exception {
        String yaml =
                """
                version: 0.2.0.dev0
                semantic_model:
                - name: T
                  metrics:
                  - name: a
                    expression:
                      dialects: [{dialect: ANSI_SQL, expression: '1'}]
                    ai_context:
                      synonyms: [shared]
                  - name: b
                    expression:
                      dialects: [{dialect: ANSI_SQL, expression: '2'}]
                    ai_context:
                      synonyms: [shared]
                """;
        SemanticModel m = reader.readString(yaml).getSemanticModel().get(0);
        Map<String, String> idx = OssieSynonymIndex.buildMetricIndex(m);
        // First declaration wins; second is silently dropped.
        assertEquals("a", idx.get("shared"));
    }

    @Test
    void resolveOnCanonicalNameReturnsSameString() throws Exception {
        // Sanity: resolve() shouldn't rewrite an already-canonical reference. Also confirms it's
        // returning the input reference (not a copy) when no rewrite happens — helps downstream
        // reference-equality shortcuts.
        Map<String, String> idx = OssieSynonymIndex.buildMetricIndex(loadModel());
        String canonical = "net_revenue";
        assertSame(canonical, OssieSynonymIndex.resolve(canonical, idx));
    }
}
