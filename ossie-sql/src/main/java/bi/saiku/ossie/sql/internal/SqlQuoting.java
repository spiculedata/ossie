/*
 *   Copyright 2026 Spicule Ltd
 *   Apache License, Version 2.0.
 */
package bi.saiku.ossie.sql.internal;

/** Double-quoted SQL identifiers, as the ossie-sql Calcite connection expects. */
final class SqlQuoting {

    private SqlQuoting() {}

    static String quote(String ident) {
        if (ident == null) throw new IllegalArgumentException("identifier is null");
        return "\"" + ident.replace("\"", "\"\"") + "\"";
    }
}
