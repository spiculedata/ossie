/*
 *   Copyright 2026 Spicule Ltd
 *   Apache License, Version 2.0.
 */
package bi.saiku.ossie.sql.factory;

import java.nio.file.Path;
import org.junit.jupiter.api.io.TempDir;

/** {@link LargeAverageContract} on an embedded H2 database. */
class H2LargeAverageTest extends LargeAverageContract {

    @TempDir
    static Path dir;

    @Override
    protected String jdbcUrl() {
        return "jdbc:h2:" + dir.resolve("large").toAbsolutePath() + ";AUTO_SERVER=TRUE";
    }

    @Override
    protected String user() {
        return "sa";
    }

    @Override
    protected String password() {
        return "";
    }
}
