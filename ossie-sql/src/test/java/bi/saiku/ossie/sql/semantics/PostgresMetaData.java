/*
 *   Copyright 2026 Spicule Ltd
 *   Apache License, Version 2.0.
 */
package bi.saiku.ossie.sql.semantics;

import java.lang.reflect.Proxy;
import java.sql.DatabaseMetaData;

/**
 * Test helper: a {@link DatabaseMetaData} that reports a PostgreSQL server and defaults (false, 0,
 * empty, null) for everything else — enough for Calcite to build a dialect context without a server.
 */
final class PostgresMetaData {

    private PostgresMetaData() {}

    static DatabaseMetaData create() {
        return forProduct("PostgreSQL");
    }

    /** Metadata reporting a server whose product name is {@code productName}. */
    static DatabaseMetaData forProduct(String productName) {
        return (DatabaseMetaData) Proxy.newProxyInstance(
                PostgresMetaData.class.getClassLoader(),
                new Class<?>[] {DatabaseMetaData.class},
                (proxy, method, args) -> {
                    Class<?> type = method.getReturnType();
                    return switch (method.getName()) {
                        case "getDatabaseProductName" -> productName;
                        case "getIdentifierQuoteString" -> "\"";
                        case "nullsAreSortedHigh" -> true;
                        default ->
                            type == boolean.class
                                    ? Boolean.FALSE
                                    : type == int.class ? Integer.valueOf(0) : type == String.class ? "" : null;
                    };
                });
    }
}
