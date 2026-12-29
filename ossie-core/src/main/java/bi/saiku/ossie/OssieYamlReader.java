/*
 *   Copyright 2026 Spicule Ltd
 *   Apache License, Version 2.0.
 */
package bi.saiku.ossie;

import bi.saiku.ossie.model.OssieDocument;
import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.databind.DeserializationContext;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonDeserializer;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.deser.DeserializationProblemHandler;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.fasterxml.jackson.dataformat.yaml.YAMLFactory;
import java.io.IOException;
import java.io.InputStream;
import java.io.Reader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;

/**
 * Loads an {@link OssieDocument} from Ossie YAML or JSON.
 *
 * <p>YAML is a strict superset of JSON so the same reader accepts either. dbt Core 1.12's {@code
 * target/osi_document.json} feeds through this class verbatim.
 *
 * <p><b>Shapes.</b> Both the current {@code 0.3.0.dev0} shape (one model at the root, {@code
 * nonportable_extensions}, {@code expression.sql} / {@code nonportable_dialects}) and the legacy
 * shape of {@code 0.1.0}, {@code 0.1.1} and {@code 0.2.0.dev0} ({@code semantic_model} array,
 * {@code custom_extensions} with string {@code data}, {@code expression.dialects}) are read into the
 * same model. The legacy names are mapped to the current ones; an {@code OSSIE_SQL_2026} dialect
 * entry in a legacy document moves into {@code sql}. Other dialect entries, including {@code
 * ANSI_SQL}, stay opaque non-portable entries. Every such change, every property the model has no
 * place for, and every payload that could not be mapped is recorded in {@link
 * OssieDocument#getReadWarnings()} — nothing is dropped silently.
 *
 * <p><b>Version.</b> A document without {@code version} is read in the shape it has: a {@code
 * semantic_model} array or an embedded ontology block as legacy, a flat root as {@link
 * OssieVersions#CURRENT} with a {@code VERSION_ASSUMED} warning (and the document then reports that
 * version), so a current-shape document is never evaluated with legacy semantics.
 *
 * <p>By default, the {@code version:} field is accepted as-is. Callers that need to reject documents
 * at unknown spec versions can opt in with {@link #setStrictVersion(boolean)} — the reader then
 * throws {@link UnsupportedOssieVersionException} on a mismatch.
 */
public final class OssieYamlReader {

    /**
     * Ossie spec versions this library understands: {@code 0.1.0}, {@code 0.1.1} (what dbt Core
     * 1.12 emits), {@code 0.2.0.dev0} (abandoned upstream development label) and {@code
     * 0.3.0.dev0} (upstream's current, unreleased development version). See {@link OssieVersions}.
     */
    public static final Set<String> SUPPORTED_VERSIONS = OssieVersions.SUPPORTED;

    private final ObjectMapper yaml;
    private boolean strictVersion = false;

    public OssieYamlReader() {
        this.yaml = new ObjectMapper(new YAMLFactory());
        this.yaml.disable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES);
        this.yaml.enable(DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS);
    }

    /**
     * When true, documents whose {@code version} is missing or not in {@link #SUPPORTED_VERSIONS}
     * are rejected with {@link UnsupportedOssieVersionException}.
     */
    public OssieYamlReader setStrictVersion(boolean strict) {
        this.strictVersion = strict;
        return this;
    }

    /** Returns the versions this reader recognises. Equivalent to {@link #SUPPORTED_VERSIONS}. */
    public Set<String> getSupportedVersions() {
        return SUPPORTED_VERSIONS;
    }

    public OssieDocument read(Path yamlPath) throws IOException {
        try (InputStream in = Files.newInputStream(yamlPath)) {
            return bind(yaml.readTree(in));
        }
    }

    public OssieDocument read(InputStream stream) throws IOException {
        return bind(yaml.readTree(stream));
    }

    public OssieDocument read(Reader reader) throws IOException {
        return bind(yaml.readTree(reader));
    }

    public OssieDocument readString(String yamlText) throws IOException {
        return bind(yaml.readTree(yamlText));
    }

    private OssieDocument bind(JsonNode tree) throws IOException {
        if (tree == null || tree.isMissingNode() || tree.isNull()) {
            throw new IOException("empty Ossie document");
        }
        if (!tree.isObject()) {
            throw new IOException("an Ossie document must be a mapping at its root, got " + tree.getNodeType());
        }
        String version = tree.hasNonNull("version") ? tree.get("version").asText() : null;
        checkVersion(version);
        OssieShapeMigrator.Result migrated = OssieShapeMigrator.toCanonical(tree);
        List<OssieWarning> warnings = new ArrayList<>(migrated.warnings());
        OssieDocument doc;
        try (JsonParser parser = yaml.treeAsTokens(migrated.tree())) {
            doc = yaml.readerFor(OssieDocument.class)
                    .withHandler(new UnknownPropertyCollector(warnings, migrated.flatRoot()))
                    .readValue(parser);
        }
        boolean legacyShape = OssieShapeMigrator.readsAsLegacy(version, (ObjectNode) tree);
        if (version == null && !legacyShape) {
            assumeCurrentVersion(doc, warnings);
        }
        doc.setReadWarnings(warnings);
        doc.setReadInLegacyShape(legacyShape);
        return doc;
    }

    /**
     * A document in the current (flat) shape that omits the required {@code version} is read as
     * {@link OssieVersions#CURRENT}, never as the legacy default: its expressions are written for
     * the current semantics, and evaluating them with the legacy ones gives different results.
     * Strict mode rejects such a document before it gets here.
     */
    private static void assumeCurrentVersion(OssieDocument doc, List<OssieWarning> warnings) {
        doc.setVersion(OssieVersions.CURRENT);
        warnings.add(new OssieWarning(
                "VERSION_ASSUMED",
                "/version",
                "document declares no version, which the specification requires; it has the current shape,"
                        + " so it is read as " + OssieVersions.CURRENT + ". Add 'version: "
                        + OssieVersions.CURRENT + "' to the document."));
    }

    private void checkVersion(String version) {
        if (!strictVersion) return;
        if (version == null || !SUPPORTED_VERSIONS.contains(version)) {
            throw new UnsupportedOssieVersionException(version, SUPPORTED_VERSIONS);
        }
    }

    /** Records each property the model has no place for, instead of dropping it silently. */
    private static final class UnknownPropertyCollector extends DeserializationProblemHandler {
        private static final String FLAT_MODEL_PREFIX = "/semantic_model/0";
        private final List<OssieWarning> warnings;
        private final boolean flatRoot;

        UnknownPropertyCollector(List<OssieWarning> warnings, boolean flatRoot) {
            this.warnings = warnings;
            this.flatRoot = flatRoot;
        }

        @Override
        public boolean handleUnknownProperty(
                DeserializationContext ctxt,
                JsonParser p,
                JsonDeserializer<?> deserializer,
                Object beanOrClass,
                String propertyName)
                throws IOException {
            String parent = p.getParsingContext().getParent() == null
                    ? ""
                    : p.getParsingContext().getParent().pathAsPointer().toString();
            if (flatRoot && parent.startsWith(FLAT_MODEL_PREFIX)) {
                parent = parent.substring(FLAT_MODEL_PREFIX.length());
            }
            warnings.add(new OssieWarning(
                    "UNKNOWN_PROPERTY",
                    parent + "/" + propertyName,
                    "property is not part of the Ossie model and is not kept"));
            p.skipChildren();
            return true;
        }
    }
}
