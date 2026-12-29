/*
 *   Copyright 2026 Spicule Ltd
 *   Apache License, Version 2.0.
 */
package bi.saiku.ossie.sql;

import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import bi.saiku.ossie.sql.internal.OssieSchemaFactory;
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

    private static IllegalArgumentException engineRejects(String yaml) {
        return assertThrows(IllegalArgumentException.class, () -> OssieEngine.builder()
                .semanticModelYaml(yaml)
                .jdbcUrl("jdbc:h2:mem:unused")
                .build()
                .close());
    }

    @Test
    void engineRejectsRelationshipWithMoreFromColumnsThanToColumns() {
        IllegalArgumentException e = engineRejects(model("[order_id, ver]", "[id]"));
        assertTrue(e.getMessage().contains("'l_o'"), e.getMessage());
        assertTrue(
                e.getMessage().contains("2 from_columns") && e.getMessage().contains("1 to_columns"), e.getMessage());
    }

    @Test
    void engineRejectsRelationshipWithMoreToColumnsThanFromColumns() {
        IllegalArgumentException e = engineRejects(model("[order_id]", "[id, amount]"));
        assertTrue(e.getMessage().contains("'l_o'"), e.getMessage());
    }

    @Test
    void engineRejectsRelationshipWithoutKeys() {
        IllegalArgumentException e = engineRejects(model("[]", "[]"));
        assertTrue(e.getMessage().contains("'l_o'"), e.getMessage());
    }

    @Test
    void schemaFactoryRejectsRelationshipWithMismatchedKeys() {
        Map<String, Object> operand = Map.of(OssieSchemaFactory.OP_OSSIE_YAML_INLINE, model("[order_id, ver]", "[id]"));
        IllegalArgumentException e = assertThrows(IllegalArgumentException.class, () -> new OssieSchemaFactory()
                .create(CalciteSchema.createRootSchema(false).plus(), "Shop", operand));
        assertTrue(e.getMessage().contains("'l_o'"), e.getMessage());
    }
}
