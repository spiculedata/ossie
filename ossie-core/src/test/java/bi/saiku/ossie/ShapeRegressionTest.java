/*
 *   Copyright 2026 Spicule Ltd
 *   Apache License, Version 2.0.
 */
package bi.saiku.ossie;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import bi.saiku.ossie.model.CustomExtension;
import bi.saiku.ossie.model.DialectExpression;
import bi.saiku.ossie.model.Expression;
import bi.saiku.ossie.model.OssieDocument;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.dataformat.yaml.YAMLFactory;
import java.io.IOException;
import java.util.List;
import org.junit.jupiter.api.Test;

/** Inputs that once lost data or changed shape silently on a read/write round trip. */
class ShapeRegressionTest {

    private static final ObjectMapper YAML = new ObjectMapper(new YAMLFactory())
            .enable(com.fasterxml.jackson.databind.DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS);

    private static String legacyMetric(String version, String dialects) {
        return "version: " + version + "\n"
                + "semantic_model:\n"
                + "- name: m\n"
                + "  datasets:\n"
                + "  - name: t\n"
                + "    source: t\n"
                + "  metrics:\n"
                + "  - name: a\n"
                + "    expression:\n"
                + "      dialects:\n"
                + dialects;
    }

    private static final String ANSI_THEN_OSSIE =
            """
                  - dialect: ANSI_SQL
                    expression: SUM(X)
                  - dialect: ossie_sql_2026
                    expression: SUM(t.x)
            """;

    private static final String ANSI_ONLY =
            """
                  - dialect: ANSI_SQL
                    expression: SUM(X)
            """;

    private static List<String> codes(List<OssieWarning> warnings) {
        return warnings.stream().map(OssieWarning::code).toList();
    }

    private static void assertRoundTripsUnchanged(String yaml) throws IOException {
        OssieDocument doc = new OssieYamlReader().readString(yaml);
        assertEquals(YAML.readTree(yaml), YAML.readTree(new OssieYamlWriter().writeAsString(doc)));
    }

    @Test
    void oneOneDocumentsWithBothDialectEntriesRoundTripUnchanged() throws Exception {
        String yaml = legacyMetric("0.1.1", ANSI_THEN_OSSIE);
        OssieDocument doc = new OssieYamlReader().readString(yaml);

        // 0.1.x never defined a portable form, so nothing is promoted.
        assertEquals(null, doc.getModel().getMetrics().get(0).getExpression().getSql());
        assertRoundTripsUnchanged(yaml);
    }

    @Test
    void twoZeroDocumentsKeepEntryOrderSpellingAndDialectList() throws Exception {
        String yaml = legacyMetric("0.2.0.dev0", ANSI_THEN_OSSIE);
        OssieDocument doc = new OssieYamlReader().readString(yaml);
        Expression expr = doc.getModel().getMetrics().get(0).getExpression();

        assertEquals("SUM(t.x)", expr.getSql());
        assertEquals(2, expr.getDialects().size(), "legacy callers of getDialects() still see both entries");
        assertRoundTripsUnchanged(yaml);
    }

    @Test
    void theFirstOssieSqlEntryIsPromoted() throws Exception {
        String yaml = legacyMetric(
                "0.2.0.dev0",
                """
                      - dialect: OSSIE_SQL_2026
                        expression: FIRST
                      - dialect: OSSIE_SQL_2026
                        expression: SECOND
                """);
        OssieDocument doc = new OssieYamlReader().readString(yaml);

        assertEquals("FIRST", doc.getModel().getMetrics().get(0).getExpression().getSql());
        assertTrue(codes(doc.getReadWarnings()).contains("OSSIE_SQL_ENTRY_CONFLICT"));
        assertRoundTripsUnchanged(yaml);
    }

    @Test
    void portableSqlIsNotDroppedWhenALegacyTargetAlreadyHasADifferentAnsiEntry() throws Exception {
        OssieDocument doc = new OssieYamlReader().readString(legacyMetric("0.1.1", ANSI_ONLY));
        Expression expr = doc.getModel().getMetrics().get(0).getExpression();
        expr.setSql("SUM(t.portable)");

        OssieYamlWriter.Result r = new OssieYamlWriter().write(doc, OssieVersions.V0_1_1);
        JsonNode dialects = YAML.readTree(r.yaml()).at("/semantic_model/0/metrics/0/expression/dialects");

        assertEquals(
                DialectExpression.OSSIE_SQL_2026, dialects.get(0).get("dialect").asText());
        assertEquals("SUM(t.portable)", dialects.get(0).get("expression").asText());
        assertEquals("SUM(X)", dialects.get(1).get("expression").asText());
        assertEquals(List.of("PORTABLE_SQL_AS_OSSIE_ENTRY"), codes(r.warnings()));
    }

    @Test
    void aVersionlessWrapperDocumentIsReadAsLegacy() throws Exception {
        String yaml = legacyMetric("0.2.0.dev0", ANSI_THEN_OSSIE).replace("version: 0.2.0.dev0\n", "");
        OssieDocument doc = new OssieYamlReader().readString(yaml);

        // No LEGACY_KEY warnings for a legacy-shaped file. It is read as the default legacy version,
        // 0.2.0.dev0 (the version it reports and is written with), so its OSSIE_SQL_2026 entry is
        // the portable form, as in any 0.2.0.dev0 document.
        assertEquals(List.of("VERSION_ASSUMED", "OSSIE_SQL_ENTRY_PROMOTED"), codes(doc.getReadWarnings()));
        assertEquals(OssieVersions.V0_2_0_DEV0, doc.getVersion());
        assertEquals(
                "SUM(t.x)", doc.getModel().getMetrics().get(0).getExpression().getSql());
        // Written with the assumed version; the model itself comes back untouched.
        JsonNode written = YAML.readTree(new OssieYamlWriter().writeAsString(doc));
        assertEquals(YAML.readTree(yaml).get("semantic_model"), written.get("semantic_model"));
    }

    @Test
    void unlistedVersionsKeepTheShapeTheyWereReadIn() throws Exception {
        assertRoundTripsUnchanged(legacyMetric("0.1.2", ANSI_THEN_OSSIE));
        String twoModels =
                "version: 0.2.0.dev1\nsemantic_model:\n- name: a\n  datasets: []\n- name: b\n  datasets: []\n";
        assertRoundTripsUnchanged(twoModels);
        String flat = "version: 0.4.0.dev0\nname: m\ndatasets:\n- name: t\n  source: t\n";
        assertRoundTripsUnchanged(flat);
    }

    @Test
    void malformedContainersAreReportedNotSilentlyDropped() throws Exception {
        String yaml =
                """
                version: 0.2.0.dev0
                semantic_model:
                - name: m
                  custom_extensions: {vendor_name: X, data: '{}'}
                  datasets:
                  - name: t
                    source: t
                  metrics:
                  - name: a
                    expression:
                      dialects: {dialect: ANSI_SQL, expression: a}
                """;
        OssieDocument doc = new OssieYamlReader().readString(yaml);

        assertEquals(
                List.of("/semantic_model/0/custom_extensions", "/semantic_model/0/metrics/0/expression/dialects"),
                doc.getReadWarnings().stream()
                        .filter(w -> w.code().equals("INVALID_CONTAINER"))
                        .map(OssieWarning::path)
                        .toList());
    }

    @Test
    void aiContextValuesThatAreNotStringsFailTheRead() {
        for (String bad : List.of("{instructions: {a: 1}}", "{synonyms: revenue}", "{examples: [{q: x}]}")) {
            String yaml = "version: 0.3.0.dev0\nname: m\nai_context: " + bad + "\ndatasets: []\n";
            assertThrows(IOException.class, () -> new OssieYamlReader().readString(yaml), bad);
        }
    }

    @Test
    void theInternalLegacyStringPropertyCannotBeInjected() throws Exception {
        String yaml =
                """
                version: 0.3.0.dev0
                name: m
                datasets: []
                nonportable_extensions:
                - vendor_name: X
                  data: {a: 1}
                  x-ossie-legacy-data-string: evil
                """;
        OssieDocument doc = new OssieYamlReader().readString(yaml);
        CustomExtension ext = doc.getModel().getCustomExtensions().get(0);

        assertEquals("{\"a\":1}", ext.getData());
        assertTrue(codes(doc.getReadWarnings()).contains("RESERVED_PROPERTY_DROPPED"));
        assertFalse(new OssieYamlWriter()
                .write(doc, OssieVersions.V0_2_0_DEV0)
                .yaml()
                .contains("evil"));
    }

    @Test
    void unsupportedSourceKindsWarnOnRead() throws Exception {
        String yaml = "version: 0.3.0.dev0\nname: m\ndatasets:\n- name: t\n  source: {kind: query, sql: select 1}\n";
        OssieDocument doc = new OssieYamlReader().readString(yaml);

        assertEquals(List.of("UNSUPPORTED_SOURCE_KIND"), codes(doc.getReadWarnings()));
    }

    @Test
    void decimalsInExtensionDataKeepTheirPrecision() throws Exception {
        String yaml = legacyMetric("0.2.0.dev0", "      - dialect: ANSI_SQL\n        expression: a\n")
                .replace(
                        "  metrics:",
                        "  custom_extensions:\n  - vendor_name: X\n    data: '{\"x\": 1.10, \"y\": 0.1234567890123456789}'\n  metrics:");
        OssieDocument doc = new OssieYamlReader().readString(yaml);

        String current =
                new OssieYamlWriter().write(doc, OssieVersions.V0_3_0_DEV0).yaml();
        JsonNode data = YAML.readTree(current).at("/nonportable_extensions/0/data");
        assertEquals("0.1234567890123456789", data.get("y").asText());
    }
}
