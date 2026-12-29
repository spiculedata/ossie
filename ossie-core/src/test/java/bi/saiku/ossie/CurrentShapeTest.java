/*
 *   Copyright 2026 Spicule Ltd
 *   Apache License, Version 2.0.
 */
package bi.saiku.ossie;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import bi.saiku.ossie.model.CustomExtension;
import bi.saiku.ossie.model.Dataset;
import bi.saiku.ossie.model.DatasetSource;
import bi.saiku.ossie.model.Field;
import bi.saiku.ossie.model.Metric;
import bi.saiku.ossie.model.OssieDocument;
import bi.saiku.ossie.model.Relationship;
import bi.saiku.ossie.model.SemanticModel;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.dataformat.yaml.YAMLFactory;
import java.util.List;
import org.junit.jupiter.api.Test;

/** Reading and writing the {@code 0.3.0.dev0} document shape and its new keys. */
class CurrentShapeTest {

    private static final ObjectMapper YAML = new ObjectMapper(new YAMLFactory());

    static final String DOC =
            """
            version: 0.3.0.dev0
            name: sales
            ai_context: Use this model for sales questions
            datasets:
            - name: orders
              source:
                kind: table
                identifier: [sales, public, "order.lines"]
              primary_key: [order_id]
              fields:
              - name: order_id
                expression:
                  sql: o_orderkey
              - name: ordered_on
                expression:
                  sql: o_orderdate
                datatype: Date
                display_name: Order date
                extended_metadata:
                  default_time_granularity: month
                  group_labels: [Dates]
              - name: amount
                expression:
                  sql: o_totalprice
                  nonportable_dialects:
                  - dialect: SNOWFLAKE
                    expression: O_TOTALPRICE::NUMBER
                extended_metadata:
                  default_aggregation: sum
                  hidden: false
              metrics:
              - name: total_amount
                expression:
                  sql: SUM(amount)
                datatype: Decimal
                extended_metadata:
                  desired_direction: higher_is_better
              - name: line_count
                expression:
                  sql: COUNT(source.l_linenumber)
            - name: customers
              source: sales.public.customers
              fields:
              - name: id
                expression:
                  sql: c_custkey
                nonportable_extensions:
                - vendor_name: SAIKU
                  data:
                    pii:
                      level: mask
            relationships:
            - name: orders_to_customers
              from: orders
              to: customers
              from_columns: [order_id]
              to_columns: [id]
              cardinality: ManyToOne
            metrics:
            - name: revenue_per_customer
              expression:
                sql: AGG(orders.total_amount) / COUNT(DISTINCT customers.id)
              display_name: Revenue per customer
            nonportable_extensions:
            - vendor_name: DBT
              data:
                project_name: tpcds
                enabled: true
            """;

    @Test
    void readsOneModelAtTheRoot() throws Exception {
        OssieDocument doc = new OssieYamlReader().readString(DOC);

        assertEquals("0.3.0.dev0", doc.getVersion());
        assertEquals(List.of(), doc.getReadWarnings());
        SemanticModel model = doc.getModel();
        assertEquals("sales", model.getName());
        assertEquals(1, doc.getSemanticModel().size());
        assertEquals("Use this model for sales questions", model.getAiContext().getInstructions());
        assertTrue(model.getAiContext().isStringForm());
    }

    @Test
    void readsStructuredSourcesWithoutLosingDotsInParts() throws Exception {
        Dataset orders = new OssieYamlReader().readString(DOC).getModel().findDataset("orders");

        DatasetSource source = orders.getSourceSpec();
        assertEquals("table", source.getKind());
        assertEquals(List.of("sales", "public", "order.lines"), source.getIdentifier());
        assertEquals("order.lines", source.getTableName());
        assertTrue(source.isSupportedKind());
        // The legacy single-string view joins the parts (lossy for parts with dots).
        assertEquals("sales.public.order.lines", orders.getSource());
    }

    @Test
    void readsPortableAndNonPortableExpressions() throws Exception {
        Field amount = new OssieYamlReader()
                .readString(DOC)
                .getModel()
                .findDataset("orders")
                .findField("AMOUNT");

        assertEquals("o_totalprice", amount.getExpression().getSql());
        assertEquals("O_TOTALPRICE::NUMBER", amount.getExpression().findDialect("snowflake"));
        assertEquals(1, amount.getExpression().getNonportableDialects().size());
    }

    @Test
    void readsDatasetScopedMetricsDatatypesAndExtendedMetadata() throws Exception {
        Dataset orders = new OssieYamlReader().readString(DOC).getModel().findDataset("orders");

        Metric total = orders.findMetric("total_amount");
        assertEquals("SUM(amount)", total.getExpression().getSql());
        assertEquals("Decimal", total.getDatatype());
        assertEquals("higher_is_better", total.getExtendedMetadata().getDesiredDirection());

        Field orderedOn = orders.findField("ordered_on");
        assertEquals("Order date", orderedOn.getDisplayName());
        assertEquals("month", orderedOn.getExtendedMetadata().getDefaultTimeGranularity());
        assertEquals(List.of("Dates"), orderedOn.getExtendedMetadata().getGroupLabels());
        assertTrue(orderedOn.isTimeDimension(), "temporal datatype defaults is_time to true");
        assertFalse(orders.findField("order_id").isTimeDimension());
        assertEquals(
                Boolean.FALSE, orders.findField("amount").getExtendedMetadata().getHidden());
    }

    @Test
    void readsCardinalityWithManyToOneDefault() throws Exception {
        Relationship rel = new OssieYamlReader()
                .readString(DOC)
                .getModel()
                .getRelationships()
                .get(0);
        assertEquals("ManyToOne", rel.getCardinality());

        Relationship bare = new Relationship();
        assertNull(bare.getCardinality());
        assertEquals(Relationship.MANY_TO_ONE, bare.getEffectiveCardinality());
    }

    @Test
    void objectExtensionDataIsStructuredAndStillAvailableAsAString() throws Exception {
        OssieDocument doc = new OssieYamlReader().readString(DOC);
        CustomExtension pii = doc.getModel()
                .findDataset("customers")
                .findField("id")
                .getNonportableExtensions()
                .get(0);

        assertEquals("SAIKU", pii.getVendorName());
        assertTrue(pii.isObjectData());
        assertEquals("mask", pii.getDataNode().path("pii").path("level").asText());
        // Legacy callers that parse getData() as a JSON string keep working.
        JsonNode reparsed = new ObjectMapper().readTree(pii.getData());
        assertEquals("mask", reparsed.path("pii").path("level").asText());

        CustomExtension dbt = doc.getModel().getCustomExtensions().get(0);
        assertTrue(dbt.getDataNode().path("enabled").isBoolean());
    }

    @Test
    void writesTheSameShapeBackLosslessly() throws Exception {
        OssieDocument doc = new OssieYamlReader().readString(DOC);

        OssieYamlWriter.Result written = new OssieYamlWriter().write(doc, doc.getVersion());

        assertEquals(YAML.readTree(DOC), YAML.readTree(written.yaml()), written.yaml());
        assertEquals(List.of(), written.warnings());
    }

    @Test
    void anObjectAiContextKeepsExamplesAndUnknownKeys() throws Exception {
        String yaml = DOC.replace(
                "ai_context: Use this model for sales questions",
                "ai_context:\n  instructions: Sales\n  examples: [revenue by month]\n  tone: terse");
        OssieDocument doc = new OssieYamlReader().readString(yaml);

        assertEquals(List.of("revenue by month"), doc.getModel().getAiContext().getExamples());
        assertEquals(
                "terse",
                doc.getModel()
                        .getAiContext()
                        .getAdditionalProperties()
                        .get("tone")
                        .asText());
        assertEquals(YAML.readTree(yaml), YAML.readTree(new OssieYamlWriter().writeAsString(doc)));
    }

    @Test
    void buildsAndWritesACurrentDocumentProgrammatically() throws Exception {
        OssieDocument doc = new OssieDocument();
        doc.setVersion(OssieVersions.CURRENT);
        SemanticModel model = new SemanticModel();
        model.setName("m");
        Dataset ds = new Dataset();
        ds.setName("t");
        ds.setSourceSpec(DatasetSource.table(List.of("db", "t")));
        Field f = new Field();
        f.setName("x");
        f.setExpression(bi.saiku.ossie.model.Expression.portable("x"));
        ds.getFields().add(f);
        ds.getCustomExtensions()
                .add(CustomExtension.ofObject("SAIKU", YAML.createObjectNode().put("k", "v")));
        model.getDatasets().add(ds);
        doc.setModel(model);

        JsonNode out = YAML.readTree(new OssieYamlWriter().writeAsString(doc));

        assertEquals("0.3.0.dev0", out.path("version").asText());
        assertEquals("m", out.path("name").asText());
        assertFalse(out.has("semantic_model"));
        assertEquals("db", out.at("/datasets/0/source/identifier/0").asText());
        assertEquals("x", out.at("/datasets/0/fields/0/expression/sql").asText());
        assertEquals("v", out.at("/datasets/0/nonportable_extensions/0/data/k").asText());
    }

    @Test
    void unknownPropertiesAreReportedNotSilentlyDropped() throws Exception {
        String yaml = DOC.replace("  cardinality: ManyToOne", "  cardinality: ManyToOne\n  join_type: left");
        OssieDocument doc = new OssieYamlReader().readString(yaml);

        assertEquals(1, doc.getReadWarnings().size(), doc.getReadWarnings().toString());
        OssieWarning w = doc.getReadWarnings().get(0);
        assertEquals("UNKNOWN_PROPERTY", w.code());
        assertEquals("/relationships/0/join_type", w.path());
    }

    @Test
    void unsupportedSourceKindsAreKeptAndFlagged() throws Exception {
        String yaml = DOC.replace("  source: sales.public.customers", "  source: {kind: query, sql: select 1}");
        OssieDocument doc = new OssieYamlReader().readString(yaml);
        DatasetSource src = doc.getModel().findDataset("customers").getSourceSpec();

        assertEquals("query", src.getKind());
        assertFalse(src.isSupportedKind());
        assertNull(doc.getModel().findDataset("customers").getSource());
        assertEquals(YAML.readTree(yaml), YAML.readTree(new OssieYamlWriter().writeAsString(doc)));
    }
}
