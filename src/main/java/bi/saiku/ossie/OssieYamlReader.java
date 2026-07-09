/*
 *   Copyright 2026 Spicule Ltd
 *   Apache License, Version 2.0.
 */
package bi.saiku.ossie;

import bi.saiku.ossie.model.OssieDocument;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.dataformat.yaml.YAMLFactory;
import java.io.IOException;
import java.io.InputStream;
import java.io.Reader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Set;

/**
 * Loads an {@link OssieDocument} from OSI-flavoured YAML or JSON.
 *
 * <p>YAML is a strict superset of JSON so the same reader accepts either. dbt Core 1.12's
 * {@code target/osi_document.json} feeds through this class verbatim.
 *
 * <p>{@link DeserializationFeature#FAIL_ON_UNKNOWN_PROPERTIES} is disabled: additive spec fields
 * that this library version doesn't yet model round-trip silently rather than failing the load.
 * That's the right default for a draft-spec ecosystem where consumers routinely lag emitters.
 *
 * <p>By default, the {@code version:} field is accepted as-is. Callers that need to reject
 * documents at unknown spec versions can opt in with {@link #setStrictVersion(boolean)} — the
 * reader then throws {@link UnsupportedOssieVersionException} on a mismatch. The set of
 * recognised versions is exposed via {@link #getSupportedVersions()} for surfacing in errors and
 * documentation.
 */
public final class OssieYamlReader {

    /**
     * Ossie / OSI spec versions this library understands. Widens as new drafts land — additive
     * changes bump the last suffix (e.g. {@code 0.2.0.dev0} → {@code 0.2.0.dev1}); breaking
     * changes require a new major version of ossie-core itself.
     *
     * <p>Included today:
     *
     * <ul>
     *   <li>{@code 0.1.0} — initial public draft
     *   <li>{@code 0.1.1} — the version dbt Core 1.12 emits at
     *       {@code target/osi_document.json}
     *   <li>{@code 0.2.0.dev0} — current apache/ossie draft head
     * </ul>
     */
    public static final Set<String> SUPPORTED_VERSIONS = Set.of("0.1.0", "0.1.1", "0.2.0.dev0");

    private final ObjectMapper yaml;
    private boolean strictVersion = false;

    public OssieYamlReader() {
        this.yaml = new ObjectMapper(new YAMLFactory());
        this.yaml.disable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES);
    }

    /**
     * When {@code true}, {@link #read} throws {@link UnsupportedOssieVersionException} if the
     * document's {@code version} field is not in {@link #SUPPORTED_VERSIONS}. Default {@code false}
     * — permissive mode for tools that want to attempt a best-effort parse against unfamiliar spec
     * versions (Jackson's {@code ignoreUnknown} handles additive changes gracefully).
     *
     * @return {@code this} for fluent chaining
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
            return checkVersion(yaml.readValue(in, OssieDocument.class));
        }
    }

    public OssieDocument read(InputStream stream) throws IOException {
        return checkVersion(yaml.readValue(stream, OssieDocument.class));
    }

    public OssieDocument read(Reader reader) throws IOException {
        return checkVersion(yaml.readValue(reader, OssieDocument.class));
    }

    public OssieDocument readString(String yamlText) throws IOException {
        return checkVersion(yaml.readValue(yamlText, OssieDocument.class));
    }

    private OssieDocument checkVersion(OssieDocument doc) {
        if (!strictVersion) return doc;
        String version = doc.getVersion();
        if (version == null || !SUPPORTED_VERSIONS.contains(version)) {
            throw new UnsupportedOssieVersionException(version, SUPPORTED_VERSIONS);
        }
        return doc;
    }
}
