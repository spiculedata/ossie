/*
 *   Copyright 2026 Spicule Ltd
 *   Apache License, Version 2.0.
 */
package bi.saiku.ossie;

import bi.saiku.ossie.model.OssieDocument;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.fasterxml.jackson.dataformat.yaml.YAMLFactory;
import com.fasterxml.jackson.dataformat.yaml.YAMLGenerator;
import java.io.IOException;
import java.io.OutputStream;
import java.io.Writer;
import java.util.List;

/**
 * Writes an {@link OssieDocument} as Ossie YAML.
 *
 * <p><b>Which shape is written.</b> By default the shape of the document's own {@link
 * OssieDocument#getVersion() version}: a legacy version ({@code 0.1.0}, {@code 0.1.1}, {@code
 * 0.2.0.dev0}) writes the {@code semantic_model} wrapper with {@code custom_extensions} (string
 * {@code data}) and {@code expression.dialects}; {@code 0.3.0.dev0} (and any later version) writes
 * one model at the root with {@code nonportable_extensions} (object {@code data}), {@code
 * expression.sql} and {@code expression.nonportable_dialects}. A document read and written again
 * therefore keeps its shape, and a newly constructed document still writes the legacy shape until
 * its version is set to {@link OssieVersions#CURRENT}.
 *
 * <p>{@link #write(OssieDocument, String)} converts to another version's shape and reports what
 * could not be carried over. Writing {@code 0.3.0.dev0} fails with {@link OssieWriteException} for
 * a document with more than one model or with embedded ontology blocks, rather than dropping them.
 */
public final class OssieYamlWriter {

    private final ObjectMapper yaml;

    public OssieYamlWriter() {
        YAMLFactory factory = new YAMLFactory()
                .disable(YAMLGenerator.Feature.WRITE_DOC_START_MARKER)
                .disable(YAMLGenerator.Feature.SPLIT_LINES)
                .enable(YAMLGenerator.Feature.MINIMIZE_QUOTES);
        this.yaml = new ObjectMapper(factory);
        this.yaml.enable(SerializationFeature.INDENT_OUTPUT);
        this.yaml.enable(com.fasterxml.jackson.databind.DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS);
    }

    /** The text written and what could not be represented in the target shape. */
    public record Result(String yaml, String targetVersion, List<OssieWarning> warnings) {}

    /** Write in the shape of the document's own version. */
    public String writeAsString(OssieDocument doc) throws IOException {
        return write(doc, doc.getVersion()).yaml();
    }

    /**
     * Write in the shape of {@code targetVersion}, declaring that version. A null target writes the
     * legacy shape with no {@code version} key.
     *
     * @throws OssieWriteException when the document cannot be represented in that shape
     */
    public Result write(OssieDocument doc, String targetVersion) throws IOException {
        OssieShapeMigrator.Result shaped = shape(doc, targetVersion);
        return new Result(yaml.writeValueAsString(shaped.tree()), targetVersion, shaped.warnings());
    }

    /** Write in the shape of the document's own version. Closes {@code out}, as Jackson does. */
    public void write(OssieDocument doc, OutputStream out) throws IOException {
        yaml.writeValue(out, shape(doc, doc.getVersion()).tree());
    }

    /** Write in the shape of the document's own version. Closes {@code out}, as Jackson does. */
    public void write(OssieDocument doc, Writer out) throws IOException {
        yaml.writeValue(out, shape(doc, doc.getVersion()).tree());
    }

    private OssieShapeMigrator.Result shape(OssieDocument doc, String targetVersion) {
        ObjectNode canonical = yaml.valueToTree(doc);
        boolean listed = targetVersion == null || OssieVersions.SUPPORTED.contains(targetVersion);
        boolean legacyShape = listed
                ? targetVersion == null || OssieVersions.isLegacy(targetVersion)
                : !Boolean.FALSE.equals(doc.getReadInLegacyShape());
        return OssieShapeMigrator.fromCanonical(canonical, targetVersion, legacyShape);
    }
}
