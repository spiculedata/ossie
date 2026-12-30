/*
 *   Copyright 2026 Spicule Ltd
 *   Apache License, Version 2.0.
 */
package bi.saiku.ossie.sql.internal;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;

import java.lang.reflect.Proxy;
import java.sql.DatabaseMetaData;
import org.apache.calcite.sql.SqlDialect;
import org.apache.calcite.sql.SqlLiteral;
import org.apache.calcite.sql.SqlNode;
import org.apache.calcite.sql.parser.SqlParser;
import org.apache.calcite.sql.parser.SqlParserPos;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

class OssieMysqlSqlDialectTest {

    private static final SqlDialect ESCAPING = OssieMysqlSqlDialect.create(mysqlMetaData(), true);
    private static final SqlDialect NO_BACKSLASH_ESCAPES = OssieMysqlSqlDialect.create(mysqlMetaData(), false);

    @ParameterizedTest
    @CsvSource({"jdbc:mysql://h/db", "jdbc:mariadb://h/db"})
    void timestampCastsKeepTheirFractionalDigits(String url) throws Exception {
        SqlDialect dialect = OssieSqlDialects.forJdbcUrl(url, "0.3.0.dev0").create(mysqlMetaData());
        org.apache.calcite.rel.type.RelDataTypeFactory types =
                new org.apache.calcite.sql.type.SqlTypeFactoryImpl(dialect.getTypeSystem());
        String[][] cases = {
            {"TIMESTAMP", "3", "DATETIME(3)"}, {"TIMESTAMP", "0", "DATETIME"}, {"TIME", "3", "TIME(3)"},
        };
        for (String[] c : cases) {
            org.apache.calcite.sql.type.SqlTypeName name = org.apache.calcite.sql.type.SqlTypeName.valueOf(c[0]);
            SqlNode spec = dialect.getCastSpec(types.createSqlType(name, Integer.parseInt(c[1])));
            assertEquals(c[2], spec.toSqlString(dialect).getSql(), url + " " + c[0] + "(" + c[1] + ")");
        }
    }

    @Test
    void stringLiteralsEscapeBackslashesAndQuotes() {
        assertEquals("'plain'", ESCAPING.quoteStringLiteral("plain"));
        assertEquals("'O''Brien'", ESCAPING.quoteStringLiteral("O'Brien"));
        assertEquals("'a\\\\b'", ESCAPING.quoteStringLiteral("a\\b"));
        assertEquals("'a\\\\''b'", ESCAPING.quoteStringLiteral("a\\'b"));
        assertEquals("'ends\\\\'", ESCAPING.quoteStringLiteral("ends\\"));
        assertEquals("'nul\\0char'", ESCAPING.quoteStringLiteral("nul\u0000char"));
        assertEquals("'100%_'", ESCAPING.quoteStringLiteral("100%_"));
    }

    @Test
    void charLiteralsUnparseThroughTheEscapingQuote() {
        SqlLiteral literal = SqlLiteral.createCharString("a\\'b", SqlParserPos.ZERO);
        assertEquals("'a\\\\''b'", literal.toSqlString(ESCAPING).getSql());
    }

    @Test
    void withNoBackslashEscapesOnlyQuotesAreDoubled() {
        assertEquals("'a\\''b'", NO_BACKSLASH_ESCAPES.quoteStringLiteral("a\\'b"));
        assertEquals("'nul\u0000char'", NO_BACKSLASH_ESCAPES.quoteStringLiteral("nul\u0000char"));
    }

    @Test
    void sqlModeDecidesWhetherBackslashesAreEscapes() {
        assertEquals(true, OssieMysqlSqlDialect.backslashEscapes("STRICT_TRANS_TABLES,ONLY_FULL_GROUP_BY"));
        assertEquals(true, OssieMysqlSqlDialect.backslashEscapes(""));
        assertEquals(false, OssieMysqlSqlDialect.backslashEscapes("ANSI_QUOTES,NO_BACKSLASH_ESCAPES"));
        assertEquals(false, OssieMysqlSqlDialect.backslashEscapes("no_backslash_escapes"));
    }

    @Test
    void unknownSqlModeAssumesBackslashEscapes() {
        assertEquals("'a\\\\b'", OssieMysqlSqlDialect.create(mysqlMetaData()).quoteStringLiteral("a\\b"));
    }

    @ParameterizedTest
    @CsvSource(
            delimiter = ';',
            quoteCharacter = '"',
            value = {
                "a || b; CONCAT(`A`, `B`)",
                "a || '|' || b; CONCAT(`A`, '|', `B`)",
                "a || (b || c); CONCAT(`A`, `B`, `C`)",
                "UPPER(a || b) || c; CONCAT(UPPER(CONCAT(`A`, `B`)), `C`)",
                "a || 'x\\y'; CONCAT(`A`, 'x\\\\y')",
            })
    void concatenationUnparsesAsConcat(String expression, String expected) throws Exception {
        SqlNode node = SqlParser.create(expression).parseExpression();
        assertEquals(expected, node.toSqlString(ESCAPING).getSql());
        assertEquals(
                expected.replace("\\\\", "\\"),
                node.toSqlString(NO_BACKSLASH_ESCAPES).getSql());
    }

    @ParameterizedTest
    @CsvSource({
        "jdbc:mysql://host/db, 0.3.0.dev0",
        "jdbc:mysql://host/db, 0.2.0.dev0",
        "jdbc:mysql://host/db, ",
        "jdbc:mariadb://host/db, 0.3.0.dev0",
        "jdbc:mariadb://host/db, 0.1.1",
    })
    void mysqlAndMariaDbPushDownWithTheEscapingDialect(String url, String version) {
        SqlDialect dialect = OssieSqlDialects.forJdbcUrl(url, version).create(mysqlMetaData());
        assertInstanceOf(OssieMysqlSqlDialect.class, dialect);
        assertEquals("'a\\\\''b'", dialect.quoteStringLiteral("a\\'b"));
        assertEquals("`T`", dialect.quoteIdentifier("T"));
    }

    @Test
    void otherEnginesKeepTheirDialects() {
        SqlDialect pg = OssieSqlDialects.forJdbcUrl("jdbc:postgresql://h/db", "0.3.0.dev0")
                .create(mysqlMetaData());
        assertEquals("'a\\''b'", pg.quoteStringLiteral("a\\'b"));
        assertEquals("'a\\''b'", OssieSqlDialects.DUCKDB.quoteStringLiteral("a\\'b"));
        assertEquals("'a\\''b'", OssieSqlDialects.H2.quoteStringLiteral("a\\'b"));
    }

    /** Metadata of a MySQL server with no live connection behind it. */
    private static DatabaseMetaData mysqlMetaData() {
        return (DatabaseMetaData) Proxy.newProxyInstance(
                OssieMysqlSqlDialectTest.class.getClassLoader(),
                new Class<?>[] {DatabaseMetaData.class},
                (proxy, method, args) -> {
                    Class<?> type = method.getReturnType();
                    return switch (method.getName()) {
                        case "getDatabaseProductName" -> "MySQL";
                        case "getDatabaseProductVersion" -> "8.4.0";
                        case "getDatabaseMajorVersion" -> 8;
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
