/*
 *   Copyright 2026 Spicule Ltd
 *   Apache License, Version 2.0.
 */
package bi.saiku.ossie.sql.factory;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import bi.saiku.ossie.sql.internal.OssieSchemaFactory;
import java.util.Map;
import org.junit.jupiter.api.Test;

/** The connection properties {@link OssieSchemaFactory} asks of a connection, per document version. */
class ConnectionPropertiesTest {

    @Test
    void currentDocumentNeedsTheOssieTypeSystem() {
        assertEquals(
                Map.of("typeSystem", "bi.saiku.ossie.sql.internal.OssieTypeSystem#INSTANCE"),
                OssieSchemaFactory.connectionProperties("0.3.0.dev0"));
    }

    @Test
    void legacyDocumentsNeedNone() {
        for (String version : new String[] {null, "0.1.0", "0.1.1", "0.2.0.dev0"}) {
            assertTrue(OssieSchemaFactory.connectionProperties(version).isEmpty(), version);
        }
    }
}
