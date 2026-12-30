/*
 *   Copyright 2026 Spicule Ltd
 *   Apache License, Version 2.0.
 */
package bi.saiku.ossie.sql.factory;

import java.nio.file.Path;
import org.junit.jupiter.api.io.TempDir;

/** {@link FactoryPathContract} on an embedded H2 database. */
class H2FactoryPathTest extends FactoryPathContract {

    @TempDir
    static Path dir;

    @Override
    protected String jdbcUrl() {
        return "jdbc:h2:" + dir.resolve("factory").toAbsolutePath() + ";AUTO_SERVER=TRUE";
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
