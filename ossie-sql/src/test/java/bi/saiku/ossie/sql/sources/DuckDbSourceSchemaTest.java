/*
 *   Copyright 2026 Spicule Ltd
 *   Apache License, Version 2.0.
 */
package bi.saiku.ossie.sql.sources;

import java.nio.file.Path;
import java.sql.Statement;
import org.junit.jupiter.api.io.TempDir;

class DuckDbSourceSchemaTest extends SourceSchemaContract {

    @TempDir
    static Path dir;

    @Override
    protected String jdbcUrl() {
        return "jdbc:duckdb:" + dir.resolve("sq.duckdb").toAbsolutePath();
    }

    @Override
    protected String otherSchema() {
        return "sq_other";
    }

    /** Schema names here cannot differ only in case. */
    @Override
    protected boolean createCaseTwinSchemas(Statement st) {
        return false;
    }

    /** Table names here cannot differ only in case. */
    @Override
    protected boolean createCaseTwinTables(Statement st) {
        return false;
    }
}
