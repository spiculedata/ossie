/*
 *   Copyright 2026 Spicule Ltd
 *   Apache License, Version 2.0.
 */
package bi.saiku.ossie.sql.pushdown;

import java.nio.file.Path;
import org.junit.jupiter.api.io.TempDir;

/** {@link CommonTypeScaleContract} on H2. */
class H2CommonTypeScaleTest extends CommonTypeScaleContract {

    @TempDir
    static Path dir;

    @Override
    protected String jdbcUrl() {
        return "jdbc:h2:" + dir.resolve("ct").toAbsolutePath();
    }
}
