/*
 *   Copyright 2026 Spicule Ltd
 *   Apache License, Version 2.0.
 */
package bi.saiku.ossie.sql.temporal;

import java.nio.file.Path;
import org.junit.jupiter.api.io.TempDir;

/** {@link FloorWeekContract} on an embedded H2 database. */
class H2FloorWeekTest extends FloorWeekContract {

    @TempDir
    static Path dir;

    @Override
    protected String jdbcUrl() {
        return "jdbc:h2:" + dir.resolve("weeks").toAbsolutePath();
    }

    @Override
    protected boolean legacyFloorPushesDown() {
        return false;
    }
}
