/*
 *   Copyright 2026 Spicule Ltd
 *   Apache License, Version 2.0.
 */
package bi.saiku.ossie;

import java.util.Set;
import java.util.TreeSet;

/**
 * Thrown by {@link OssieYamlReader} when {@code setStrictVersion(true)} is enabled and the parsed
 * document's {@code version:} field is not in {@link OssieYamlReader#SUPPORTED_VERSIONS}.
 *
 * <p>Runtime exception because callers using strict-version-check are opting in to fail-fast
 * behaviour on version drift, not routine error handling. Extends {@link RuntimeException} so
 * existing method signatures ({@code read(...) throws IOException}) don't need widening.
 *
 * <p>The message names the offending version and lists the supported set so operators can decide
 * whether to widen this library's version constant or downgrade the document's version.
 */
public class UnsupportedOssieVersionException extends RuntimeException {

    private static final long serialVersionUID = 1L;

    private final String observedVersion;
    private final Set<String> supportedVersions;

    public UnsupportedOssieVersionException(String observed, Set<String> supported) {
        super(buildMessage(observed, supported));
        this.observedVersion = observed;
        this.supportedVersions = supported == null ? Set.of() : Set.copyOf(supported);
    }

    /** @return the version string carried by the document (may be {@code null} if none declared) */
    public String getObservedVersion() {
        return observedVersion;
    }

    /** @return the set of versions the reader was configured to accept */
    public Set<String> getSupportedVersions() {
        return supportedVersions;
    }

    private static String buildMessage(String observed, Set<String> supported) {
        String obs = observed == null ? "(no version declared)" : "'" + observed + "'";
        Set<String> sortedSupported = supported == null ? Set.of() : new TreeSet<>(supported);
        return "Ossie document declares version " + obs
                + " which is not in the reader's supported set: " + sortedSupported
                + ". Enable permissive mode by leaving OssieYamlReader.setStrictVersion(false) — "
                + "the default — or bump this library to a release that lists the observed version.";
    }
}
