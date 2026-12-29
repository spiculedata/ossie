/*
 *   Copyright 2026 Spicule Ltd
 *   Apache License, Version 2.0.
 */
package bi.saiku.ossie.sql;

import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import bi.saiku.ossie.OssieYamlReader;
import bi.saiku.ossie.model.OssieDocument;
import bi.saiku.ossie.model.Relationship;
import bi.saiku.ossie.model.SemanticModel;
import bi.saiku.ossie.sql.internal.OssieSchema;
import bi.saiku.ossie.sql.internal.OssieSchemaFactory;
import java.io.IOException;
import java.util.List;
import java.util.Map;
import org.apache.calcite.jdbc.CalciteSchema;
import org.junit.jupiter.api.Test;

/**
 * A relationship must join on as many {@code to_columns} as {@code from_columns}, and on at least
 * one; anything else has no join condition to build and must be rejected rather than run as a
 * cross join.
 */
class RelationshipKeysTest {

    private static final String MODEL =
            """
            version: 0.3.0.dev0
            name: Shop
            datasets:
            - name: lines
              source: LINES
              fields:
              - {name: order_id, expression: {sql: "ORDER_ID"}}
              - {name: ver, expression: {sql: "VER"}}
            - name: orders
              source: ORDERS
              fields:
              - {name: id, expression: {sql: "ID"}}
              - {name: amount, expression: {sql: "AMOUNT"}}
            relationships:
            - {name: l_o, from: lines, to: orders, from_columns: %s, to_columns: %s}
            """;

    private static String model(String fromColumns, String toColumns) {
        return MODEL.formatted(fromColumns, toColumns);
    }

    /**
     * A document built in code with the given relationship keys. It starts from valid YAML and
     * sets the keys on the model objects, so the engine's own check is what rejects them (the
     * YAML reader may reject unpaired keys itself; documents built in code never pass through it).
     */
    private static OssieDocument documentWithKeys(List<String> fromColumns, List<String> toColumns) throws IOException {
        OssieDocument doc = new OssieYamlReader().readString(model("[order_id]", "[id]"));
        Relationship rel =
                doc.getEffectiveSemanticModels().get(0).getRelationships().get(0);
        rel.setFromColumns(fromColumns);
        rel.setToColumns(toColumns);
        return doc;
    }

    private static IllegalArgumentException engineRejects(OssieDocument doc) {
        return assertThrows(IllegalArgumentException.class, () -> OssieEngine.builder()
                .semanticModel(doc)
                .jdbcUrl("jdbc:h2:mem:unused")
                .build()
                .close());
    }

    @Test
    void engineRejectsRelationshipWithMoreFromColumnsThanToColumns() throws IOException {
        IllegalArgumentException e = engineRejects(documentWithKeys(List.of("order_id", "ver"), List.of("id")));
        assertTrue(e.getMessage().contains("'l_o'"), e.getMessage());
        assertTrue(
                e.getMessage().contains("2 from_columns") && e.getMessage().contains("1 to_columns"), e.getMessage());
    }

    @Test
    void engineRejectsRelationshipWithMoreToColumnsThanFromColumns() throws IOException {
        IllegalArgumentException e = engineRejects(documentWithKeys(List.of("order_id"), List.of("id", "amount")));
        assertTrue(e.getMessage().contains("'l_o'"), e.getMessage());
    }

    @Test
    void engineRejectsRelationshipWithoutKeys() throws IOException {
        IllegalArgumentException e = engineRejects(documentWithKeys(List.of(), List.of()));
        assertTrue(e.getMessage().contains("'l_o'"), e.getMessage());
    }

    @Test
    void schemaRejectsRelationshipWithMismatchedKeys() throws IOException {
        SemanticModel model = documentWithKeys(List.of("order_id", "ver"), List.of("id"))
                .getEffectiveSemanticModels()
                .get(0);
        IllegalArgumentException e =
                assertThrows(IllegalArgumentException.class, () -> new OssieSchema(model, null, null));
        assertTrue(e.getMessage().contains("'l_o'"), e.getMessage());
    }

    /** Through YAML: rejected, naming the relationship, by the schema factory or the YAML reader. */
    @Test
    void schemaFactoryRejectsRelationshipWithMismatchedKeys() {
        Map<String, Object> operand = Map.of(OssieSchemaFactory.OP_OSSIE_YAML_INLINE, model("[order_id, ver]", "[id]"));
        RuntimeException e = assertThrows(RuntimeException.class, () -> new OssieSchemaFactory()
                .create(CalciteSchema.createRootSchema(false).plus(), "Shop", operand));
        StringBuilder messages = new StringBuilder();
        for (Throwable t = e; t != null; t = t.getCause())
            messages.append(t.getMessage()).append(" | ");
        assertTrue(messages.toString().contains("l_o"), messages.toString());
    }
}
