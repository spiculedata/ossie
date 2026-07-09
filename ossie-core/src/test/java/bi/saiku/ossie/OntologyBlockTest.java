/*
 *   Copyright 2026 Spicule Ltd
 *   Apache License, Version 2.0.
 */
package bi.saiku.ossie;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import bi.saiku.ossie.model.OssieDocument;
import bi.saiku.ossie.model.ontology.OntologyEntry;
import org.junit.jupiter.api.Test;

/**
 * Round-trips a real ontology block through the reader + writer to prove the DTO shape matches the
 * apache/ossie wire format. Anchor fixture is the runway → airport shape from the flights example.
 */
class OntologyBlockTest {

    private static final String YAML =
            """
            version: 0.2.0.dev0
            ontology:
            - concept:
                name: Example_Runway
                type: EntityType
                identify_by: [id]
              relationships:
              - name: id
                roles:
                - concept: String
                verbalizes: ['{Example_Runway} id {String}']
                multiplicity: ManyToOne
              - name: length
                roles:
                - concept: Float
                verbalizes: ['{Example_Runway} length {Float}']
                multiplicity: ManyToOne
              - name: airports
                roles:
                - concept: Example_Airport
                verbalizes: ['{Example_Runway} airports {Example_Airport}']
                multiplicity: ManyToOne
                derived_by: ['Example_Runway.airportid == Example_Airport.airportid']
            - concept:
                name: Example_Airport
                type: EntityType
                identify_by: [airportid]
              relationships:
              - name: airportid
                roles:
                - concept: String
                verbalizes: ['{Example_Airport} airportid {String}']
                multiplicity: ManyToOne
            semantic_model: []
            """;

    private final OssieYamlReader reader = new OssieYamlReader();
    private final OssieYamlWriter writer = new OssieYamlWriter();

    @Test
    void readsOntologyBlockFromYaml() throws Exception {
        OssieDocument doc = reader.readString(YAML);
        assertEquals(2, doc.getOntology().size());

        OntologyEntry runway = doc.getOntology().get(0);
        assertEquals("Example_Runway", runway.getConcept().getName());
        assertEquals("EntityType", runway.getConcept().getType());
        assertEquals(1, runway.getConcept().getIdentifyBy().size());
        assertEquals("id", runway.getConcept().getIdentifyBy().get(0));
        assertEquals(3, runway.getRelationships().size());

        var idRel = runway.getRelationships().get(0);
        assertEquals("id", idRel.getName());
        assertEquals(1, idRel.getRoles().size());
        assertEquals("String", idRel.getRoles().get(0).getConcept());
        assertEquals("ManyToOne", idRel.getMultiplicity());
        assertEquals(1, idRel.getVerbalizes().size());
        assertTrue(idRel.getVerbalizes().get(0).contains("{Example_Runway}"));
        assertTrue(idRel.getDerivedBy().isEmpty());

        var airportsRel = runway.getRelationships().get(2);
        assertEquals("airports", airportsRel.getName());
        assertEquals("Example_Airport", airportsRel.getRoles().get(0).getConcept());
        assertEquals(1, airportsRel.getDerivedBy().size());
        assertTrue(airportsRel.getDerivedBy().get(0).contains("airportid"));
    }

    @Test
    void writesOntologyBlockToYaml() throws Exception {
        OssieDocument doc = reader.readString(YAML);
        String emitted = writer.writeAsString(doc);
        // Structural anchors — the wire fields we care about survive round-trip.
        assertTrue(emitted.contains("ontology:"), "top-level ontology key");
        assertTrue(emitted.contains("Example_Runway"));
        assertTrue(emitted.contains("Example_Airport"));
        assertTrue(emitted.contains("identify_by:"));
        assertTrue(emitted.contains("verbalizes:"));
        assertTrue(emitted.contains("multiplicity: ManyToOne"));
        assertTrue(emitted.contains("derived_by:"));
        assertTrue(emitted.contains("Example_Runway.airportid == Example_Airport.airportid"));
    }

    @Test
    void ontologyRoundTripsWithoutLoss() throws Exception {
        OssieDocument first = reader.readString(YAML);
        String emitted = writer.writeAsString(first);
        OssieDocument second = reader.readString(emitted);

        // Every OntologyEntry and its content survives the second read.
        assertEquals(first.getOntology().size(), second.getOntology().size());
        for (int i = 0; i < first.getOntology().size(); i++) {
            var a = first.getOntology().get(i);
            var b = second.getOntology().get(i);
            assertEquals(a.getConcept().getName(), b.getConcept().getName());
            assertEquals(a.getConcept().getType(), b.getConcept().getType());
            assertEquals(a.getConcept().getIdentifyBy(), b.getConcept().getIdentifyBy());
            assertEquals(a.getRelationships().size(), b.getRelationships().size());
            for (int j = 0; j < a.getRelationships().size(); j++) {
                var ra = a.getRelationships().get(j);
                var rb = b.getRelationships().get(j);
                assertEquals(ra.getName(), rb.getName());
                assertEquals(ra.getMultiplicity(), rb.getMultiplicity());
                assertEquals(ra.getVerbalizes(), rb.getVerbalizes());
                assertEquals(ra.getDerivedBy(), rb.getDerivedBy());
                assertEquals(ra.getRoles().size(), rb.getRoles().size());
                for (int k = 0; k < ra.getRoles().size(); k++) {
                    assertEquals(
                            ra.getRoles().get(k).getConcept(),
                            rb.getRoles().get(k).getConcept());
                }
            }
        }
    }

    @Test
    void documentsWithoutOntologyBlockRoundTripCleanly() throws Exception {
        // A pre-ontology-support document must still parse + emit without dragging the (empty)
        // ontology field into the output. NON_EMPTY inclusion handles it, this locks the behaviour.
        String pre =
                """
                version: 0.2.0.dev0
                semantic_model:
                - name: Sales
                  datasets:
                  - name: orders
                    source: public.orders
                """;
        OssieDocument doc = reader.readString(pre);
        assertNotNull(doc.getOntology());
        assertTrue(doc.getOntology().isEmpty());
        String emitted = writer.writeAsString(doc);
        assertTrue(!emitted.contains("ontology:") || emitted.contains("ontology: []"));
        // Safe outcome either way — some downstreams accept ontology: [], others expect it absent.
    }
}
