/*
 *   Copyright 2026 Spicule Ltd
 *   Apache License, Version 2.0.
 */
package bi.saiku.ossie;

import java.util.Set;

/**
 * Apache Ossie specification versions this library knows about, and which document shape each one
 * uses.
 *
 * <ul>
 *   <li><b>Legacy shape</b> ({@code 0.1.0}, {@code 0.1.1}, {@code 0.2.0.dev0}): models live in a
 *       {@code semantic_model} array, vendor payloads in {@code custom_extensions} with {@code data}
 *       as a JSON string, and expressions in {@code expression.dialects}.
 *   <li><b>Current shape</b> ({@code 0.3.0.dev0}): one model at the document root, vendor payloads
 *       in {@code nonportable_extensions} with {@code data} as an object, and the portable
 *       expression in {@code expression.sql} with opaque variants in {@code
 *       expression.nonportable_dialects}.
 * </ul>
 *
 * <p>{@code 0.3.0.dev0} is upstream's unreleased, mutable development version. Upstream abandoned
 * {@code 0.2.0.dev0}; there will be no {@code 0.2.0} release.
 */
public final class OssieVersions {

    public static final String V0_1_0 = "0.1.0";
    public static final String V0_1_1 = "0.1.1";
    public static final String V0_2_0_DEV0 = "0.2.0.dev0";
    public static final String V0_3_0_DEV0 = "0.3.0.dev0";

    /** The newest version this library reads and writes. */
    public static final String CURRENT = V0_3_0_DEV0;

    /** Versions that use the legacy {@code semantic_model} wrapper shape. */
    public static final Set<String> LEGACY = Set.of(V0_1_0, V0_1_1, V0_2_0_DEV0);

    /** Every version the reader recognises. */
    public static final Set<String> SUPPORTED = Set.of(V0_1_0, V0_1_1, V0_2_0_DEV0, V0_3_0_DEV0);

    private OssieVersions() {}

    /** True when {@code version} names a version that uses the legacy wrapper shape. */
    public static boolean isLegacy(String version) {
        return version != null && LEGACY.contains(version);
    }

    /**
     * True when a document declaring {@code version} resolves keys, relationships and metric
     * expressions against dataset fields (upstream #486), rather than leaving it unspecified as the
     * legacy versions did. Unknown non-legacy versions are treated as current.
     */
    public static boolean usesFieldNameResolution(String version) {
        return version != null && !isLegacy(version);
    }
}
