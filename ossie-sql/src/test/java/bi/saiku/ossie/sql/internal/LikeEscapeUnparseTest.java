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
    void mariaDbPatternUsesBangAsItsEscapeInEitherSqlMode() throws Exception {
        for (boolean backslashEscapes : new boolean[] {true, false}) {
            for (DatabaseMetaData metaData :
                    new DatabaseMetaData[] {metaData("MySQL", "11.8.2-MariaDB-ubu2404"), metaData("MariaDB", "11.8.2")
                    }) {
                SqlDialect dialect = OssieMysqlSqlDialect.create(metaData, backslashEscapes);
                String backslash = backslashEscapes ? "\\\\" : "\\";
                assertEquals("`A` LIKE 'x" + backslash + "_' ESCAPE '!'", unparse("a LIKE 'x\\_'", dialect));
                assertEquals("`A` NOT LIKE 'a!!b%' ESCAPE '!'", unparse("a NOT LIKE 'a!b%'", dialect));
                assertEquals("`A` LIKE REPLACE(`B`, '!', '!!') ESCAPE '!'", unparse("a LIKE b", dialect));
                assertEquals("`A` LIKE REPLACE(?, '!', '!!') ESCAPE '!'", unparse("a LIKE ?", dialect));
                assertEquals("`A` LIKE 'x#_' ESCAPE '#'", unparse("a LIKE 'x#_' ESCAPE '#'", dialect));
            }
        }
    }

    @Test
    void mysqlIsNotMariaDb() throws Exception {
        assertEquals(false, OssieMysqlSqlDialect.isMariaDb(metaData("MySQL")));
        assertEquals(true, OssieMysqlSqlDialect.isMariaDb(metaData("MySQL", "10.11.6-MariaDB")));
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
        return metaData(product, "8.4.0");
    }

    private static DatabaseMetaData metaData(String product, String version) {
        String quote = product.equals("MySQL") || product.equals("MariaDB") ? "`" : "\"";
        return (DatabaseMetaData) Proxy.newProxyInstance(
                LikeEscapeUnparseTest.class.getClassLoader(),
                new Class<?>[] {DatabaseMetaData.class},
                (proxy, method, args) -> {
                    Class<?> type = method.getReturnType();
                    return switch (method.getName()) {
                        case "getDatabaseProductName" -> product;
                        case "getDatabaseProductVersion" -> version;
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
