/*
 *   Copyright 2026 Spicule Ltd
 *   Apache License, Version 2.0.
 */
package bi.saiku.ossie.sql.pushdown;

import java.util.List;

/** {@link UntypedValueFormsContract} on H2, whose driver reports a {@code UUID} column as {@code BINARY}. */
class H2UntypedValueFormsTest extends UntypedValueFormsContract {

    @Override
    protected String jdbcUrl() {
        return "jdbc:h2:mem:forms;DB_CLOSE_DELAY=-1;DATABASE_TO_UPPER=FALSE";
    }

    @Override
    protected List<Form> forms() {
        return List.of(new Form(
                new Column("u", "UUID", "'a0eebc99-9c0b-4ef8-bb6d-6bb9bd380a11'"),
                List.of(
                        "a0eebc99-9c0b-4ef8-bb6d-6bb9bd380a11",
                        "A0EEBC99-9C0B-4EF8-BB6D-6BB9BD380A11",
                        "a0eebc999c0b4ef8bb6d6bb9bd380a11"),
                List.of("abc", "a0eebc99-9c0b-4ef8-bb6d-6bb9bd380a11x")));
    }
}
