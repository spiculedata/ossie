/*
 *   Copyright 2026 Spicule Ltd
 *   Apache License, Version 2.0.
 */
package bi.saiku.ossie.sql.pushdown;

import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.io.TempDir;

/** {@link UntypedColumnRoundTripContract} on an embedded DuckDB database: UUID untyped. */
class DuckDbUntypedColumnRoundTripTest extends UntypedColumnRoundTripContract {

    @TempDir
    static Path dir;

    @Override
    protected String jdbcUrl() {
        return "jdbc:duckdb:" + dir.resolve("untyped.duckdb").toAbsolutePath();
    }

    @Override
    protected List<String> textTypes() {
        return List.of("TEXT");
    }

    @Override
    protected String untypedType() {
        return "UUID";
    }

    @Override
    protected String untypedValue() {
        return "'a0eebc99-9c0b-4ef8-bb6d-6bb9bd380a11'";
    }

    @Override
    protected String untypedText() {
        return "a0eebc99-9c0b-4ef8-bb6d-6bb9bd380a11";
    }

    @Override
    protected boolean untypedTextIgnoresCase() {
        return true;
    }

    @Override
    protected String untypedOtherText() {
        return "ffffffff-0000-0000-0000-000000000000";
    }
}
