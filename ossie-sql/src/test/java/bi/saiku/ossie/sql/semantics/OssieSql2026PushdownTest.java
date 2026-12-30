/*
 *   Copyright 2026 Spicule Ltd
 *   Apache License, Version 2.0.
 */
package bi.saiku.ossie.sql.semantics;

import static bi.saiku.ossie.sql.OssieSql2026Rewriter.TargetEngine.DUCKDB;
import static bi.saiku.ossie.sql.OssieSql2026Rewriter.TargetEngine.H2;
import static bi.saiku.ossie.sql.OssieSql2026Rewriter.TargetEngine.MYSQL;
import static bi.saiku.ossie.sql.OssieSql2026Rewriter.TargetEngine.POSTGRES;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import bi.saiku.ossie.sql.OssieSql2026Rewriter;
import bi.saiku.ossie.sql.OssieSql2026Rewriter.TargetEngine;
import bi.saiku.ossie.sql.internal.OssieMysqlSqlDialect;
import bi.saiku.ossie.sql.internal.OssieSqlDialects;
import java.sql.DatabaseMetaData;
import org.apache.calcite.config.NullCollation;
import org.apache.calcite.sql.SqlDialect;
import org.apache.calcite.sql.SqlDialectFactoryImpl;
import org.apache.calcite.sql.dialect.MysqlSqlDialect;
import org.apache.calcite.sql.dialect.PostgresqlSqlDialect;
import org.apache.calcite.sql.type.SqlTypeName;
import org.junit.jupiter.api.Test;

/**
 * Asserts the SQL Calcite actually pushes down to Postgres, MySQL and DuckDB for each
 * OSSIE_SQL_2026 semantic that engines disagree on (core-spec/expression_language.md, "Numeric
 * Semantics", "Date Difference", "Alternative Extraction Syntax", "Comparison Functions", "Window
 * ORDER BY NULL Placement"). The expectations were taken from Calcite 1.41's unparse, not assumed.
 */
class OssieSql2026PushdownTest {

    private static final SqlDialect PG = PostgresqlSqlDialect.DEFAULT;
    private static final SqlDialect MY = MysqlSqlDialect.DEFAULT;
    private static final SqlDialect DUCK = OssieSqlDialects.DUCKDB;

    private static String pushed(String ossieSql, TargetEngine engine, SqlDialect dialect) {
        return PushdownSql.select(OssieSql2026Rewriter.rewrite(ossieSql, engine), dialect);
    }

    // ---- ROUND: half away from zero -----------------------------------------------------------

    @Test
    void roundIsExpandedOnPostgresBecauseDoubleRoundIsHalfEvenAndHasNoScaleForm() {
        String sql = pushed("ROUND(X, 2)", POSTGRES, PG);
        assertFalse(sql.contains("ROUND("), sql);
        assertTrue(sql.contains("SIGN(\"X\")"), sql);
        assertTrue(sql.contains("FLOOR(ABS(\"X\") * 100)"), sql);
        assertTrue(sql.contains(">= 0.5") || sql.contains(">= 5E-1"), sql);
    }

    @Test
    void roundIsExpandedOnMysqlBecauseApproximateRoundFollowsTheCLibrary() {
        String sql = pushed("ROUND(DX, 1)", MYSQL, MY);
        assertFalse(sql.contains("ROUND("), sql);
        assertTrue(sql.contains("SIGN(`DX`)"), sql);
    }

    @Test
    void roundWithoutScaleUsesFactorOne() {
        String sql = pushed("ROUND(X)", POSTGRES, PG);
        assertFalse(sql.contains("ROUND("), sql);
        assertTrue(sql.contains("FLOOR(ABS(\"X\")"), sql);
    }

    @Test
    void negativeScaleUsesAnExactFractionalFactor() {
        String rewritten = OssieSql2026Rewriter.rewrite("ROUND(X, -2)", POSTGRES);
        assertTrue(rewritten.contains("0.01"), rewritten);
    }

    @Test
    void roundIsNativeOnDuckDbAndH2WhichAlreadyRoundHalfAwayFromZero() {
        assertEquals("SELECT ROUND(\"X\", 2) AS \"R\" FROM \"T\"", pushed("ROUND(X, 2)", DUCKDB, DUCK));
        assertTrue(OssieSql2026Rewriter.rewrite("ROUND(X, 2)", H2).startsWith("ROUND("));
    }

    // ---- '/' is true division -----------------------------------------------------------------

    @Test
    void integerDivisionBecomesDecimalDivisionOnEveryEngine() {
        assertEquals("SELECT CAST(\"A\" AS DECIMAL(12, 1)) / \"B\" AS \"R\" FROM \"T\"", pushed("A / B", POSTGRES, PG));
        // MySQL: a scale-6 dividend, for its div_precision_increment (EngineFunctionRewriteTest).
        assertEquals("SELECT CAST(`A` AS DECIMAL(17, 6)) / `B` AS `R` FROM `T`", pushed("A / B", MYSQL, MY));
        // DuckDB divides by zero without an error, so the divisor is guarded (ArithmeticUnparse)
        assertEquals(
                "SELECT COALESCE((CAST(\"A\" AS DECIMAL(12, 1))) / NULLIF((\"B\"), 0), CASE WHEN (\"A\") IS NOT NULL"
                        + " AND (\"B\") IS NOT NULL THEN error('Division by zero') END) AS \"R\" FROM \"T\"",
                pushed("A / B", DUCKDB, DUCK));
    }

    @Test
    void bigintDividendWidensWithoutOverflowUnderTheEngineTypeSystem() {
        String expected = "SELECT CAST(\"BI\" AS DECIMAL(21, 1)) / \"B\" AS \"R\" FROM \"T\"";
        assertEquals(
                "SELECT COALESCE((CAST(\"BI\" AS DECIMAL(21, 1))) / NULLIF((\"B\"), 0), CASE WHEN (\"BI\") IS NOT NULL"
                        + " AND (\"B\") IS NOT NULL THEN error('Division by zero') END) AS \"R\" FROM \"T\"",
                pushed("BI / B", DUCKDB, DUCK));
        assertEquals(expected, pushed("BI / B", POSTGRES, OssieSqlDialects.postgres(PostgresMetaData.create())));
        assertEquals(expected, pushed("BI / B", H2, OssieSqlDialects.H2));
    }

    @Test
    void doubleDivisionStaysDouble() {
        String sql = pushed("X / A", POSTGRES, PG);
        assertFalse(sql.contains("DECIMAL"), sql);
    }

    // ---- GREATEST / LEAST: NULL if any argument is NULL ---------------------------------------

    @Test
    void greatestBecomesNullPropagatingCase() {
        String sql = pushed("GREATEST(A, B, 3)", POSTGRES, PG);
        assertFalse(sql.contains("GREATEST"), sql);
        assertTrue(sql.startsWith("SELECT CASE WHEN \"A\" IS NULL OR \"B\" IS NULL"), sql);
    }

    @Test
    void leastBecomesNullPropagatingCaseOnDuckDb() {
        String sql = pushed("LEAST(A, B)", DUCKDB, DUCK);
        assertEquals(
                "SELECT CASE WHEN \"A\" IS NULL OR \"B\" IS NULL THEN NULL WHEN \"A\" <= \"B\" THEN \"A\" ELSE \"B\" END"
                        + " AS \"R\" FROM \"T\"",
                sql);
    }

    // ---- DAYOFWEEK: ISO 8601 (Monday 1 .. Sunday 7) -------------------------------------------

    @Test
    void dayOfWeekUsesIsodowOnPostgresAndDuckDb() {
        assertEquals(
                "SELECT EXTRACT(ISODOW FROM \"D1\") AS \"R\" FROM \"T\"",
                pushed("EXTRACT(DAYOFWEEK FROM D1)", POSTGRES, PG));
        assertEquals(
                "SELECT EXTRACT(ISODOW FROM \"D1\") AS \"R\" FROM \"T\"",
                pushed("DATE_PART('dayofweek', D1)", DUCKDB, DUCK));
    }

    @Test
    void dayOfWeekShiftsMysqlSundayFirstNumbering() {
        assertEquals(
                "SELECT MOD(DAYOFWEEK(`D1`) + 5, 7) + 1 AS `R` FROM `T`",
                pushed("EXTRACT(DAYOFWEEK FROM D1)", MYSQL, MY));
    }

    @Test
    void otherDatePartsBecomeExtract() {
        assertEquals(
                "SELECT EXTRACT(YEAR FROM \"D1\") AS \"R\" FROM \"T\"", pushed("DATE_PART('year', D1)", POSTGRES, PG));
    }

    // ---- DATEDIFF counts boundaries crossed --------------------------------------------------

    @Test
    void dateDiffMonthUsesCalendarComponents() {
        String sql = pushed("DATEDIFF(month, D1, D2)", POSTGRES, PG);
        assertFalse(sql.contains("DATEDIFF") || sql.contains("TIMESTAMPDIFF"), sql);
        assertTrue(sql.contains("EXTRACT(MONTH FROM \"D2\")"), sql);
        assertTrue(sql.contains("EXTRACT(YEAR FROM \"D1\")"), sql);
    }

    @Test
    void dateDiffDayIsPlannableOnEveryDialect() {
        for (String part : new String[] {"year", "quarter", "month", "week", "day", "hour", "minute", "second"}) {
            String expr = "DATEDIFF(" + part + ", TS1, TS2)";
            for (TargetEngine e : TargetEngine.values()) {
                String sql = pushed(expr, e, MY);
                assertFalse(sql.toUpperCase().contains("DIFF("), sql);
            }
        }
    }

    @Test
    void dateDiffRejectsUnknownPart() {
        org.junit.jupiter.api.Assertions.assertThrows(
                IllegalArgumentException.class,
                () -> OssieSql2026Rewriter.rewrite("DATEDIFF(fortnight, D1, D2)", POSTGRES));
    }

    // ---- Default NULL placement: NULLS LAST for ASC, NULLS FIRST for DESC ---------------------

    @Test
    void duckDbDialectAddsNullsFirstForDescBecauseItsNativeDefaultIsLast() {
        assertEquals(
                "SELECT \"A\" FROM \"T\" ORDER BY \"A\" DESC NULLS FIRST",
                PushdownSql.query("SELECT A FROM T ORDER BY A DESC", DUCK));
        assertEquals("SELECT \"A\" FROM \"T\" ORDER BY \"A\"", PushdownSql.query("SELECT A FROM T ORDER BY A", DUCK));
    }

    @Test
    void postgresNativeDefaultAlreadyMatches() {
        assertEquals(
                "SELECT \"A\" FROM \"T\" ORDER BY \"A\" DESC",
                PushdownSql.query("SELECT A FROM T ORDER BY A DESC", PG));
    }

    @Test
    void mysqlGetsALeadingIsNullSortKey() {
        assertEquals(
                "SELECT `A` FROM `T` ORDER BY `A` IS NULL DESC, `A` DESC",
                PushdownSql.query("SELECT A FROM T ORDER BY A DESC", MY));
        assertEquals(
                "SELECT `A` FROM `T` ORDER BY `A` IS NULL, `A`", PushdownSql.query("SELECT A FROM T ORDER BY A", MY));
    }

    @Test
    void windowOrderByFollowsTheSameRuleOnDuckDb() {
        String sql = PushdownSql.query("SELECT LAG(A) OVER (ORDER BY B DESC) FROM T", DUCK);
        assertTrue(sql.contains("ORDER BY \"B\" DESC NULLS FIRST"), sql);
    }

    @Test
    void h2DialectEmitsExplicitPlacementBecauseH2SortsNullsLow() {
        assertEquals(
                "SELECT \"A\" FROM \"T\" ORDER BY \"A\" NULLS LAST",
                PushdownSql.query("SELECT A FROM T ORDER BY A", OssieSqlDialects.H2));
        assertEquals(
                "SELECT \"A\" FROM \"T\" ORDER BY \"A\" DESC NULLS FIRST",
                PushdownSql.query("SELECT A FROM T ORDER BY A DESC", OssieSqlDialects.H2));
    }

    // ---- Dialect selection: Ossie NULL placement only for 0.3.0.dev0 documents ---------------

    @Test
    void nullPlacementDialectsAreUsedOnlyForCurrentDocuments() throws Exception {
        assertSame(
                OssieSqlDialects.DUCKDB,
                OssieSqlDialects.forJdbcUrl("jdbc:duckdb:/x", "0.3.0.dev0").create(null));
        assertSame(
                OssieSqlDialects.DUCKDB,
                OssieSqlDialects.forJdbcUrl("jdbc:quack://h", "0.3.0.dev0").create(null));
        assertSame(
                OssieSqlDialects.H2,
                OssieSqlDialects.forJdbcUrl("jdbc:h2:mem:x", "0.3.0.dev0").create(null));
        for (String url : new String[] {"jdbc:duckdb:/x", "jdbc:quack://h"}) {
            // Legacy DuckDB: Calcite's Postgres dialect with DuckDB's real NULL order (#53) and
            // 38-digit DECIMAL casts like the connection (#35); only EXTRACT(DOW) (#36),
            // FLOOR(d TO WEEK) (#49), arithmetic (#44), some string operations (#38) and SIMILAR TO
            // (#52) are written differently
            SqlDialect legacyDuckDb =
                    OssieSqlDialects.forJdbcUrl(url, "0.2.0.dev0").create(null);
            assertSame(OssieSqlDialects.LEGACY_DUCKDB, legacyDuckDb, url);
            assertTrue(legacyDuckDb instanceof PostgresqlSqlDialect, url);
            assertEquals(NullCollation.LAST, legacyDuckDb.getNullCollation(), url);
            assertEquals(38, legacyDuckDb.getTypeSystem().getMaxPrecision(SqlTypeName.DECIMAL), url);
        }
        for (String[] legacy : new String[][] {{"jdbc:h2:mem:x", "H2"}, {"jdbc:postgresql://h/db", "PostgreSQL"}}) {
            // Legacy documents keep what Calcite's auto-detection builds; only LIKE, date parts, arithmetic and
            // some string operations are written differently.
            DatabaseMetaData metaData = PostgresMetaData.forProduct(legacy[1]);
            SqlDialect stock = SqlDialectFactoryImpl.INSTANCE.create(metaData);
            SqlDialect dialect =
                    OssieSqlDialects.forJdbcUrl(legacy[0], "0.2.0.dev0").create(metaData);
            assertTrue(stock.getClass().isInstance(dialect), legacy[1]);
            assertEquals(stock.getNullCollation(), dialect.getNullCollation(), legacy[1]);
            // DECIMAL casts allow 38 digits, as the legacy connection's type system does
            assertEquals(38, dialect.getTypeSystem().getMaxPrecision(SqlTypeName.DECIMAL), legacy[1]);
            assertEquals(
                    stock.getTypeSystem().getDefaultPrecision(SqlTypeName.DECIMAL),
                    dialect.getTypeSystem().getDefaultPrecision(SqlTypeName.DECIMAL),
                    legacy[1]);
        }
        assertTrue(
                OssieSqlDialects.forJdbcUrl("jdbc:mysql://h/db", "0.3.0.dev0")
                                .create(PostgresMetaData.forProduct("MySQL"))
                        instanceof OssieMysqlSqlDialect);
        assertTrue(
                OssieSqlDialects.forJdbcUrl("jdbc:postgresql://h/db", "0.3.0.dev0")
                                .create(PostgresMetaData.create())
                        instanceof PostgresqlSqlDialect);
    }

    // ---- Engine detection --------------------------------------------------------------------

    @Test
    void engineFromJdbcUrl() {
        assertEquals(POSTGRES, TargetEngine.fromJdbcUrl("jdbc:postgresql://h/db"));
        assertEquals(DUCKDB, TargetEngine.fromJdbcUrl("jdbc:duckdb:/tmp/x.db"));
        assertEquals(DUCKDB, TargetEngine.fromJdbcUrl("jdbc:quack://h"));
        assertEquals(MYSQL, TargetEngine.fromJdbcUrl("jdbc:mysql://h/db"));
        assertEquals(MYSQL, TargetEngine.fromJdbcUrl("jdbc:mariadb://h/db"));
        assertEquals(H2, TargetEngine.fromJdbcUrl("jdbc:h2:mem:x"));
        assertEquals(TargetEngine.OTHER, TargetEngine.fromJdbcUrl("jdbc:snowflake://x"));
        assertEquals(TargetEngine.OTHER, TargetEngine.fromJdbcUrl(null));
    }
}
