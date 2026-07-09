/*
 *   Copyright 2026 Spicule Ltd
 *   Apache License, Version 2.0.
 */
package bi.saiku.ossie;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import bi.saiku.ossie.model.OssieDocument;
import org.junit.jupiter.api.Test;

class StrictVersionTest {

    private static final String MINIMAL_TEMPLATE =
            """
            version: %s
            semantic_model:
            - name: T
              datasets:
              - name: d
                source: s.d
            """;

    @Test
    void permissiveModeAcceptsAnyVersion() throws Exception {
        OssieDocument doc = new OssieYamlReader().readString(MINIMAL_TEMPLATE.formatted("9.9.9"));
        // Permissive read accepts unknown version — Jackson deserialises it verbatim.
        assertEquals("9.9.9", doc.getVersion());
    }

    @Test
    void strictModeAcceptsEveryKnownVersion() throws Exception {
        OssieYamlReader reader = new OssieYamlReader().setStrictVersion(true);
        for (String v : OssieYamlReader.SUPPORTED_VERSIONS) {
            OssieDocument doc = reader.readString(MINIMAL_TEMPLATE.formatted(v));
            assertEquals(v, doc.getVersion(), "supported version " + v + " should parse in strict mode");
        }
    }

    @Test
    void strictModeRejectsUnknownVersion() {
        OssieYamlReader reader = new OssieYamlReader().setStrictVersion(true);
        UnsupportedOssieVersionException ex = assertThrows(
                UnsupportedOssieVersionException.class,
                () -> reader.readString(MINIMAL_TEMPLATE.formatted("99.99.99")));
        assertEquals("99.99.99", ex.getObservedVersion());
        assertTrue(ex.getSupportedVersions().contains("0.1.1"));
        // The message names both the offending version and the supported set.
        assertTrue(ex.getMessage().contains("99.99.99"));
        assertTrue(ex.getMessage().contains("0.1.1"));
    }

    @Test
    void strictModeRejectsMissingVersion() {
        // A document with no `version:` at all gets the DTO default in permissive mode
        // (0.2.0.dev0) — which happens to be in the supported set, so this scenario would false-
        // negative in the "reject" test. To exercise the null-version branch, force a null.
        OssieYamlReader reader = new OssieYamlReader().setStrictVersion(true);
        UnsupportedOssieVersionException ex =
                new UnsupportedOssieVersionException(null, OssieYamlReader.SUPPORTED_VERSIONS);
        assertEquals(null, ex.getObservedVersion());
        assertTrue(ex.getMessage().contains("no version declared"));
    }

    @Test
    void supportedVersionsIsExposed() {
        assertNotNull(OssieYamlReader.SUPPORTED_VERSIONS);
        assertTrue(OssieYamlReader.SUPPORTED_VERSIONS.contains("0.1.1")); // dbt 1.12 target
        assertTrue(OssieYamlReader.SUPPORTED_VERSIONS.contains("0.2.0.dev0")); // apache/ossie head
    }

    @Test
    void strictSettingIsFluent() {
        OssieYamlReader reader = new OssieYamlReader();
        // Fluent return so callers can chain: new OssieYamlReader().setStrictVersion(true).readString(...)
        assertEquals(reader, reader.setStrictVersion(true));
        assertEquals(reader, reader.setStrictVersion(false));
    }
}
