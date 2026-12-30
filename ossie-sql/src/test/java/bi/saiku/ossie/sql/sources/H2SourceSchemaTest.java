/*
 *   Copyright 2026 Spicule Ltd
 *   Apache License, Version 2.0.
 */
package bi.saiku.ossie.sql.sources;

import java.nio.file.Path;
import org.junit.jupiter.api.io.TempDir;

class H2SourceSchemaTest extends SourceSchemaContract {

    @TempDir
    static Path dir;

    @Override
    protected String jdbcUrl() {
        return "jdbc:h2:" + dir.resolve("sq").toAbsolutePath();
    }

    @Override
    protected String otherSchema() {
        return "sq_other";
    }
}
