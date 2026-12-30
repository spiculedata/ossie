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
import java.util.List;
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
    void roundIsKeptForKnownEnginesWhoseDialectsRoundHalfAwayFromZero() {
        for (TargetEngine engine : List.of(POSTGRES, MYSQL, DUCKDB, H2)) {
            String rewritten = OssieSql2026Rewriter.rewrite("ROUND(X, 2)", engine);
            assertTrue(rewritten.startsWith("ROUND(") && !rewritten.contains("SIGN("), engine + ": " + rewritten);
        }
    }

    @Test
    void roundIsExpandedOnOtherEngines() {
        String rewritten = OssieSql2026Rewriter.rewrite("ROUND(X, 2)", TargetEngine.OTHER);
        assertFalse(rewritten.contains("ROUND("), rewritten);
        assertTrue(rewritten.contains("SIGN(\"X\")"), rewritten);
        String unscaled = OssieSql2026Rewriter.rewrite("ROUND(X)", TargetEngine.OTHER);
        assertTrue(unscaled.contains("FLOOR(ABS(\"X\") * 1)"), unscaled);
    }

    @Test
    void negativeScaleUsesAnExactFractionalFactor() {
        String rewritten = OssieSql2026Rewriter.rewrite("ROUND(X, -2)", TargetEngine.OTHER);
        assertTrue(rewritten.contains("0.01"), rewritten);
    }

    /** Postgres rounds the DOUBLE's shortest decimal text as a numeric, written once (NumericUnparse). */
    @Test
    void postgresRoundsADoubleAsNumeric() {
        SqlDialect pg = OssieSqlDialects.postgres(PostgresMetaData.create());
        assertEquals(
                "SELECT CAST(ROUND(CAST(CAST(\"X\" AS TEXT) AS NUMERIC), 2) AS DOUBLE PRECISION) AS \"R\" FROM \"T\"",
                pushed("ROUND(X, 2)", POSTGRES, pg));
        assertEquals(
                "SELECT CAST(ROUND(CAST(CAST(\"X\" AS TEXT) AS NUMERIC)) AS DOUBLE PRECISION) AS \"R\" FROM \"T\"",
                pushed("ROUND(X)", POSTGRES, pg));
        // a DECIMAL already rounds half away from zero
        assertEquals("SELECT ROUND(\"DX\", 1) AS \"R\" FROM \"T\"", pushed("ROUND(DX, 1)", POSTGRES, pg));
    }

    /**
     * MySQL rounds a DOUBLE column as DECIMAL(65, 30), testing the ranges that cast cannot hold; a
     * compound operand is written once, failing where it cannot be exact (MySqlRound).
     */
    @Test
    void mysqlRoundsADoubleAsDecimal() {
        SqlDialect my = OssieSqlDialects.forJdbcUrl("jdbc:mysql://h/db", "0.3.0.dev0")
                .create(PostgresMetaData.forProduct("MySQL"));
        assertEquals(
                "SELECT CASE WHEN ABS(\"X\") >= 1E14 THEN \"X\" ELSE ROUND(CAST(\"X\" AS DECIMAL(65, 30)), 2) END AS \"R\""
                        + " FROM \"T\"",
                pushed("ROUND(X, 2)", MYSQL, my));
        String compound = pushed("ROUND(X * 2, 2)", MYSQL, my);
        assertTrue(compound.contains(" AS DECIMAL(65, 30)), 2) * POWER(2, 908) / POWER(2, 908) AS "), compound);
        // no exact form past 12 places for a compound operand: an expression that fails, with that message
        String tooMany = pushed("ROUND(X * 2, 13)", MYSQL, my);
        assertTrue(
                tooMany.contains("IF(~0 + CHAR_LENGTH(CONCAT('ROUND of a DOUBLE to more than 12 decimal places"),
                tooMany);
    }

    /**
     * DuckDB rounds a DOUBLE with its own ROUND where that is exact, and otherwise as a DECIMAL
     * that holds it exactly; a compound operand is named in a lambda, so it is written once.
     */
    @Test
    void duckDbRoundsADoubleAsDecimal() {
        String sql = pushed("ROUND(X, 2)", DUCKDB, DUCK);
        assertTrue(sql.startsWith("SELECT CASE WHEN \"X\" IS NULL THEN \"X\" WHEN ABS(\"X\") * 1E2 < 1E15"), sql);
        assertTrue(sql.contains("THEN ROUND(\"X\", 2) + 0E0 "), sql);
        assertTrue(
                sql.contains(
                        "CAST(CAST(ROUND(CAST(CAST(\"X\" AS VARCHAR) AS DECIMAL(38, 20)), 2) AS VARCHAR) AS DOUBLE)"),
                sql);
        String compound = pushed("ROUND(X * 2, 2)", DUCKDB, DUCK);
        assertTrue(compound.startsWith("SELECT list_transform([\"X\" * 2"), compound);
        assertEquals(compound.indexOf("\"X\""), compound.lastIndexOf("\"X\""), compound);
        assertTrue(OssieSql2026Rewriter.rewrite("ROUND(X, 2)", H2).startsWith("ROUND("));
    }

    // ---- '/' is true division -----------------------------------------------------------------

    @Test
    void integerDivisionBecomesDecimalDivisionOnEveryEngine() {
        assertEquals("SELECT CAST(\"A\" AS DECIMAL(12, 1)) / \"B\" AS \"R\" FROM \"T\"", pushed("A / B", POSTGRES, PG));
        // MySQL: a scale-6 dividend, for its div_precision_increment (EngineFunctionRewriteTest).
        assertEquals("SELECT CAST(`A` AS DECIMAL(17, 6)) / `B` AS `R` FROM `T`", pushed("A / B", MYSQL, MY));
        // DuckDB: an exact HUGEINT quotient, as it divides DECIMALs in DOUBLE (NumericUnparse)
        EngineFunctionRewriteTest.assertExactDuckDbQuotient(
                pushed("A / B", DUCKDB, DUCK), "CAST(\"A\" AS DECIMAL(12, 1))");
    }

    @Test
    void bigintDividendWidensWithoutOverflowUnderTheEngineTypeSystem() {
        String expected = "SELECT CAST(\"BI\" AS DECIMAL(21, 1)) / \"B\" AS \"R\" FROM \"T\"";
        EngineFunctionRewriteTest.assertExactDuckDbQuotient(
                pushed("BI / B", DUCKDB, DUCK), "CAST(\"BI\" AS DECIMAL(21, 1))");
        // Postgres: the dividend gets the quotient's scale, so the quotient keeps it (NumericUnparse)
        assertEquals(
                "SELECT CAST(\"BI\" AS DECIMAL(21, 1)) * 1.000000000000 / \"B\" AS \"R\" FROM \"T\"",
                pushed("BI / B", POSTGRES, OssieSqlDialects.postgres(PostgresMetaData.create())));
        // H2: as Postgres, as H2 gives a quotient only a few more places than its dividend
        assertEquals(
                "SELECT CAST(\"BI\" AS DECIMAL(21, 1)) * 1.000000000000 / \"B\" AS \"R\" FROM \"T\"",
                pushed("BI / B", H2, OssieSqlDialects.H2));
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
