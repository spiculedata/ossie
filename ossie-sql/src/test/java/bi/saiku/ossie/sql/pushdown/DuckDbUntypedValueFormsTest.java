/*
 *   Copyright 2026 Spicule Ltd
 *   Apache License, Version 2.0.
 */
package bi.saiku.ossie.sql.pushdown;

import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.io.TempDir;

/** {@link UntypedValueFormsContract} on an embedded DuckDB database. */
class DuckDbUntypedValueFormsTest extends UntypedValueFormsContract {

    @TempDir
    static Path dir;

    @Override
    protected String jdbcUrl() {
        return "jdbc:duckdb:" + dir.resolve("forms.duckdb").toAbsolutePath();
    }

    @Override
    protected List<Form> forms() {
        return List.of(new Form(
                new Column("u", "UUID", "'a0eebc99-9c0b-4ef8-bb6d-6bb9bd380a11'"),
                List.of(
                        "a0eebc99-9c0b-4ef8-bb6d-6bb9bd380a11",
                        "A0EEBC99-9C0B-4EF8-BB6D-6BB9BD380A11",
                        "a0eebc999c0b4ef8bb6d6bb9bd380a11",
                        "{a0eebc99-9c0b-4ef8-bb6d-6bb9bd380a11}"),
                List.of("7", "abc", "a0eebc99-9c0b-4ef8-bb6d-6bb9bd380a11x")));
    }

    @Override
    protected List<Column> composites() {
        return List.of(
                new Column("ia", "INTEGER[]", "[1, 2]"),
                new Column("st", "STRUCT(k INTEGER)", "{'k': 1}"),
                new Column("mp", "MAP(VARCHAR, INTEGER)", "MAP {'k': 1}"));
    }
}
