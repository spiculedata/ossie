/*
 *   Copyright 2026 Spicule Ltd
 *   Apache License, Version 2.0.
 */
package bi.saiku.ossie.sql.filters;

import java.nio.file.Path;
import org.junit.jupiter.api.io.TempDir;

/** {@link LongInListContract} on an embedded H2 database. */
class H2LongInListTest extends LongInListContract {

    @TempDir
    static Path dir;

    @Override
    protected String jdbcUrl() {
        return "jdbc:h2:" + dir.resolve("longin").toAbsolutePath() + ";AUTO_SERVER=TRUE";
    }

    /** H2 matches IN lists of unpadded values on CHAR differently; see {@link H2CharColumnFilterTest}. */
    @Override
    protected String oracle(String predicate) {
        return CharColumnFilterContract.inListAsSubquery(predicate);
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
