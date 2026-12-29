/*
 *   Copyright 2026 Spicule Ltd
 *   Apache License, Version 2.0.
 */
package bi.saiku.ossie;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import bi.saiku.ossie.model.OssieDocument;
import bi.saiku.ossie.model.SemanticModel;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.dataformat.yaml.YAMLFactory;
import java.io.InputStream;
import java.util.List;
import org.junit.jupiter.api.Test;

/** Which shape and version the reader decides a document has, and what it reads as a model. */
class ShapeDetectionTest {

    private static final ObjectMapper YAML = new ObjectMapper(new YAMLFactory());

    private static final String FLAT_BODY =
            """
            name: Shop
            datasets:
            - name: orders
              source: orders
              fields:
              - {name: amount, expression: {sql: amount}}
            metrics:
            - {name: revenue, expression: {sql: SUM(orders.amount)}}
            """;

    private static List<String> codes(OssieDocument doc) {
        return doc.getReadWarnings().stream().map(OssieWarning::code).toList();
    }

    private static OssieDocument readResource(String name) throws Exception {
        try (InputStream in = ShapeDetectionTest.class.getResourceAsStream(name)) {
            return new OssieYamlReader().read(in);
        }
    }

    @Test
    void rootNameAndDescriptionBesideOntologyMappingsDoNotBecomeAModel() throws Exception {
        OssieDocument doc = readResource("/ossie/legacy-root-metadata.ossie.yaml");

        List<SemanticModel> models = doc.getEffectiveSemanticModels();
        assertEquals(1, models.size(), "only the ontology_mappings model; got " + models.size());
        SemanticModel model = models.get(0);
        assertEquals("Flights", model.getName());
        assertEquals(4, model.getDatasets().size());
        assertEquals(5, model.getMetrics().size());
        assertEquals(3, model.getRelationships().size());
        assertTrue(doc.getSemanticModel().isEmpty());
        assertEquals(Boolean.TRUE, doc.getReadInLegacyShape());
        assertEquals("0.2.0.dev0", doc.getVersion());
        // As 0.1.0 did, the root metadata is not kept; unlike 0.1.0, that is reported.
        assertTrue(doc.getReadWarnings().stream()
                .anyMatch(w -> w.code().equals("UNKNOWN_PROPERTY") && w.path().equals("/name")));
    }

    @Test
    void rootNameBesideALegacyWrapperDoesNotAddAModel() throws Exception {
        String yaml =
                """
                version: 0.2.0.dev0
                name: doc
                description: the document, not a model
                semantic_model:
                - name: m
                  datasets:
                  - {name: t, source: t}
                """;
        OssieDocument doc = new OssieYamlReader().readString(yaml);

        assertEquals(1, doc.getSemanticModel().size());
        assertEquals("m", doc.getModel().getName());
        assertFalse(codes(doc).contains("BOTH_SHAPES"));
    }

    @Test
    void rootDatasetsBesideAWrapperAreStillReadAsAnAdditionalModel() throws Exception {
        String yaml = "version: 0.3.0.dev0\nsemantic_model:\n- name: a\n  datasets: []\n"
                + "name: b\ndatasets:\n- {name: t, source: t}\n";
        OssieDocument doc = new OssieYamlReader().readString(yaml);

        assertEquals(2, doc.getSemanticModel().size());
        assertTrue(codes(doc).contains("BOTH_SHAPES"));
    }

    @Test
    void aVersionlessFlatDocumentIsReadAsTheCurrentVersionWithAWarning() throws Exception {
        OssieDocument doc = new OssieYamlReader().readString(FLAT_BODY);

        assertEquals(OssieVersions.CURRENT, doc.getVersion(), "a flat document must never be read as legacy");
        assertEquals(Boolean.FALSE, doc.getReadInLegacyShape());
        assertEquals(List.of("VERSION_ASSUMED"), codes(doc));
        assertEquals("/version", doc.getReadWarnings().get(0).path());

        // Written back in the shape it was read in, now with its version.
        JsonNode written = YAML.readTree(new OssieYamlWriter().writeAsString(doc));
        assertEquals(OssieVersions.CURRENT, written.get("version").asText());
        assertFalse(written.has("semantic_model"));
        assertEquals(
                "SUM(orders.amount)",
                written.at("/metrics/0/expression/sql").asText(),
                "sql stays sql, not an OSSIE_SQL_2026 dialect entry");
    }

    @Test
    void strictModeRejectsAVersionlessFlatDocument() {
        OssieYamlReader reader = new OssieYamlReader().setStrictVersion(true);

        UnsupportedOssieVersionException ex =
                assertThrows(UnsupportedOssieVersionException.class, () -> reader.readString(FLAT_BODY));
        assertEquals(null, ex.getObservedVersion());
    }

    @Test
    void aVersionlessOntologyMappingsDocumentIsReadAsLegacy() throws Exception {
        String yaml =
                """
                ontology_mappings:
                - name: map
                  semantic_model:
                    name: m
                    datasets:
                    - name: t
                      source: t
                      fields:
                      - name: x
                        expression: {dialects: [{dialect: ANSI_SQL, expression: X}]}
                """;
        OssieDocument doc = new OssieYamlReader().readString(yaml);

        assertEquals(Boolean.TRUE, doc.getReadInLegacyShape());
        assertEquals(OssieVersions.V0_2_0_DEV0, doc.getVersion());
        assertTrue(codes(doc).contains("VERSION_ASSUMED"));
        assertFalse(codes(doc).contains("LEGACY_KEY"), "dialects is not a legacy key in a legacy document");
        assertEquals(1, doc.getEffectiveSemanticModels().size());
    }

    @Test
    void aVersionlessFlatDocumentWithAnEmptyLegacyBlockIsStillCurrent() throws Exception {
        for (String extra : List.of("ontology_mappings: []\n", "ontology: []\n", "semantic_model: ~\n")) {
            OssieDocument doc = new OssieYamlReader().readString(FLAT_BODY + extra);

            assertEquals(OssieVersions.CURRENT, doc.getVersion(), extra);
            assertEquals(Boolean.FALSE, doc.getReadInLegacyShape(), extra);
            assertTrue(codes(doc).contains("VERSION_ASSUMED"), extra);
        }
    }

    /** Upstream's 0.3 ontology documents: root concepts, versioned models inside ontology_mappings. */
    private static final String UPSTREAM_ONTOLOGY_DOC =
            """
            name: Flights
            concepts:
            - {name: Airport, type: Entity}
            ontology_mappings:
            - name: map
              semantic_model:
                version: 0.3.0.dev0
                name: Flights semantic model
                datasets:
                - name: airport
                  source: airport
                  fields:
                  - {name: code, expression: {sql: code}}
            """;

    @Test
    void aVersionlessUpstreamOntologyDocumentIsNotLegacy() throws Exception {
        for (String yaml : List.of(
                UPSTREAM_ONTOLOGY_DOC,
                UPSTREAM_ONTOLOGY_DOC.replace("concepts:\n- {name: Airport, type: Entity}\n", ""))) {
            OssieDocument doc = new OssieYamlReader().readString(yaml);

            assertEquals(Boolean.FALSE, doc.getReadInLegacyShape(), yaml);
            assertEquals(OssieVersions.CURRENT, doc.getVersion(), yaml);
            assertTrue(codes(doc).contains("VERSION_ASSUMED"), yaml);
            assertEquals(
                    "code",
                    doc.getEffectiveSemanticModels()
                            .get(0)
                            .getDatasets()
                            .get(0)
                            .getFields()
                            .get(0)
                            .getExpression()
                            .getSql());
        }
    }

    @Test
    void rootAiContextBesideALegacyWrapperDoesNotAddAModel() throws Exception {
        String yaml =
                """
                version: 0.1.0
                name: doc
                description: d
                ai_context: {instructions: hi}
                custom_extensions: [{vendor_name: X, data: '{}'}]
                semantic_model:
                - name: m
                  datasets:
                  - {name: t, source: t}
                """;
        OssieDocument doc = new OssieYamlReader().readString(yaml);

        assertEquals(1, doc.getSemanticModel().size());
        assertEquals("m", doc.getModel().getName());
        assertTrue(doc.getReadWarnings().stream()
                .anyMatch(w -> w.code().equals("UNKNOWN_PROPERTY") && w.path().equals("/ai_context")));
    }

    @Test
    void aVersionlessLegacyDocumentIsReadAsTheDefaultLegacyVersionWithAWarning() throws Exception {
        String yaml =
                """
                semantic_model:
                - name: m
                  datasets:
                  - {name: t, source: t}
                  metrics:
                  - name: a
                    expression:
                      dialects: [{dialect: OSSIE_SQL_2026, expression: SUM(t.x)}]
                """;
        OssieDocument doc = new OssieYamlReader().readString(yaml);

        // One assumed version for the document and for how it is read.
        assertEquals(OssieVersions.V0_2_0_DEV0, doc.getVersion());
        assertEquals(Boolean.TRUE, doc.getReadInLegacyShape());
        assertTrue(codes(doc).contains("VERSION_ASSUMED"));
        assertTrue(doc.getReadWarnings().get(0).message().contains(OssieVersions.V0_2_0_DEV0));
        assertEquals(
                "SUM(t.x)", doc.getModel().getMetrics().get(0).getExpression().getSql());
    }

    @Test
    void writingAnUpstreamOntologyDocumentAsCurrentNamesTheOntologyBlocks() throws Exception {
        OssieDocument doc = readResource("/upstream/ontology/flights.yaml");
        assertEquals(OssieVersions.CURRENT, doc.getVersion());

        OssieWriteException e = assertThrows(OssieWriteException.class, () -> new OssieYamlWriter().writeAsString(doc));

        assertTrue(e.getMessage().contains("ontology_mappings"), e.getMessage());
    }
}
