/*
 *   Copyright 2026 Spicule Ltd
 *   Apache License, Version 2.0.
 */
package bi.saiku.ossie.sql.filters;

import java.nio.file.Path;
import org.junit.jupiter.api.io.TempDir;

/**
 * {@link CharColumnFilterContract} on an embedded H2 database. H2 matches an IN list of several
 * unpadded values against no {@code CHAR} value ({@code c IN ('EAST', 'WEST')} finds no row,
 * while {@code c = 'EAST'} does, and ORs of equalities alike), so the expected results use the
 * equivalent IN subqueries.
 */
class H2CharColumnFilterTest extends CharColumnFilterContract {

    @TempDir
    static Path dir;

    @Override
    protected String jdbcUrl() {
        return "jdbc:h2:" + dir.resolve("chars").toAbsolutePath() + ";AUTO_SERVER=TRUE";
    }

    @Override
    protected String oracle(String predicate) {
        return inListAsSubquery(predicate);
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
