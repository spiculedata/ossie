/*
 *   Copyright 2026 Spicule Ltd
 *   Apache License, Version 2.0.
 */
package bi.saiku.ossie.sql.pushdown;

import bi.saiku.ossie.sql.filters.LiveDatabase;
import java.util.List;

/** {@link UntypedValueFormsContract} on a live MariaDB 11.8 server; skipped unless one is configured. */
class MariaDbUntypedValueFormsTest extends UntypedValueFormsContract {

    private final LiveDatabase db = LiveDatabase.require("mariadb");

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
                                "a0eebc999c0b4ef8bb6d6bb9bd380a11"),
                        List.of("7", "abc", "{a0eebc99-9c0b-4ef8-bb6d-6bb9bd380a11}")),
                new Form(
                        new Column("i6", "INET6", "'::ffff:1.2.3.4'"),
                        List.of("::ffff:1.2.3.4", "::FFFF:1.2.3.4", "0:0:0:0:0:ffff:1.2.3.4", "::ffff:102:304"),
                        List.of("7", "abc")),
                new Form(new Column("i4", "INET4", "'10.0.0.7'"), List.of("10.0.0.7"), List.of("abc", "10.0.0.256")));
    }
}
