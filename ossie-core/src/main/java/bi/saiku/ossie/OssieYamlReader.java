/*
 *   Copyright 2026 Spicule Ltd
 *   Apache License, Version 2.0.
 */
package bi.saiku.ossie;

import bi.saiku.ossie.model.OssieDocument;
import com.fasterxml.jackson.core.JsonLocation;
import com.fasterxml.jackson.core.JsonParseException;
import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.core.StreamReadFeature;
import com.fasterxml.jackson.databind.DeserializationContext;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonDeserializer;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.cfg.CoercionAction;
import com.fasterxml.jackson.databind.cfg.CoercionInputShape;
import com.fasterxml.jackson.databind.deser.DeserializationProblemHandler;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.fasterxml.jackson.dataformat.yaml.JacksonYAMLParseException;
import com.fasterxml.jackson.dataformat.yaml.YAMLFactory;
import java.io.IOException;
import java.io.InputStream;
import java.io.Reader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.yaml.snakeyaml.LoaderOptions;
import org.yaml.snakeyaml.error.YAMLException;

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
 * <p><b>Version.</b> A document without {@code version} is read as the version its shape implies
 * (a {@code semantic_model} wrapper, or an embedded ontology block with no flat model, reads as
 * legacy): {@code 0.2.0.dev0} for the legacy shape, {@link
 * OssieVersions#CURRENT} for the current one. The document then reports that version and carries a
 * {@code VERSION_ASSUMED} warning, so a current-shape document is never evaluated with legacy
 * semantics.
 *
 * <p>By default, the {@code version:} field is accepted as-is. Callers that need to reject documents
 * at unknown spec versions can opt in with {@link #setStrictVersion(boolean)} — the reader then
 * throws {@link UnsupportedOssieVersionException} on a mismatch.
 *
 * <p><b>Rejected documents.</b> Reading throws {@link IOException} for a repeated YAML key, a
 * document over {@link #MAX_DOCUMENT_CODE_POINTS}, a relationship whose {@code from_columns} and
 * {@code to_columns} differ in length, and two datasets of one model whose names differ only in
 * case: each of these has no single meaning. A {@code 0.3.0.dev0} document is also rejected when it
 * breaks a name or reference rule of the specification: a field and a dataset metric of one name,
 * names that differ only in case, a key or relationship naming something that is not a field, a
 * relationship to an undeclared dataset, two relationships of one name. A legacy document gets an
 * {@link OssieDocumentChecks#INVALID_MODEL} warning for each instead, as earlier releases read it.
 * See {@link OssieDocumentChecks}.
 */
public final class OssieYamlReader {

    /**
     * Ossie spec versions this library understands: {@code 0.1.0}, {@code 0.1.1} (what dbt Core
     * 1.12 emits), {@code 0.2.0.dev0} (abandoned upstream development label) and {@code
     * 0.3.0.dev0} (upstream's current, unreleased development version). See {@link OssieVersions}.
     */
    public static final Set<String> SUPPORTED_VERSIONS = OssieVersions.SUPPORTED;

    /**
     * Largest document the reader accepts, in Unicode code points (32 Mi, about 32 MB of ASCII).
     * SnakeYAML's own default of 3 Mi rejects large but legitimate models; a limit stays so a
     * runaway input fails fast instead of exhausting memory.
     */
    public static final int MAX_DOCUMENT_CODE_POINTS = 32 * 1024 * 1024;

    private final ObjectMapper yaml;
    private boolean strictVersion = false;

    public OssieYamlReader() {
        this.yaml = new ObjectMapper(yamlFactory());
        this.yaml.disable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES);
        this.yaml.enable(DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS);
        // A key with nothing after it ("relationships:") is an empty string in the tree; where the
        // model holds a list, map or object it means the key was left out.
        this.yaml.coercionConfigDefaults().setCoercion(CoercionInputShape.EmptyString, CoercionAction.AsNull);
    }

    /**
     * YAML parsing as the reader needs it: a repeated key is an error (the last value would
     * otherwise win silently) and the size limit is {@link #MAX_DOCUMENT_CODE_POINTS}.
     */
    private static YAMLFactory yamlFactory() {
        LoaderOptions options = new LoaderOptions();
        options.setCodePointLimit(MAX_DOCUMENT_CODE_POINTS);
        return YAMLFactory.builder()
                .loaderOptions(options)
                .enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION)
                .build();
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
            return readTree(() -> yaml.readTree(in));
        }
    }

    public OssieDocument read(InputStream stream) throws IOException {
        return readTree(() -> yaml.readTree(stream));
    }

    public OssieDocument read(Reader reader) throws IOException {
        return readTree(() -> yaml.readTree(reader));
    }

    public OssieDocument readString(String yamlText) throws IOException {
        return readTree(() -> yaml.readTree(yamlText));
    }

    private interface TreeSource {
        JsonNode read() throws IOException;
    }

    private OssieDocument readTree(TreeSource source) throws IOException {
        OssieDocument doc = bind(parse(source));
        List<OssieWarning> problems = OssieDocumentChecks.check(doc);
        if (!problems.isEmpty()) {
            List<OssieWarning> warnings = new ArrayList<>(doc.getReadWarnings());
            warnings.addAll(problems);
            doc.setReadWarnings(warnings);
        }
        return doc;
    }

    private static final Pattern DUPLICATE_FIELD = Pattern.compile("Duplicate field '(.*)'");

    /** Parses the YAML, naming a repeated key or the reader's size limit when the input has one. */
    private static JsonNode parse(TreeSource source) throws IOException {
        try {
            return source.read();
        } catch (JsonParseException e) {
            Matcher m = DUPLICATE_FIELD.matcher(String.valueOf(e.getOriginalMessage()));
            if (m.matches()) {
                JsonLocation at = e.getLocation();
                String where = at == null ? "" : " at line " + at.getLineNr() + ", column " + at.getColumnNr();
                throw new IOException(
                        "Ossie document repeats key '" + m.group(1) + "'" + where
                                + "; a repeated key would silently replace the earlier value",
                        e);
            }
            throw sizeLimitError(e);
        }
    }

    /** The size-limit error when {@code e} reports SnakeYAML's code-point limit, else {@code e}. */
    private static JsonParseException sizeLimitError(JsonParseException e) throws IOException {
        if (e instanceof JacksonYAMLParseException) {
            if (e.getCause() instanceof YAMLException cause
                    && String.valueOf(cause.getMessage()).contains("exceeds the limit")) {
                throw new IOException(
                        "Ossie document is larger than the reader's limit of " + MAX_DOCUMENT_CODE_POINTS
                                + " code points (OssieYamlReader.MAX_DOCUMENT_CODE_POINTS)",
                        e);
            }
        }
        return e;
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
        if (version == null) {
            assumeVersion(doc, legacyShape, warnings);
        }
        doc.setReadWarnings(warnings);
        doc.setReadInLegacyShape(legacyShape);
        return doc;
    }

    /**
     * A document without the required {@code version} is read as the version its shape implies
     * : {@link OssieVersions#CURRENT} for the current
     * shape, so its expressions are never evaluated with the legacy semantics, and the default legacy
     * version for the legacy shape. Strict mode rejects such a document before it gets here.
     */
    private static void assumeVersion(OssieDocument doc, boolean legacyShape, List<OssieWarning> warnings) {
        String assumed = OssieShapeMigrator.assumedVersion(legacyShape);
        doc.setVersion(assumed);
        warnings.add(
                0,
                new OssieWarning(
                        "VERSION_ASSUMED",
                        "/version",
                        "document declares no version, which the specification requires; it has the "
                                + (legacyShape ? "legacy" : "current") + " shape, so it is read as " + assumed
                                + ". Add 'version: " + assumed + "' to the document."));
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
            // For an object or list value the parser has already entered it; the property belongs
            // to the enclosing context, whose pointer ends with the property name.
            com.fasterxml.jackson.core.JsonStreamContext holder =
                    p.currentToken() != null && p.currentToken().isStructStart()
                            ? p.getParsingContext().getParent()
                            : p.getParsingContext();
            String path =
                    holder == null ? "/" + propertyName : holder.pathAsPointer().toString();
            if (flatRoot && path.startsWith(FLAT_MODEL_PREFIX)) {
                path = path.substring(FLAT_MODEL_PREFIX.length());
            }
            warnings.add(new OssieWarning(
                    "UNKNOWN_PROPERTY", path, "property is not part of the Ossie model and is not kept"));
            p.skipChildren();
            return true;
        }
    }
}
