/*
 *   Copyright 2026 Spicule Ltd
 *   Apache License, Version 2.0.
 */
package bi.saiku.ossie.sql.subqueries;

import java.nio.file.Path;
import org.junit.jupiter.api.io.TempDir;

class H2MultiColumnInTest extends MultiColumnInContract {

    @TempDir
    static Path dir;

    @Override
    protected String jdbcUrl() {
        return "jdbc:h2:" + dir.resolve("mc").toAbsolutePath();
    }
}
