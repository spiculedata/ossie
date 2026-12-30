/*
 *   Copyright 2026 Spicule Ltd
 *   Apache License, Version 2.0.
 */
package bi.saiku.ossie.sql.internal;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import bi.saiku.ossie.sql.internal.SimilarToUnparse.Flavor;
import java.util.regex.Pattern;
import org.apache.calcite.sql.SqlDialect;
import org.apache.calcite.sql.SqlNode;
import org.apache.calcite.sql.dialect.PostgresqlSqlDialect;
import org.apache.calcite.sql.parser.SqlParser;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

class SimilarToUnparseTest {

    @ParameterizedTest
    @CsvSource(
            delimiterString = "  =>  ",
            value = {
                "a\\_b  =>  a\\\\[^\\n\\r\\x{85}\\x{2028}\\x{2029}]b",
                "C:\\Users\\%  =>  C:\\\\Users\\\\(?s:.*)",
                "a.b  =>  a[^\\n\\r\\x{85}\\x{2028}\\x{2029}]b",
                "(a|5)%x$  =>  (a|5)(?s:.*)x\\$",
                "[a-c]+x{2}  =>  [a-c]+x{2}",
                "[^ab]?  =>  [^ab]?",
                "1-2  =>  1\\-2",
            })
    void translatesToRe2WithCalcitesMeaning(String pattern, String regex) {
        assertEquals(regex, SimilarToUnparse.regex(pattern, null, Flavor.RE2));
    }

    @Test
    void postgresAnyStringAndAnyCharacter() {
        assertEquals("a\\\\[^\\n\\r\\u0085\\u2028\\u2029].*", SimilarToUnparse.regex("a\\_%", null, Flavor.POSTGRES));
    }

    @Test
    void explicitEscapeMakesTheNextSpecialCharacterOrdinary() {
        assertEquals("a_b", SimilarToUnparse.regex("a!_b", '!', Flavor.RE2));
        assertEquals("a%!\\(", SimilarToUnparse.regex("a!%!!!(", '!', Flavor.RE2));
        assertEquals("a_", SimilarToUnparse.regex("a\\_", '\\', Flavor.POSTGRES));
        assertThrows(UnsupportedOperationException.class, () -> SimilarToUnparse.regex("a!x", '!', Flavor.RE2));
        assertThrows(UnsupportedOperationException.class, () -> SimilarToUnparse.regex("a!", '!', Flavor.RE2));
    }

    /** Constructs whose meaning could differ between Calcite and the warehouse fail. */
    @ParameterizedTest
    @CsvSource(
            delimiter = '|',
            value = {"[[:ALPHA:]]", "[\\d]", "[a&&b]", "(?i)a", "a]", "[ab", "a{", "*a"})
    void rejectsPatternsWithoutAnExactTranslation(String pattern) {
        assertThrows(UnsupportedOperationException.class, () -> SimilarToUnparse.regex(pattern, null, Flavor.RE2));
        assertThrows(UnsupportedOperationException.class, () -> SimilarToUnparse.regex(pattern, null, Flavor.POSTGRES));
    }

    /** The RE2 translation, read as a Java pattern, matches as Calcite does. */
    @Test
    void translationMatchesLikeCalcite() {
        Pattern p = Pattern.compile(SimilarToUnparse.regex("a\\_b%", null, Flavor.RE2));
        assertTrue(p.matcher("a\\xb\nmore").matches());
        assertTrue(!p.matcher("a_b").matches());
        assertTrue(!p.matcher("a\\\rb").matches());
    }

    @Test
    void duckDbWritesRegexpFullMatch() throws Exception {
        for (SqlDialect dialect : new SqlDialect[] {OssieSqlDialects.DUCKDB, OssieSqlDialects.DUCKDB_LEGACY}) {
            assertEquals("REGEXP_FULL_MATCH(\"A\", 'a\\\\_')", unparse("a SIMILAR TO 'a\\!_' ESCAPE '!'", dialect));
            assertEquals("NOT REGEXP_FULL_MATCH(\"A\", 'x(?s:.*)')", unparse("a NOT SIMILAR TO 'x%'", dialect));
            assertThrows(UnsupportedOperationException.class, () -> unparse("a SIMILAR TO b", dialect));
        }
    }

    @Test
    void postgresWritesAnAnchoredRegularExpressionMatch() throws Exception {
        SqlDialect dialect = OssieSqlDialects.postgresNoLikeEscape(PostgresqlSqlDialect.DEFAULT_CONTEXT);
        assertEquals("\"A\" ~ '^(?:a\\\\.*)$'", unparse("a SIMILAR TO 'a\\%'", dialect));
        assertEquals("\"A\" !~ '^(?:a_)$'", unparse("a NOT SIMILAR TO 'a!_' ESCAPE '!'", dialect));
        assertThrows(UnsupportedOperationException.class, () -> unparse("a SIMILAR TO b", dialect));
    }

    private static String unparse(String expression, SqlDialect dialect) throws Exception {
        SqlNode node = SqlParser.create(expression).parseExpression();
        return node.toSqlString(dialect).getSql();
    }
}
