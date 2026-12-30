/*
 *   Copyright 2026 Spicule Ltd
 *   Apache License, Version 2.0.
 */
package bi.saiku.ossie.sql.semantics;

import static org.junit.jupiter.api.Assertions.assertEquals;

import bi.saiku.ossie.sql.internal.OssieSqlDialects;
import java.lang.reflect.Proxy;
import java.sql.DatabaseMetaData;
import org.apache.calcite.sql.SqlDialect;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * The SQL a guarded division pushes to a MariaDB server ({@code jdbc:mariadb:} URL, product name
 * MariaDB), which shares the MySQL dialect. No MariaDB server runs in the build, so the SQL is pinned
 * here: every function and operator in it (COALESCE, NULLIF, DIV, CASE, IS NOT NULL, IF, ~,
 * CHAR_LENGTH) exists in MariaDB as in MySQL, and {@code ~0 + n} for n > 0 raises MariaDB's and
 * MySQL's "BIGINT UNSIGNED value is out of range" error, whose message quotes the expression.
 */
class MariaDbDivisionGuardTest {

    private static final String ERROR = "IF(~0 + CHAR_LENGTH('Division by zero') > 0, NULL, NULL)";

    @ParameterizedTest
    @ValueSource(strings = {"jdbc:mariadb://localhost:3306/db", "jdbc:mysql://localhost:3306/db"})
    void guardedDivisionUsesOnlyFunctionsMariaDbAndMySqlShare(String url) {
        SqlDialect dialect = OssieSqlDialects.forJdbcUrl(url, "0.2.0.dev0").create(metaData(url));
        assertEquals(
                "SELECT COALESCE((`A`) DIV NULLIF((`B`), 0), CASE WHEN (`A`) IS NOT NULL AND (`B`) IS NOT NULL THEN "
                        + ERROR + " END) AS `R` FROM `T`",
                PushdownSql.select("A / B", dialect));
        assertEquals(
                "SELECT COALESCE((`X`) / NULLIF((`B`), 0), CASE WHEN (`X`) IS NOT NULL AND (`B`) IS NOT NULL THEN "
                        + ERROR + " END) AS `R` FROM `T`",
                PushdownSql.select("X / B", dialect));
    }

    /** Metadata of a MariaDB (or MySQL) server, defaults for everything else. */
    private static DatabaseMetaData metaData(String url) {
        String product = url.startsWith("jdbc:mariadb:") ? "MariaDB" : "MySQL";
        return (DatabaseMetaData) Proxy.newProxyInstance(
                MariaDbDivisionGuardTest.class.getClassLoader(),
                new Class<?>[] {DatabaseMetaData.class},
                (proxy, method, args) -> {
                    Class<?> type = method.getReturnType();
                    return switch (method.getName()) {
                        case "getDatabaseProductName" -> product;
                        case "getDatabaseProductVersion" -> "11.4.2";
                        case "getURL" -> url;
                        case "getIdentifierQuoteString" -> "`";
                        case "nullsAreSortedLow" -> true;
                        default ->
                            type == boolean.class
                                    ? Boolean.FALSE
                                    : type == int.class ? Integer.valueOf(0) : type == String.class ? "" : null;
                    };
                });
    }
}
