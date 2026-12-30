/*
 *   Copyright 2026 Spicule Ltd
 *   Apache License, Version 2.0.
 */
package bi.saiku.ossie.sql.internal;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.lang.reflect.Proxy;
import java.sql.DatabaseMetaData;
import org.apache.calcite.sql.SqlDialect;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * String literals pushed to a warehouse whose engine the JDBC URL does not name: the dialect comes
 * from the database product, and a backslash is never written where it could be read as an escape.
 */
class UnrecognisedUrlLiteralTest {

    private static final String[] VERSIONS = {"0.3.0.dev0", "0.2.0.dev0", "0.1.0"};

    @ParameterizedTest
    @ValueSource(strings = {"MySQL", "MariaDB", "MySQL (InfoBright)"})
    void mysqlFamilyIsRecognisedByProduct(String product) {
        for (String version : VERSIONS) {
            SqlDialect dialect = dialect(product, version);
            assertEquals("'a\\\\''b'", dialect.quoteStringLiteral("a\\'b"), version);
        }
    }

    @ParameterizedTest
    @ValueSource(
            strings = {
                "Snowflake",
                "ClickHouse",
                "Redshift",
                "Google BigQuery",
                "Apache Hive",
                "Hive",
                "Spark SQL",
                "ParAccel",
                "Firebolt",
                "Phoenix",
                "Netezza",
                "Impala",
                "Something Else"
            })
    void backslashIsRefusedWhereItMayBeAnEscape(String product) {
        for (String version : VERSIONS) {
            SqlDialect dialect = dialect(product, version);
            IllegalArgumentException e =
                    assertThrows(IllegalArgumentException.class, () -> dialect.quoteStringLiteral("a\\'b"), version);
            assertTrue(e.getMessage().contains("backslash"), e.getMessage());
            assertEquals("'plain'", dialect.quoteStringLiteral("plain"), version);
        }
    }

    @ParameterizedTest
    @CsvSource({"Oracle", "Microsoft SQL Server", "PostgreSQL", "H2", "Trino", "DuckDB", "SQLite", "Vertica Database"})
    void backslashIsOrdinaryOnStandardEngines(String product) {
        for (String version : VERSIONS) {
            String literal = dialect(product, version).quoteStringLiteral("a\\'b");
            assertTrue(literal.endsWith("'a\\''b'"), literal);
        }
    }

    private static SqlDialect dialect(String product, String version) {
        return OssieSqlDialects.forJdbcUrl("jdbc:wrapper:x://h/db", version).create(metaData(product));
    }

    /** Metadata of a server with no live connection behind it. */
    private static DatabaseMetaData metaData(String product) {
        return (DatabaseMetaData) Proxy.newProxyInstance(
                UnrecognisedUrlLiteralTest.class.getClassLoader(),
                new Class<?>[] {DatabaseMetaData.class},
                (proxy, method, args) -> {
                    Class<?> type = method.getReturnType();
                    return switch (method.getName()) {
                        case "getDatabaseProductName" -> product;
                        case "getDatabaseProductVersion" -> "8.4.0";
                        case "nullsAreSortedLow" -> true;
                        case "getIdentifierQuoteString" -> "\"";
                        default ->
                            type == boolean.class
                                    ? Boolean.FALSE
                                    : type == int.class ? Integer.valueOf(0) : type == String.class ? "" : null;
                    };
                });
    }
}
