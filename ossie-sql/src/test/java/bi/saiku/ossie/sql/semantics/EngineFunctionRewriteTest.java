/*
 *   Copyright 2026 Spicule Ltd
 *   Apache License, Version 2.0.
 */
package bi.saiku.ossie.sql.semantics;

import static bi.saiku.ossie.sql.OssieSql2026Rewriter.TargetEngine.DUCKDB;
import static bi.saiku.ossie.sql.OssieSql2026Rewriter.TargetEngine.H2;
import static bi.saiku.ossie.sql.OssieSql2026Rewriter.TargetEngine.MYSQL;
import static bi.saiku.ossie.sql.OssieSql2026Rewriter.TargetEngine.OTHER;
import static bi.saiku.ossie.sql.OssieSql2026Rewriter.TargetEngine.POSTGRES;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import bi.saiku.ossie.sql.OssieSql2026Rewriter;
import bi.saiku.ossie.sql.OssieSql2026Rewriter.TargetEngine;
import bi.saiku.ossie.sql.internal.OssieSqlDialects;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.apache.calcite.sql.SqlDialect;
import org.apache.calcite.sql.dialect.MysqlSqlDialect;
import org.apache.calcite.sql.dialect.PostgresqlSqlDialect;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

/**
 * Engine-specific rewrites of MySQL true division, the {@code DAYOFWEEK(d)} function form and
 * {@code DATE_TRUNC(part, d)} (core-spec/expression_language.md, "Numeric Semantics", "Date Part
 * Extraction", "Date Truncation"): the SQL Calcite pushes down to each warehouse, and the H2 forms
 * executed on H2.
 */
class EngineFunctionRewriteTest {

    private static final SqlDialect PG = PostgresqlSqlDialect.DEFAULT;
    private static final SqlDialect MY = MysqlSqlDialect.DEFAULT;
    private static final SqlDialect DUCK = OssieSqlDialects.DUCKDB;

    private static ScottH2 scott;

    @BeforeAll
    static void setUp() throws Exception {
        scott = new ScottH2();
        // 1: Sunday; 2: Sunday in ISO week 1 of 2025; 3: Tuesday in ISO week 1 of 2025; 4: a timestamp.
        scott.warehouse(
                "CREATE TABLE WIDE (ID INT PRIMARY KEY, D DATE, TS TIMESTAMP)",
                "INSERT INTO WIDE VALUES (1, DATE '2024-06-16', TIMESTAMP '2024-08-17 13:45:30.25'),"
                        + " (2, DATE '2025-01-05', NULL), (3, DATE '2024-12-31', NULL)");
    }

    @AfterAll
    static void tearDown() throws Exception {
        if (scott != null) scott.close();
    }

    private static String pushed(String ossieSql, TargetEngine engine, SqlDialect dialect) {
        return PushdownSql.select(OssieSql2026Rewriter.rewrite(ossieSql, engine), dialect);
    }

    private static List<String> column(String expression, TargetEngine target) throws Exception {
        List<String> out = new ArrayList<>();
        for (var row : scott.select(Map.of("R", expression), "wide", "ORDER BY \"ID\"", target)) {
            Object v = row.get("R");
            out.add(v == null ? "null" : v.toString());
        }
        return out;
    }

    // ---- MySQL true division keeps six decimal places before div_precision_increment ----------

    @Test
    void mysqlTrueDivisionWidensTheDividendToSixDecimalPlaces() {
        assertEquals("SELECT CAST(`A` AS DECIMAL(17, 6)) / `B` AS `R` FROM `T`", pushed("A / B", MYSQL, MY));
        assertEquals("SELECT CAST(`BI` AS DECIMAL(26, 6)) / `B` AS `R` FROM `T`", pushed("BI / B", MYSQL, MY));
        assertEquals("SELECT CAST(`DX` AS DECIMAL(17, 9)) / `B` AS `R` FROM `T`", pushed("DX / B", MYSQL, MY));
        assertEquals("SELECT `X` / `B` AS `R` FROM `T`", pushed("X / B", MYSQL, MY));
    }

    @Test
    void otherEnginesKeepTheirTrueDivision() {
        assertEquals("SELECT CAST(\"A\" AS DECIMAL(12, 1)) / \"B\" AS \"R\" FROM \"T\"", pushed("A / B", POSTGRES, PG));
        // DuckDB divides DECIMALs in DOUBLE; the quotient is computed exactly instead (NumericUnparse)
        assertExactDuckDbQuotient(pushed("A / B", DUCKDB, DUCK), "CAST(\"A\" AS DECIMAL(12, 1))");
    }

    /**
     * {@code sql} computes its quotient of {@code dividend} in HUGEINT integer division, inside a
     * lambda that names the operands, so the dividend is written once, and a zero divisor fails
     * through the division guard around it.
     */
    static void assertExactDuckDbQuotient(String sql, String dividend) {
        String digits = "CAST(CAST(" + dividend + " AS DECIMAL(38, ";
        assertTrue(sql.contains("list_transform([struct_pack(n := " + digits), sql);
        assertEquals(sql.indexOf(dividend), sql.lastIndexOf(dividend), "dividend written once: " + sql);
        assertEquals(sql.indexOf(" // "), sql.lastIndexOf(" // "), "one HUGEINT division: " + sql);
        assertTrue(sql.contains("COALESCE(list_transform("), sql);
        assertTrue(sql.contains("THEN error('Division by zero') END)"), sql);
    }

    // ---- DAYOFWEEK(d) is the ISO day number, like EXTRACT(DAYOFWEEK FROM d) --------------------

    @Test
    void dayOfWeekFunctionIsIsoOnEveryKnownEngine() {
        assertEquals("SELECT EXTRACT(ISODOW FROM \"D1\") AS \"R\" FROM \"T\"", pushed("DAYOFWEEK(D1)", POSTGRES, PG));
        assertEquals("SELECT EXTRACT(ISODOW FROM \"D1\") AS \"R\" FROM \"T\"", pushed("dayofweek(D1)", DUCKDB, DUCK));
        assertEquals("SELECT MOD(DAYOFWEEK(`D1`) + 5, 7) + 1 AS `R` FROM `T`", pushed("DAYOFWEEK(D1)", MYSQL, MY));
        assertTrue(OssieSql2026Rewriter.rewrite("DAYOFWEEK(D1)", H2).contains("ISODOW"));
    }

    @Test
    void dayOfWeekFunctionIsRejectedOnAnUnknownEngine() {
        assertThrows(IllegalArgumentException.class, () -> OssieSql2026Rewriter.rewrite("DAYOFWEEK(D1)", OTHER));
    }

    @Test
    void dayOfWeekFunctionOnH2CountsSundayAsSeven() throws Exception {
        assertEquals(List.of("7", "7", "2"), column("DAYOFWEEK(d)", H2));
    }

    // ---- DATE_TRUNC(part, d) -------------------------------------------------------------------

    @Test
    void dateTruncPushesDownAsDateTruncOnPostgresAndTimeBucketOnDuckDb() {
        assertEquals(
                "SELECT DATE_TRUNC('MONTH', \"D1\") AS \"R\" FROM \"T\"",
                pushed("DATE_TRUNC('month', D1)", POSTGRES, PG));
        // The Monday form DATE_TRUNC('week') expands to is written as the warehouse's own week
        // truncation by Ossie's dialects (WeekStart).
        assertEquals(
                "SELECT DATE_TRUNC('WEEK', \"D1\") AS \"R\" FROM \"T\"",
                pushed(
                        "DATE_TRUNC('week', D1)",
                        POSTGRES,
                        OssieSqlDialects.postgres(PostgresMetaData.forProduct("PostgreSQL"))));
        assertEquals(
                "SELECT TIME_BUCKET(INTERVAL '7 days', \"D1\") AS \"R\" FROM \"T\"",
                pushed("DATE_TRUNC('week', D1)", DUCKDB, DUCK));
        assertEquals(
                "SELECT TIME_BUCKET(INTERVAL '3 months', \"D1\") AS \"R\" FROM \"T\"",
                pushed("DATE_TRUNC('QUARTER', D1)", DUCKDB, DUCK));
        assertEquals(
                "SELECT TIME_BUCKET(INTERVAL '1 hour', \"TS1\") AS \"R\" FROM \"T\"",
                pushed("DATE_TRUNC('hour', TS1)", DUCKDB, DUCK));
    }

    @Test
    void dateTruncOnMysqlUsesIsoWeeksAndAQuarterFromTheYear() {
        assertEquals(
                "SELECT DATE_FORMAT(`D1`, '%Y-%m-01') AS `R` FROM `T`", pushed("DATE_TRUNC('month', D1)", MYSQL, MY));
        SqlDialect ossieMysql = OssieSqlDialects.forJdbcUrl("jdbc:mysql://h/db", "0.3.0.dev0")
                .create(PostgresMetaData.forProduct("MySQL"));
        assertEquals(
                "SELECT STR_TO_DATE(DATE_FORMAT(\"D1\" , '%x%v-1'), '%x%v-%w') AS \"R\" FROM \"T\"",
                pushed("DATE_TRUNC('week', D1)", MYSQL, ossieMysql));
        String quarter = pushed("DATE_TRUNC('quarter', D1)", MYSQL, MY);
        assertTrue(quarter.contains("DATE_FORMAT(`D1`, '%Y-01-01') + INTERVAL '3' MONTH"), quarter);
    }

    @Test
    void dateTruncOnH2UsesIsoWeeks() {
        assertEquals(
                "SELECT DATE_TRUNC('ISO_WEEK', \"D1\") AS \"R\" FROM \"T\"",
                pushed("DATE_TRUNC('week', D1)", H2, OssieSqlDialects.H2));
    }

    @Test
    void dateTruncOfDatesOnH2() throws Exception {
        assertEquals(List.of("2024-06-10", "2024-12-30", "2024-12-30"), column("DATE_TRUNC('week', d)", H2));
        assertEquals(List.of("2024-06-01", "2025-01-01", "2024-12-01"), column("DATE_TRUNC('month', d)", H2));
        assertEquals(List.of("2024-04-01", "2025-01-01", "2024-10-01"), column("DATE_TRUNC('quarter', d)", H2));
        assertEquals(List.of("2024-01-01", "2025-01-01", "2024-01-01"), column("DATE_TRUNC('year', d)", H2));
        assertEquals(List.of("2024-06-16", "2025-01-05", "2024-12-31"), column("DATE_TRUNC('day', d)", H2));
    }

    @Test
    void dateTruncOfTimestampsOnH2() throws Exception {
        assertEquals(
                "2024-08-17 13:00:00.0", column("DATE_TRUNC('hour', ts)", H2).get(0));
        assertEquals(
                "2024-08-17 13:45:00.0", column("DATE_TRUNC('minute', ts)", H2).get(0));
        assertEquals(
                "2024-08-17 13:45:30.0", column("DATE_TRUNC('second', ts)", H2).get(0));
    }

    @Test
    void dateTruncOfAnExpressionOnH2() throws Exception {
        assertEquals(
                "2024-08-17 14:00:00.0",
                column("DATE_TRUNC('hour', ts + INTERVAL '1' HOUR)", H2).get(0));
        assertEquals(
                "2024-08-17 00:00:00.0",
                column("DATE_TRUNC('day', ts - INTERVAL '1' HOUR)", H2).get(0));
    }

    /** An operand ending in an interval literal must not merge with the unit ({@code DAY TO HOUR}). */
    @Test
    void dateTruncOfAnOperandEndingInAnIntervalOnH2() throws Exception {
        assertEquals(
                "2024-08-19 13:00:00.0",
                column("DATE_TRUNC('hour', ts + INTERVAL '2' DAY)", H2).get(0));
        assertEquals(
                "2025-08-01 00:00:00.0",
                column("DATE_TRUNC('month', ts + INTERVAL '1' YEAR)", H2).get(0));
    }

    @Test
    void mysqlQuarterOfAnOperandEndingInAnInterval() {
        String quarter = pushed("DATE_TRUNC('quarter', D1 + INTERVAL '2' DAY)", MYSQL, MY);
        assertTrue(
                quarter.contains("DATE_FORMAT((`D1` + INTERVAL '2' DAY), '%Y-01-01') + INTERVAL '3' MONTH"), quarter);
    }

    @Test
    void mysqlQuarterFormComputesTheQuarterStart() throws Exception {
        // The MySQL quarter expansion (a CASE over the year's start) evaluated on H2.
        assertEquals(List.of("2024-04-01", "2025-01-01", "2024-10-01"), column("DATE_TRUNC('quarter', d)", MYSQL));
    }

    @Test
    void dateTruncRejectsUnsupportedParts() {
        var e = assertThrows(
                IllegalArgumentException.class,
                () -> OssieSql2026Rewriter.rewrite("DATE_TRUNC('fortnight', D1)", POSTGRES));
        assertTrue(e.getMessage().contains("fortnight"), e.getMessage());
        assertThrows(IllegalArgumentException.class, () -> OssieSql2026Rewriter.rewrite("DATE_TRUNC(S, D1)", POSTGRES));
        assertThrows(IllegalArgumentException.class, () -> OssieSql2026Rewriter.rewrite("DATE_TRUNC('month')", H2));
    }

    @Test
    void dateTruncWeekIsRejectedOnAnUnknownEngineButCalendarPartsAreNot() {
        assertThrows(
                IllegalArgumentException.class, () -> OssieSql2026Rewriter.rewrite("DATE_TRUNC('week', D1)", OTHER));
        assertFalse(
                OssieSql2026Rewriter.rewrite("DATE_TRUNC('month', D1)", OTHER).contains("DATE_TRUNC"));
    }
}
