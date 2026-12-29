/*
 *   Copyright 2026 Spicule Ltd
 *   Apache License, Version 2.0.
 */
package bi.saiku.ossie;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import bi.saiku.ossie.model.CustomExtension;
import bi.saiku.ossie.model.Expression;
import bi.saiku.ossie.model.Field;
import bi.saiku.ossie.model.OssieDocument;
import bi.saiku.ossie.model.SemanticModel;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.dataformat.yaml.YAMLFactory;
import java.util.List;
import org.junit.jupiter.api.Test;

/** Reading legacy documents into the current model, and writing either shape from it. */
class LegacyShapeTest {

    private static final ObjectMapper YAML = new ObjectMapper(new YAMLFactory());

    /** The shape Saiku's exporter writes today. */
    static final String SAIKU_LEGACY =
            """
            version: 0.2.0.dev0
            semantic_model:
            - name: Sales
              datasets:
              - name: orders
                source: FCT_ORDERS
                primary_key: [ID]
                fields:
                - name: id
                  expression:
                    dialects:
                    - dialect: ANSI_SQL
                      expression: ID
                  custom_extensions:
                  - vendor_name: SAIKU
                    data: '{"display": {"caption": "Order"}, "pii": true}'
              metrics:
              - name: total_revenue
                expression:
                  dialects:
                  - dialect: ANSI_SQL
                    expression: SUM("orders"."ORDER_TOTAL")
                  - dialect: MDX
                    expression: '[Measures].[Revenue]'
                custom_extensions:
                - vendor_name: SAIKU
                  data: '{"aggregation_kind":"sum"}'
                - vendor_name: OTHER
                  data: not json at all
            """;

    @Test
    void legacyDocumentsReadIntoTheCurrentModel() throws Exception {
        OssieDocument doc = new OssieYamlReader().readString(SAIKU_LEGACY);

        assertEquals("0.2.0.dev0", doc.getVersion());
        SemanticModel model = doc.getModel();
        Field id = model.findDataset("orders").findField("id");
        // ANSI_SQL stays an opaque non-portable entry; it is not promoted to sql.
        assertNull(id.getExpression().getSql());
        assertEquals("ID", id.getExpression().findDialect("ANSI_SQL"));
        // The deprecated dialects view is the same list.
        assertEquals(
                id.getExpression().getNonportableDialects(), id.getExpression().getDialects());

        CustomExtension saiku = id.getCustomExtensions().get(0);
        assertTrue(saiku.isObjectData());
        assertEquals("Order", saiku.getDataNode().at("/display/caption").asText());
        assertEquals("{\"display\": {\"caption\": \"Order\"}, \"pii\": true}", saiku.getData());
    }

    @Test
    void aNonJsonLegacyPayloadIsKeptAsTextAndReported() throws Exception {
        OssieDocument doc = new OssieYamlReader().readString(SAIKU_LEGACY);

        CustomExtension other =
                doc.getModel().getMetrics().get(0).getCustomExtensions().get(1);
        assertFalse(other.isObjectData());
        assertEquals("not json at all", other.getData());
        assertEquals(
                List.of(new OssieWarning(
                        "NON_OBJECT_EXTENSION_DATA",
                        "/semantic_model/0/metrics/0/nonportable_extensions/1/data",
                        "extension data is a string that is not a JSON object; kept verbatim as text")),
                doc.getReadWarnings());
    }

    @Test
    void legacyDocumentsWriteBackInTheirOwnShapeUnchanged() throws Exception {
        OssieDocument doc = new OssieYamlReader().readString(SAIKU_LEGACY);

        String written = new OssieYamlWriter().writeAsString(doc);

        assertEquals(YAML.readTree(SAIKU_LEGACY), YAML.readTree(written), written);
    }

    @Test
    void newDocumentsStillWriteTheLegacyShapeByDefault() throws Exception {
        OssieDocument doc = new OssieDocument();
        SemanticModel m = new SemanticModel();
        m.setName("Sales");
        Field f = new Field();
        f.setName("id");
        f.setExpression(Expression.ansi("ID"));
        f.getCustomExtensions().add(new CustomExtension("SAIKU", "{\"pii\":true}"));
        bi.saiku.ossie.model.Dataset ds = new bi.saiku.ossie.model.Dataset();
        ds.setName("orders");
        ds.setSource("FCT_ORDERS");
        ds.getFields().add(f);
        m.getDatasets().add(ds);
        doc.getSemanticModel().add(m);

        JsonNode out = YAML.readTree(new OssieYamlWriter().writeAsString(doc));

        assertEquals("0.2.0.dev0", out.path("version").asText());
        assertEquals("Sales", out.at("/semantic_model/0/name").asText());
        assertEquals(
                "ID",
                out.at("/semantic_model/0/datasets/0/fields/0/expression/dialects/0/expression")
                        .asText());
        assertEquals(
                "{\"pii\":true}",
                out.at("/semantic_model/0/datasets/0/fields/0/custom_extensions/0/data")
                        .asText());
    }

    @Test
    void legacyDocumentsConvertToTheCurrentShape() throws Exception {
        OssieDocument doc = new OssieYamlReader().readString(SAIKU_LEGACY);

        OssieYamlWriter.Result r = new OssieYamlWriter().write(doc, OssieVersions.CURRENT);
        JsonNode out = YAML.readTree(r.yaml());

        assertEquals("0.3.0.dev0", out.path("version").asText());
        assertEquals("Sales", out.path("name").asText());
        assertFalse(out.has("semantic_model"));
        assertTrue(out.at("/datasets/0/fields/0/nonportable_extensions/0/data").isObject());
        assertTrue(
                out.at("/datasets/0/fields/0/nonportable_extensions/0/data/pii").asBoolean());
        assertEquals(
                "ANSI_SQL",
                out.at("/datasets/0/fields/0/expression/nonportable_dialects/0/dialect")
                        .asText());
        assertEquals(
                "not json at all",
                out.at("/metrics/0/nonportable_extensions/1/data/legacy_data").asText());
        assertTrue(r.warnings().stream().anyMatch(w -> w.code().equals("NON_OBJECT_EXTENSION_DATA")));
        assertTrue(r.warnings().stream().anyMatch(w -> w.code().equals("NO_PORTABLE_SQL")));
        assertFalse(r.yaml().contains(CustomExtension.LEGACY_DATA_STRING_PROPERTY));
    }

    @Test
    void currentDocumentsConvertToTheLegacyShape() throws Exception {
        OssieDocument doc = new OssieYamlReader().readString(CurrentShapeTest.DOC);

        OssieYamlWriter.Result r = new OssieYamlWriter().write(doc, OssieVersions.V0_2_0_DEV0);
        JsonNode out = YAML.readTree(r.yaml());

        assertEquals("sales", out.at("/semantic_model/0/name").asText());
        JsonNode ext = out.at("/semantic_model/0/datasets/1/fields/0/custom_extensions/0/data");
        assertTrue(ext.isTextual());
        assertEquals(
                "mask",
                new ObjectMapper().readTree(ext.asText()).at("/pii/level").asText());
        // 0.2.0.dev0 wrote the portable form as an OSSIE_SQL_2026 dialect entry.
        assertEquals(
                "OSSIE_SQL_2026",
                out.at("/semantic_model/0/datasets/0/fields/0/expression/dialects/0/dialect")
                        .asText());
        // A dotted part keeps the structured source and warns.
        assertTrue(out.at("/semantic_model/0/datasets/0/source").isObject());
        assertTrue(r.warnings().stream().anyMatch(w -> w.path().equals("/semantic_model/0/datasets/0/source")));
        assertTrue(r.warnings().stream().anyMatch(w -> w.path().equals("/semantic_model/0/datasets/0/metrics")));
        assertTrue(
                r.warnings().stream().anyMatch(w -> w.path().equals("/semantic_model/0/relationships/0/cardinality")));
    }

    @Test
    void writingOneOneVersionUsesAnsiSqlForThePortableForm() throws Exception {
        OssieDocument doc = new OssieYamlReader().readString(CurrentShapeTest.DOC);

        OssieYamlWriter.Result r = new OssieYamlWriter().write(doc, OssieVersions.V0_1_1);
        JsonNode out = YAML.readTree(r.yaml());

        assertEquals(
                "ANSI_SQL",
                out.at("/semantic_model/0/datasets/0/fields/0/expression/dialects/0/dialect")
                        .asText());
        assertTrue(r.warnings().stream().anyMatch(w -> w.code().equals("PORTABLE_SQL_AS_ANSI")));
    }

    @Test
    void ossieSqlDialectEntriesInLegacyDocumentsAreCopiedIntoSql() throws Exception {
        String yaml =
                """
                version: 0.2.0.dev0
                semantic_model:
                - name: m
                  datasets:
                  - name: t
                    source: t
                  metrics:
                  - name: a
                    expression:
                      dialects:
                      - dialect: OSSIE_SQL_2026
                        expression: SUM(t.x)
                      - dialect: ANSI_SQL
                        expression: SUM(X)
                  - name: b
                    expression:
                      sql: SUM(t.y)
                      dialects:
                      - dialect: OSSIE_SQL_2026
                        expression: SUM(t.z)
                """;
        OssieDocument doc = new OssieYamlReader().readString(yaml);
        SemanticModel m = doc.getModel();

        assertEquals("SUM(t.x)", m.getMetrics().get(0).getExpression().getSql());
        // The entry is copied, not moved: legacy readers of the dialect list still see it.
        assertEquals(
                2,
                m.getMetrics().get(0).getExpression().getNonportableDialects().size());
        // sql was authoritative; the differing entry stays as an opaque dialect, with a warning.
        assertEquals("SUM(t.y)", m.getMetrics().get(1).getExpression().getSql());
        assertEquals("SUM(t.z)", m.getMetrics().get(1).getExpression().findDialect("OSSIE_SQL_2026"));
        assertEquals(
                List.of("OSSIE_SQL_ENTRY_PROMOTED", "OSSIE_SQL_ENTRY_CONFLICT"),
                doc.getReadWarnings().stream().map(OssieWarning::code).toList());
    }

    @Test
    void anOssieSqlEntryInACurrentDocumentIsOpaque() throws Exception {
        String yaml =
                """
                version: 0.3.0.dev0
                name: m
                datasets:
                - name: t
                  source: t
                  fields:
                  - name: x
                    expression:
                      nonportable_dialects:
                      - dialect: OSSIE_SQL_2026
                        expression: x
                """;
        Field x = new OssieYamlReader()
                .readString(yaml)
                .getModel()
                .findDataset("t")
                .findField("x");

        assertNull(x.getExpression().getSql());
        assertEquals("x", x.getExpression().findDialect("OSSIE_SQL_2026"));
    }

    @Test
    void multiModelLegacyDocumentsReadButRefuseTheCurrentShape() throws Exception {
        String yaml =
                """
                version: 0.1.1
                semantic_model:
                - name: a
                  datasets: [{name: t, source: t}]
                - name: b
                  datasets: [{name: u, source: u}]
                """;
        OssieDocument doc = new OssieYamlReader().readString(yaml);

        assertEquals(2, doc.getSemanticModel().size());
        assertThrows(IllegalStateException.class, doc::getModel);
        OssieWriteException e =
                assertThrows(OssieWriteException.class, () -> new OssieYamlWriter().write(doc, OssieVersions.CURRENT));
        assertTrue(e.getMessage().contains("one document per model"), e.getMessage());
        // Legacy shape still round-trips both models.
        assertEquals(YAML.readTree(yaml), YAML.readTree(new OssieYamlWriter().writeAsString(doc)));
    }

    @Test
    void embeddedOntologyRefusesTheCurrentShapeInsteadOfBeingDropped() throws Exception {
        OssieDocument doc = new OssieYamlReader()
                .readString(
                        """
                        version: 0.2.0.dev0
                        ontology:
                        - concept: {name: C, type: EntityType}
                        semantic_model:
                        - name: a
                          datasets: [{name: t, source: t}]
                        """);

        assertThrows(OssieWriteException.class, () -> new OssieYamlWriter().write(doc, OssieVersions.CURRENT));
    }

    @Test
    void legacyKeysInACurrentDocumentAreAcceptedWithWarnings() throws Exception {
        String yaml =
                """
                version: 0.3.0.dev0
                name: m
                dialects: [ANSI_SQL]
                datasets:
                - name: t
                  source: t
                  custom_extensions:
                  - vendor_name: SAIKU
                    data: '{"a": 1}'
                  fields:
                  - name: x
                    expression:
                      dialects:
                      - dialect: ANSI_SQL
                        expression: X
                """;
        OssieDocument doc = new OssieYamlReader().readString(yaml);

        assertEquals(
                1, doc.getModel().findDataset("t").getNonportableExtensions().size());
        assertEquals(
                "X",
                doc.getModel().findDataset("t").findField("x").getExpression().findDialect("ANSI_SQL"));
        assertEquals(
                List.of("LEGACY_KEY", "LEGACY_KEY", "ROOT_DECLARATION_DROPPED"),
                doc.getReadWarnings().stream().map(OssieWarning::code).toList());
    }

    @Test
    void anObjectWrapperIsReadAsOneModel() throws Exception {
        OssieDocument doc = new OssieYamlReader()
                .readString("version: 0.1.1\nsemantic_model:\n  name: a\n  datasets: [{name: t, source: t}]\n");

        assertEquals("a", doc.getModel().getName());
        assertEquals("OBJECT_WRAPPER", doc.getReadWarnings().get(0).code());
    }
}
