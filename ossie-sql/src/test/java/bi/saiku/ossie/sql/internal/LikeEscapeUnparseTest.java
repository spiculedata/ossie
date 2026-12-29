/*
 *   Copyright 2026 Spicule Ltd
 *   Apache License, Version 2.0.
 */
package bi.saiku.ossie.sql.internal;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.lang.reflect.Proxy;
import java.sql.DatabaseMetaData;
import org.apache.calcite.sql.SqlDialect;
import org.apache.calcite.sql.SqlNode;
import org.apache.calcite.sql.parser.SqlParser;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

/**
 * A {@code LIKE} without {@code ESCAPE} is pushed down with {@code ESCAPE ''} to the warehouses that
 * would otherwise read a backslash in the pattern as an escape.
 */
class LikeEscapeUnparseTest {

    @ParameterizedTest
    @CsvSource({
        "jdbc:postgresql://h/db, PostgreSQL, 0.3.0.dev0",
        "jdbc:postgresql://h/db, PostgreSQL, 0.2.0.dev0",
        "jdbc:postgresql://h/db, PostgreSQL, 0.1.1",
        "jdbc:h2:mem:x, H2, 0.3.0.dev0",
        "jdbc:h2:mem:x, H2, 0.2.0.dev0",
        "jdbc:mysql://h/db, MySQL, 0.3.0.dev0",
        "jdbc:mysql://h/db, MySQL, 0.2.0.dev0",
        "jdbc:mariadb://h/db, MySQL, 0.2.0.dev0",
    })
    void likeWithoutEscapeSaysThereIsNone(String url, String product, String version) throws Exception {
        SqlDialect dialect = OssieSqlDialects.forJdbcUrl(url, version).create(metaData(product));
        String q = String.valueOf(dialect.quoteIdentifier("A"));
        assertEquals(q + " LIKE 'x%' ESCAPE ''", unparse("a LIKE 'x%'", dialect));
        assertEquals(q + " NOT LIKE 'x_' ESCAPE ''", unparse("a NOT LIKE 'x_'", dialect));
        assertEquals(q + " LIKE 'x!_' ESCAPE '!'", unparse("a LIKE 'x!_' ESCAPE '!'", dialect));
        assertEquals(q + " LIKE ? ESCAPE ''", unparse("a LIKE ?", dialect));
    }

    @Test
    void mysqlWithNoBackslashEscapesHasNoDefaultEscapeAndKeepsLikeAsIs() throws Exception {
        SqlDialect dialect = OssieMysqlSqlDialect.create(metaData("MySQL"), false);
        assertEquals("`A` LIKE 'x\\_'", unparse("a LIKE 'x\\_'", dialect));
    }

    @Test
    void mysqlEscapesTheBackslashInThePatternLiteral() throws Exception {
        SqlDialect dialect = OssieMysqlSqlDialect.create(metaData("MySQL"), true);
        assertEquals("`A` LIKE 'x\\\\_' ESCAPE ''", unparse("a LIKE 'x\\_'", dialect));
    }

    @Test
    void duckDbHasNoDefaultEscapeAndKeepsLikeAsIs() throws Exception {
        for (String version : new String[] {"0.3.0.dev0", "0.2.0.dev0"}) {
            SqlDialect dialect =
                    OssieSqlDialects.forJdbcUrl("jdbc:duckdb:", version).create(metaData("DuckDB"));
            assertEquals("\"A\" LIKE 'x%'", unparse("a LIKE 'x%'", dialect), version);
        }
    }

    private static String unparse(String expression, SqlDialect dialect) throws Exception {
        SqlNode node = SqlParser.create(expression).parseExpression();
        return node.toSqlString(dialect).getSql();
    }

    /** Metadata of a server with no live connection behind it. */
    private static DatabaseMetaData metaData(String product) {
        String quote = product.equals("MySQL") ? "`" : "\"";
        return (DatabaseMetaData) Proxy.newProxyInstance(
                LikeEscapeUnparseTest.class.getClassLoader(),
                new Class<?>[] {DatabaseMetaData.class},
                (proxy, method, args) -> {
                    Class<?> type = method.getReturnType();
                    return switch (method.getName()) {
                        case "getDatabaseProductName" -> product;
                        case "getDatabaseProductVersion" -> "8.4.0";
                        case "getDatabaseMajorVersion" -> 8;
                        case "getIdentifierQuoteString" -> quote;
                        case "nullsAreSortedLow" -> true;
                        default ->
                            type == boolean.class
                                    ? Boolean.FALSE
                                    : type == int.class ? Integer.valueOf(0) : type == String.class ? "" : null;
                    };
                });
    }
}
