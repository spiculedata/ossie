/*
 *   Copyright 2026 Spicule Ltd
 *   Apache License, Version 2.0.
 */
package bi.saiku.ossie;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import bi.saiku.ossie.model.OssieDocument;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/** A key with nothing after it ({@code relationships:}) means the same as leaving the key out. */
class BlankKeyTest {

    private static final String LEGACY =
            """
            version: 0.2.0.dev0
            semantic_model:
            - name: m
              description: text
              datasets:
              - name: t
                source: T
                fields:
                - name: v
                  expression: {dialects: [{dialect: ANSI_SQL, expression: V}]}
            """;

    private static final String CURRENT =
            """
            version: 0.3.0.dev0
            name: m
            description: text
            datasets:
            - name: t
              source: T
              fields:
              - name: v
                expression: {sql: V}
            """;

    @ParameterizedTest
    @ValueSource(strings = {"relationships", "metrics", "ai_context", "custom_extensions"})
    void legacyModelKeys(String key) throws Exception {
        check(LEGACY + "  " + key + ":\n");
    }

    @ParameterizedTest
    @ValueSource(strings = {"relationships", "metrics", "ai_context", "nonportable_extensions"})
    void currentRootKeys(String key) throws Exception {
        check(CURRENT + key + ":\n");
    }

    @ParameterizedTest
    @ValueSource(strings = {"primary_key", "unique_keys", "ai_context"})
    void datasetKeys(String key) throws Exception {
        check(LEGACY + "    " + key + ":\n");
        check(CURRENT + "  " + key + ":\n");
    }

    @ParameterizedTest
    @ValueSource(strings = {"dimension", "ai_context"})
    void fieldKeys(String key) throws Exception {
        check(LEGACY + "      " + key + ":\n");
        check(CURRENT + "    " + key + ":\n");
    }

    @ParameterizedTest
    @ValueSource(strings = {"instructions", "synonyms", "examples"})
    void aiContextKeys(String key) throws Exception {
        check(LEGACY + "  ai_context:\n    " + key + ":\n");
        check(CURRENT + "ai_context:\n  " + key + ":\n");
    }

    @Test
    void ontologyKey() throws Exception {
        check(LEGACY + "ontology:\n");
    }

    @Test
    void blankFieldsListIsNoFields() throws Exception {
        OssieDocument doc = new OssieYamlReader()
                .readString(
                        """
                        version: 0.2.0.dev0
                        semantic_model:
                        - name: m
                          datasets:
                          - name: t
                            source: T
                            fields:
                        """);
        var fields = doc.getModel().getDatasets().get(0).getFields();
        assertTrue(fields == null || fields.isEmpty(), String.valueOf(fields));
    }

    private static void check(String yaml) throws Exception {
        OssieDocument doc = new OssieYamlReader().readString(yaml);
        assertEquals("text", doc.getModel().getDescription());
        assertEquals(1, doc.getModel().getDatasets().get(0).getFields().size());
    }
}
