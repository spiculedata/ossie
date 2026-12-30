/*
 *   Copyright 2026 Spicule Ltd
 *   Apache License, Version 2.0.
 */
package bi.saiku.ossie;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import bi.saiku.ossie.model.OssieDocument;
import java.io.IOException;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * Name and reference rules of the core spec (Datasets, Relationships, Fields, Metric Scoping rule 4,
 * Name Resolution): rejected in {@code 0.3.0.dev0} documents, reported as warnings in legacy ones.
 */
class ReaderNameChecksTest {

    /** A valid current document; each test breaks one rule in it. */
    private static final String BASE =
            """
            version: 0.3.0.dev0
            name: M
            datasets:
            - name: orders
              source: orders
              primary_key: [id]
              fields:
              - {name: id, expression: {sql: "id"}}
              - {name: cid, expression: {sql: "customer_id"}}
              - {name: amount, expression: {sql: "amount"}}
              metrics:
              - {name: total, expression: {sql: "SUM(amount)"}}
            - name: customers
              source: customers
              primary_key: [id]
              fields:
              - {name: id, expression: {sql: "id"}}
              - {name: region, expression: {sql: "region"}}
            relationships:
            - {name: o_c, from: orders, to: customers, from_columns: [cid], to_columns: [id]}
            metrics:
            - {name: revenue, expression: {sql: "SUM(orders.amount)"}}
            """;

    /** The same model in the legacy shape, as 0.1.0 read it. */
    private static final String LEGACY_BASE =
            """
            version: 0.1.0
            semantic_model:
            - name: M
              datasets:
              - name: orders
                source: orders
                primary_key: [id]
                fields:
                - {name: id, expression: {dialects: [{dialect: ANSI_SQL, expression: id}]}}
                - {name: cid, expression: {dialects: [{dialect: ANSI_SQL, expression: customer_id}]}}
                - {name: amount, expression: {dialects: [{dialect: ANSI_SQL, expression: amount}]}}
                metrics:
                - {name: total, expression: {dialects: [{dialect: ANSI_SQL, expression: SUM(amount)}]}}
              - name: customers
                source: customers
                primary_key: [id]
                fields:
                - {name: id, expression: {dialects: [{dialect: ANSI_SQL, expression: id}]}}
                - {name: region, expression: {dialects: [{dialect: ANSI_SQL, expression: region}]}}
              relationships:
              - {name: o_c, from: orders, to: customers, from_columns: [cid], to_columns: [id]}
              metrics:
              - {name: revenue, expression: {dialects: [{dialect: ANSI_SQL, expression: SUM(orders.amount)}]}}
            """;

    private static String rejected(String yaml) {
        return assertThrows(IOException.class, () -> new OssieYamlReader().readString(yaml))
                .getMessage();
    }

    private static List<OssieWarning> nameWarnings(String yaml) throws IOException {
        OssieDocument doc = new OssieYamlReader().readString(yaml);
        return doc.getReadWarnings().stream()
                .filter(w -> w.code().equals(OssieDocumentChecks.INVALID_MODEL))
                .toList();
    }

    private static void assertMentions(String message, String... parts) {
        for (String part : parts) assertTrue(message.contains(part), message);
    }

    @Test
    void theBaseDocumentsAreValid() throws Exception {
        assertEquals(List.of(), nameWarnings(BASE));
        assertEquals(List.of(), nameWarnings(LEGACY_BASE));
    }

    @Test
    void aFieldAndADatasetMetricWithTheSameNameAreRejected() {
        String yaml = BASE.replace(
                "  - {name: total, expression: {sql: \"SUM(amount)\"}}",
                "  - {name: total, expression: {sql: \"SUM(amount)\"}}\n  - {name: Amount, expression: {sql: \"SUM(amount)\"}}");
        assertMentions(rejected(yaml), "dataset 'orders'", "field 'amount'", "metric 'Amount'", "one namespace");
    }

    @Test
    void fieldNamesThatDifferOnlyInCaseAreRejected() {
        String yaml = BASE.replace(
                "  - {name: amount, expression: {sql: \"amount\"}}",
                "  - {name: amount, expression: {sql: \"amount\"}}\n  - {name: AMOUNT, expression: {sql: \"id\"}}");
        assertMentions(
                rejected(yaml),
                "dataset 'orders'",
                "fields 'amount' and 'AMOUNT'",
                "this engine resolves names ignoring case");
    }

    @Test
    void datasetMetricNamesThatDifferOnlyInCaseAreRejected() {
        String yaml = BASE.replace(
                "  - {name: total, expression: {sql: \"SUM(amount)\"}}",
                "  - {name: total, expression: {sql: \"SUM(amount)\"}}\n  - {name: TOTAL, expression: {sql: \"MAX(amount)\"}}");
        assertMentions(
                rejected(yaml),
                "dataset 'orders'",
                "metrics 'total' and 'TOTAL'",
                "this engine resolves names ignoring case");
    }

    @Test
    void aPrimaryKeyNamingANonFieldIsRejected() {
        String yaml = BASE.replaceFirst("primary_key: \\[id]", "primary_key: [order_id]");
        assertMentions(rejected(yaml), "primary_key of dataset 'orders'", "'order_id'", "not a field");
    }

    @Test
    void aPrimaryKeyRepeatingAFieldIgnoringCaseIsRejected() {
        String yaml = BASE.replaceFirst("primary_key: \\[id]", "primary_key: [id, ID]");
        assertMentions(rejected(yaml), "primary_key of dataset 'orders'", "more than once", "[id, ID]");
    }

    @Test
    void aUniqueKeyNamingANonFieldIsRejected() {
        String yaml = BASE.replaceFirst("primary_key: \\[id]", "primary_key: [id]\n  unique_keys: [[cid, nope]]");
        assertMentions(rejected(yaml), "unique_keys of dataset 'orders'", "'nope'", "not a field");
    }

    @Test
    void aRelationshipToAnUnknownDatasetIsRejected() {
        String yaml = BASE.replace("to: customers,", "to: nowhere,");
        assertMentions(rejected(yaml), "relationship 'o_c'", "dataset 'nowhere'", "not declared");
    }

    @Test
    void aRelationshipNamingANonFieldIsRejected() {
        String from = BASE.replace("from_columns: [cid]", "from_columns: [customer_id]");
        assertMentions(rejected(from), "relationship 'o_c'", "from_columns", "'customer_id'", "dataset 'orders'");
        String to = BASE.replace("to_columns: [id]", "to_columns: [cust_id]");
        assertMentions(rejected(to), "relationship 'o_c'", "to_columns", "'cust_id'", "dataset 'customers'");
    }

    @Test
    void twoRelationshipsWithTheSameNameAreRejected() {
        String rel = "- {name: o_c, from: orders, to: customers, from_columns: [cid], to_columns: [id]}\n";
        String yaml = BASE.replace(rel, rel + rel);
        assertMentions(rejected(yaml), "relationships named 'o_c'");
    }

    @Test
    void modelMetricNamesThatDifferOnlyInCaseAreRejected() {
        String yaml = BASE + "- {name: REVENUE, expression: {sql: \"COUNT(orders.id)\"}}\n";
        assertMentions(
                rejected(yaml), "model metrics 'revenue' and 'REVENUE'", "this engine resolves names ignoring case");
    }

    @Test
    void namesAreComparedIgnoringCaseWhenTheyResolve() throws Exception {
        String yaml = BASE.replaceFirst("primary_key: \\[id]", "primary_key: [ID]")
                .replace("from_columns: [cid]", "from_columns: [CID]")
                .replace("to: customers,", "to: Customers,");
        assertEquals(List.of(), nameWarnings(yaml));
    }

    @Test
    void aModelMetricNamedLikeADatasetIsAccepted() throws Exception {
        String yaml = BASE + "- {name: orders, expression: {sql: \"COUNT(orders.id)\"}}\n";
        assertEquals(List.of(), nameWarnings(yaml));
    }

    @Test
    void relationshipsInBothDirectionsAreAccepted() throws Exception {
        String yaml = BASE.replace(
                "relationships:\n",
                "relationships:\n- {name: c_o, from: customers, to: orders, from_columns: [id], to_columns: [cid]}\n");
        assertEquals(List.of(), nameWarnings(yaml));
    }

    @Test
    void everyProblemIsReported() {
        String yaml = BASE.replaceFirst("primary_key: \\[id]", "primary_key: [order_id]")
                .replace("to: customers,", "to: nowhere,");
        assertMentions(rejected(yaml), "'order_id'", "'nowhere'");
    }

    // --- legacy documents: 0.1.0 read these, so they are reported, not rejected ---------------

    @Test
    void legacyDocumentsGetWarningsInsteadOfErrors() throws Exception {
        String collision = LEGACY_BASE.replace(
                "    - {name: total, expression: {dialects: [{dialect: ANSI_SQL, expression: SUM(amount)}]}}",
                "    - {name: amount, expression: {dialects: [{dialect: ANSI_SQL, expression: SUM(amount)}]}}");
        String caseFields = LEGACY_BASE.replace(
                "    - {name: amount, expression: {dialects: [{dialect: ANSI_SQL, expression: amount}]}}",
                "    - {name: amount, expression: {dialects: [{dialect: ANSI_SQL, expression: amount}]}}\n"
                        + "    - {name: AMOUNT, expression: {dialects: [{dialect: ANSI_SQL, expression: id}]}}");
        String repeatedKey = LEGACY_BASE.replaceFirst("primary_key: \\[id]", "primary_key: [id, ID]");
        String unknownDataset = LEGACY_BASE.replace("to: customers,", "to: nowhere,");
        String rel = "  - {name: o_c, from: orders, to: customers, from_columns: [cid], to_columns: [id]}\n";
        String sameRelationship = LEGACY_BASE.replace(rel, rel + rel);
        String caseMetrics = LEGACY_BASE
                + "  - {name: REVENUE, expression: {dialects: [{dialect: ANSI_SQL, expression: COUNT(orders.id)}]}}\n";
        String[][] cases = {
            {collision, "/semantic_model/0/datasets/0", "field 'amount'"},
            {caseFields, "/semantic_model/0/datasets/0", "fields 'amount' and 'AMOUNT'"},
            {repeatedKey, "/semantic_model/0/datasets/0/primary_key", "more than once"},
            {unknownDataset, "/semantic_model/0/relationships/0", "dataset 'nowhere'"},
            {sameRelationship, "/semantic_model/0/relationships/1", "relationships named 'o_c'"},
            {caseMetrics, "/semantic_model/0/metrics/1", "'revenue' and 'REVENUE'"},
        };
        for (String[] c : cases) {
            List<OssieWarning> warnings = nameWarnings(c[0]);
            assertEquals(1, warnings.size(), warnings.toString());
            assertEquals(c[1], warnings.get(0).path(), warnings.toString());
            assertMentions(warnings.get(0).message(), c[2]);
        }
    }

    @Test
    void legacyKeysAndRelationshipsMayNameSourceColumns() throws Exception {
        String yaml = LEGACY_BASE
                .replaceFirst("primary_key: \\[id]", "primary_key: [order_id]")
                .replace("from_columns: [cid]", "from_columns: [customer_id]");
        assertEquals(List.of(), nameWarnings(yaml));
    }

    @Test
    void currentDocumentPathsPointIntoTheRootModel() {
        String yaml = BASE.replace("to: customers,", "to: nowhere,");
        assertMentions(rejected(yaml), "/relationships/0");
    }

    @Test
    void legacyShapedDocumentsWithAnUnlistedVersionUseTheLegacyRules() throws Exception {
        for (String version : List.of("\"0.1.2\"", "\"0.2.0\"")) {
            String legacy = LEGACY_BASE.replace("version: 0.1.0", "version: " + version);
            String sourceColumns = legacy.replaceFirst("primary_key: \\[id]", "primary_key: [order_id]")
                    .replace("from_columns: [cid]", "from_columns: [customer_id]");
            assertEquals(List.of(), nameWarnings(sourceColumns), version);
            String unknownDataset = legacy.replace("to: customers,", "to: nowhere,");
            List<OssieWarning> warnings = nameWarnings(unknownDataset);
            assertEquals(1, warnings.size(), version + " " + warnings);
            assertMentions(warnings.get(0).message(), "dataset 'nowhere'");
        }
    }

    @Test
    void namesAreFoldedAsTheEngineLooksThemUp() {
        // String.equalsIgnoreCase, which Dataset.findField uses, matches dotless and dotted i to i.
        String dotless = BASE.replace(
                "  - {name: amount, expression: {sql: \"amount\"}}",
                "  - {name: amount, expression: {sql: \"amount\"}}\n  - {name: \u0131d, expression: {sql: \"id\"}}");
        assertMentions(rejected(dotless), "fields 'id' and '\u0131d'");
        String dotted = BASE.replaceFirst("primary_key: \\[id]", "primary_key: [id, \u0130d]");
        assertMentions(rejected(dotted), "primary_key of dataset 'orders'", "more than once");
    }
}
