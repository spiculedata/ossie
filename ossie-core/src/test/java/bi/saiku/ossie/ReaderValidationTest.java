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
import java.io.IOException;
import org.junit.jupiter.api.Test;

/** Documents the reader must reject, because reading them would change what they mean. */
class ReaderValidationTest {

    private static final String TWO_TO_ONE_CURRENT =
            """
            version: 0.3.0.dev0
            name: m
            datasets:
            - {name: lines, source: lines}
            - {name: orders, source: orders}
            relationships:
            - {name: l_o, from: lines, to: orders, from_columns: [order_id, ver], to_columns: [id]}
            """;

    private static final String TWO_TO_ONE_LEGACY =
            """
            version: 0.1.0
            semantic_model:
            - name: m
              datasets:
              - {name: lines, source: lines}
              - {name: orders, source: orders}
              relationships:
              - {name: l_o, from: lines, to: orders, from_columns: [order_id, ver], to_columns: [id]}
            """;

    private static final String TWO_TO_ONE_ONTOLOGY_MAPPING =
            """
            version: 0.2.0.dev0
            ontology_mappings:
            - name: map
              semantic_model:
                name: m
                datasets:
                - {name: lines, source: lines}
                - {name: orders, source: orders}
                relationships:
                - {name: l_o, from: lines, to: orders, from_columns: [order_id], to_columns: [id, ver]}
            """;

    private static String fields(String... names) {
        StringBuilder out = new StringBuilder("[");
        for (String name : names) {
            if (out.length() > 1) out.append(", ");
            out.append("{name: ")
                    .append(name)
                    .append(", expression: {sql: ")
                    .append(name)
                    .append("}}");
        }
        return out.append("]").toString();
    }

    private static IOException rejected(String yaml) {
        return assertThrows(IOException.class, () -> new OssieYamlReader().readString(yaml));
    }

    @Test
    void relationshipColumnCountMismatchIsRejectedInEveryShape() {
        for (String yaml : new String[] {TWO_TO_ONE_CURRENT, TWO_TO_ONE_LEGACY, TWO_TO_ONE_ONTOLOGY_MAPPING}) {
            String message = rejected(yaml).getMessage();
            assertTrue(message.contains("relationship 'l_o'"), message);
            assertTrue(message.contains("from_columns") && message.contains("to_columns"), message);
        }
    }

    @Test
    void relationshipsWithMatchingColumnCountsAreAccepted() throws Exception {
        // A current document's relationship columns name fields of the joined datasets.
        String yaml = TWO_TO_ONE_CURRENT
                .replace("[id]", "[id, ver]")
                .replace(
                        "{name: lines, source: lines}",
                        "{name: lines, source: lines, fields: " + fields("order_id", "ver") + "}")
                .replace(
                        "{name: orders, source: orders}",
                        "{name: orders, source: orders, fields: " + fields("id", "ver") + "}");
        OssieDocument doc = new OssieYamlReader().readString(yaml);
        assertEquals(1, doc.getModel().getRelationships().size());
    }

    @Test
    void datasetNamesThatDifferOnlyInCaseAreRejected() {
        String yaml =
                """
                version: 0.3.0.dev0
                name: m
                datasets:
                - {name: orders, source: j_orders}
                - {name: ORDERS, source: j_lines}
                """;
        String message = rejected(yaml).getMessage();
        assertTrue(message.contains("'orders'") && message.contains("'ORDERS'"), message);
        assertTrue(message.contains("model 'm'"), message);
    }

    @Test
    void repeatedDatasetNamesAreRejectedInLegacyDocumentsToo() {
        String yaml = "version: 0.2.0.dev0\nsemantic_model:\n- name: m\n  datasets:\n"
                + "  - {name: t, source: a}\n  - {name: t, source: b}\n";
        assertTrue(rejected(yaml).getMessage().contains("'t'"));
    }

    @Test
    void theSameDatasetNameInTwoModelsIsAccepted() throws Exception {
        String yaml = "version: 0.2.0.dev0\nsemantic_model:\n- name: a\n  datasets:\n  - {name: t, source: a}\n"
                + "- name: b\n  datasets:\n  - {name: T, source: b}\n";
        assertEquals(
                2, new OssieYamlReader().readString(yaml).getSemanticModel().size());
    }

    @Test
    void duplicateKeysAreRejectedInsteadOfKeepingTheLastValue() {
        String yaml =
                """
                version: 0.3.0.dev0
                name: m
                datasets:
                - name: orders
                  source: orders
                  fields:
                  - name: amount
                    expression: {sql: amount}
                    expression: {sql: amount * 100}
                """;
        String message = rejected(yaml).getMessage();
        assertTrue(message.contains("repeats key 'expression'"), message);
        assertTrue(message.contains("line 9"), message);
    }

    @Test
    void duplicateRootKeysAreRejected() {
        String yaml = "version: 0.3.0.dev0\nname: m\ndatasets:\n- {name: a, source: a}\ndatasets:\n"
                + "- {name: b, source: b}\n";
        assertTrue(rejected(yaml).getMessage().contains("'datasets'"));
    }

    @Test
    void documentsLargerThanSnakeYamlsDefaultLimitAreRead() throws Exception {
        String description = "x".repeat(4 * 1024 * 1024);
        String yaml = "version: 0.3.0.dev0\nname: m\ndescription: " + description + "\ndatasets: []\n";

        OssieDocument doc = new OssieYamlReader().readString(yaml);

        assertEquals(description.length(), doc.getModel().getDescription().length());
    }

    @Test
    void documentsOverTheSizeLimitAreRejectedWithAClearMessage() {
        int limit = OssieYamlReader.MAX_DOCUMENT_CODE_POINTS;
        String line = "- xxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxx\n";
        String yaml = "version: 0.3.0.dev0\nname: m\ndatasets: []\nai_context:\n  synonyms:\n"
                + ("  " + line).repeat(limit / line.length() + 1);

        String message = rejected(yaml).getMessage();

        assertTrue(message.contains(String.valueOf(limit)), message);
        assertTrue(message.contains("Ossie document"), message);
    }

    @Test
    void relationshipsWithEmptyOrMissingColumnsAreRejected() {
        String empty = TWO_TO_ONE_CURRENT.replace(
                "from_columns: [order_id, ver], to_columns: [id]", "from_columns: [], to_columns: []");
        String missing = TWO_TO_ONE_CURRENT.replace(", from_columns: [order_id, ver], to_columns: [id]", "");
        String legacyMissing = TWO_TO_ONE_LEGACY.replace(", from_columns: [order_id, ver], to_columns: [id]", "");
        for (String yaml : new String[] {empty, missing, legacyMissing}) {
            String message = rejected(yaml).getMessage();
            assertTrue(message.contains("relationship 'l_o'"), message);
            assertTrue(message.contains("at least one"), message);
            assertFalse(message.contains("null"), message);
        }
    }

    @Test
    void duplicateKeyErrorsNameTheKeyAndPosition() {
        String yaml = "version: 0.3.0.dev0\nname: m\nname: n\ndatasets: []\n";
        IOException e = rejected(yaml);
        assertTrue(e.getMessage().startsWith("Ossie document repeats key 'name' at line 3, column"), e.getMessage());
    }
}
