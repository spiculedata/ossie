/*
 *   Copyright 2026 Spicule Ltd
 *   Apache License, Version 2.0.
 */
package bi.saiku.ossie;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import bi.saiku.ossie.model.OssieDocument;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.dataformat.yaml.YAMLFactory;
import com.networknt.schema.JsonSchema;
import com.networknt.schema.JsonSchemaFactory;
import com.networknt.schema.SpecVersion;
import com.networknt.schema.ValidationMessage;
import java.io.IOException;
import java.io.InputStream;
import java.net.URISyntaxException;
import java.net.URL;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Set;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;

/**
 * Runs every vendored upstream semantic-model document (see {@code
 * src/test/resources/upstream/README.md} for the pinned commit) through the reader and writer.
 *
 * <p>For each document: it reads without warnings, writing it again produces exactly the input
 * tree (lossless round trip), and the output validates against upstream's {@code
 * ossie-schema.json}. Categories: {@code examples} (8 documents) and {@code compliance/portability}
 * (15 fixtures).
 */
class UpstreamFixturesTest {

    private static final ObjectMapper YAML = new ObjectMapper(new YAMLFactory());
    private static JsonSchema schema;

    static Stream<Path> examples() throws IOException, URISyntaxException {
        return documents("upstream/examples");
    }

    static Stream<Path> portability() throws IOException, URISyntaxException {
        return documents("upstream/compliance/portability");
    }

    private static Stream<Path> documents(String dir) throws IOException, URISyntaxException {
        URL url = UpstreamFixturesTest.class.getClassLoader().getResource(dir);
        Path root = Path.of(url.toURI());
        try (Stream<Path> files = Files.walk(root)) {
            return files
                    .filter(p -> p.toString().endsWith(".yaml") || p.toString().endsWith(".json"))
                    .sorted()
                    .toList()
                    .stream();
        }
    }

    private static synchronized JsonSchema schema() throws IOException {
        if (schema == null) {
            try (InputStream in = UpstreamFixturesTest.class
                    .getClassLoader()
                    .getResourceAsStream("upstream/core-spec/ossie-schema.json")) {
                schema = JsonSchemaFactory.getInstance(SpecVersion.VersionFlag.V202012)
                        .getSchema(in);
            }
        }
        return schema;
    }

    @Test
    void vendoredCategoriesHaveTheExpectedSize() throws Exception {
        assertEquals(8, examples().count());
        assertEquals(15, portability().count());
    }

    @ParameterizedTest(name = "examples/{0}")
    @MethodSource("examples")
    void exampleRoundTripsLosslesslyAndValidates(Path doc) throws Exception {
        assertRoundTripsAndValidates(doc);
    }

    @ParameterizedTest(name = "portability/{0}")
    @MethodSource("portability")
    void portabilityFixtureRoundTripsLosslesslyAndValidates(Path doc) throws Exception {
        assertRoundTripsAndValidates(doc);
    }

    private static void assertRoundTripsAndValidates(Path path) throws Exception {
        JsonNode input = YAML.readTree(path.toFile());
        OssieDocument doc = new OssieYamlReader().read(path);
        assertEquals(List.of(), doc.getReadWarnings(), "read warnings");

        String written = new OssieYamlWriter().writeAsString(doc);
        JsonNode output = YAML.readTree(written);
        assertEquals(input, output, "round trip changed the document:\n" + written);

        Set<ValidationMessage> errors = schema().validate(output);
        assertTrue(errors.isEmpty(), "schema errors: " + errors + "\n" + written);
    }
}
