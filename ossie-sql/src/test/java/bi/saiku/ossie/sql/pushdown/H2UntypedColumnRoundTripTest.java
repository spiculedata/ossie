/*
 *   Copyright 2026 Spicule Ltd
 *   Apache License, Version 2.0.
 */
package bi.saiku.ossie.sql.pushdown;

import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.io.TempDir;

/**
 * {@link UntypedColumnRoundTripContract} on an embedded H2 database: ENUM untyped. H2 has no large
 * text type that it casts as VARCHAR (its CLOB stays untyped), so there are no text columns.
 */
class H2UntypedColumnRoundTripTest extends UntypedColumnRoundTripContract {

    @TempDir
    static Path dir;

    @Override
    protected String jdbcUrl() {
        return "jdbc:h2:" + dir.resolve("untyped").toAbsolutePath();
    }

    @Override
    protected List<String> textTypes() {
        return List.of();
    }

    @Override
    protected String untypedType() {
        return "ENUM('b', 'a')";
    }

    @Override
    protected String untypedValue() {
        return "'a'";
    }

    @Override
    protected String untypedText() {
        return "a";
    }
}
