/*
 *   Copyright 2026 Spicule Ltd
 *   Apache License, Version 2.0.
 */
package bi.saiku.ossie.sql.pushdown;

import bi.saiku.ossie.sql.filters.LiveDatabase;
import java.util.List;

/** {@link UntypedValueFormsContract} on a live PostgreSQL server; skipped unless one is configured. */
class PostgresUntypedValueFormsTest extends UntypedValueFormsContract {

    private final LiveDatabase db = LiveDatabase.require("postgres");

    @Override
    protected String jdbcUrl() {
        return db.url();
    }

    @Override
    protected String user() {
        return db.user();
    }

    @Override
    protected String password() {
        return db.password();
    }

    @Override
    protected List<Form> forms() {
        return List.of(
                new Form(
                        new Column("u", "UUID", "'a0eebc99-9c0b-4ef8-bb6d-6bb9bd380a11'"),
                        List.of(
                                "a0eebc99-9c0b-4ef8-bb6d-6bb9bd380a11",
                                "A0EEBC99-9C0B-4EF8-BB6D-6BB9BD380A11",
                                "a0eebc999c0b4ef8bb6d6bb9bd380a11",
                                "{a0eebc99-9c0b-4ef8-bb6d-6bb9bd380a11}"),
                        List.of("7", "abc", "a0eebc99-9c0b-4ef8-bb6d-6bb9bd380a11x")),
                new Form(
                        new Column("m", "MACADDR", "'08:00:2b:01:02:03'"),
                        List.of("08:00:2b:01:02:03", "08:00:2B:01:02:03", "08-00-2b-01-02-03", "08002b010203"),
                        List.of("7", "abc")));
    }

    @Override
    protected List<Column> composites() {
        return List.of(new Column("ia", "INTEGER[]", "'{1,2}'"));
    }
}
