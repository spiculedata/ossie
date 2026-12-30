/*
 *   Copyright 2026 Spicule Ltd
 *   Apache License, Version 2.0.
 */
package bi.saiku.ossie.sql.factory;

import static org.junit.jupiter.api.Assertions.assertEquals;

import bi.saiku.ossie.sql.internal.OssieSchemaFactory;
import java.util.Map;
import org.junit.jupiter.api.Test;

/** The connection properties {@link OssieSchemaFactory} asks of a connection, per document version. */
class ConnectionPropertiesTest {

    /** Every document version gets the Ossie type system, so AVG of an integer keeps its fraction. */
    @Test
    void everyDocumentVersionNeedsTheOssieTypeSystem() {
        for (String version : new String[] {null, "0.1.0", "0.1.1", "0.2.0.dev0", "0.3.0.dev0"}) {
            assertEquals(
                    Map.of("typeSystem", "bi.saiku.ossie.sql.internal.OssieTypeSystem#INSTANCE"),
                    OssieSchemaFactory.connectionProperties(version),
                    version);
        }
    }
}
