/*
 *   Copyright 2026 Spicule Ltd
 *   Apache License, Version 2.0.
 */
package bi.saiku.ossie.sql.pushdown;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import bi.saiku.ossie.sql.OssieEngine;
import bi.saiku.ossie.sql.filters.LiveDatabase;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Consumer;
import org.apache.calcite.runtime.Hook;
import org.junit.jupiter.api.Test;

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

    /** The column is compared as it is: a cast of it would keep Postgres from using its index. */
    @Test
    void aUuidFilterCanUseTheColumnsIndex() throws Exception {
        List<String> pushed = new ArrayList<>();
        String value = "a0eebc99-9c0b-4ef8-bb6d-6bb9bd380a11";
        try (OssieEngine engine = engine();
                Hook.Closeable ignored =
                        Hook.QUERY_PLAN.addThread((Consumer<Object>) sql -> pushed.add(sql.toString()))) {
            engine.executeSql("SELECT \"id\" FROM \"uforms\" WHERE \"u\" = '" + value + "'");
        }
        assertEquals(1, pushed.size());
        assertTrue(pushed.get(0).contains("\"u\" = CAST('" + value + "' AS UUID)"), pushed.get(0));
    }
}
