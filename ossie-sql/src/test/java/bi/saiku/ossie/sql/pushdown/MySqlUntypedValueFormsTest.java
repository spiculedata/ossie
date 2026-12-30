/*
 *   Copyright 2026 Spicule Ltd
 *   Apache License, Version 2.0.
 */
package bi.saiku.ossie.sql.pushdown;

import bi.saiku.ossie.sql.filters.LiveDatabase;
import java.util.List;

/** {@link UntypedValueFormsContract} on a live MySQL 8.4 server; skipped unless one is configured. */
class MySqlUntypedValueFormsTest extends UntypedValueFormsContract {

    private final LiveDatabase db = LiveDatabase.require("mysql");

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
    protected List<Column> refusedSelfComparisons() {
        return List.of(new Column("j", "JSON", "'1'"));
    }
}
