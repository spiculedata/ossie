/*
 *   Copyright 2026 Spicule Ltd
 *   Apache License, Version 2.0.
 */
package bi.saiku.ossie.sql.semantics;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

/**
 * Scalar OSSIE_SQL_2026 semantics executed on H2 through {@link bi.saiku.ossie.sql.OssieEngine}.
 *
 * <p>Cases marked "Ported from" reproduce the expected results of an upstream Apache Ossie
 * compliance case (apache/ossie, compliance/query/*.ost at commit
 * ea92bb72733e9adf9ec3b1be3b213986422ad3df) over the same SCOTT data; the upstream cases run on
 * DuckDB through a view expander, here the query runs through our rewriter and Calcite pushdown.
 * Cases marked "Spec example" come from core-spec/expression_language.md at the same commit.
 */
class OssieSql2026H2QueryTest {

    private static ScottH2 scott;

    @BeforeAll
    static void setUp() throws Exception {
        scott = new ScottH2();
    }

    @AfterAll
    static void tearDown() throws Exception {
        if (scott != null) scott.close();
    }

    private static Map<String, String> items(String... aliasExprPairs) {
        Map<String, String> m = new LinkedHashMap<>();
        for (int i = 0; i < aliasExprPairs.length; i += 2) m.put(aliasExprPairs[i], aliasExprPairs[i + 1]);
        return m;
    }

    /** Column values, numbers normalised to BigDecimal without trailing zeros, for comparison. */
    private static List<Object> column(List<Map<String, Object>> rows, String col) {
        List<Object> out = new ArrayList<>();
        for (Map<String, Object> r : rows) out.add(normalise(r.get(col)));
        return out;
    }

    private static Object normalise(Object v) {
        if (v instanceof Number n) return new BigDecimal(n.toString()).stripTrailingZeros();
        return v == null ? null : v.toString();
    }

    private static List<Object> nums(String... values) {
        List<Object> out = new ArrayList<>();
        for (String v : values) out.add(v == null ? null : new BigDecimal(v).stripTrailingZeros());
        return out;
    }

    // Ported from greatest_least_null.ost, first query.
    @Test
    void greatestAndLeastAreNullIfAnyArgumentIsNull() throws Exception {
        var rows = scott.select(
                items("ENAME", "ename", "G", "GREATEST(sal, comm)", "L", "LEAST(sal, comm)"),
                "emp",
                "WHERE \"DEPTNO\" = 30 ORDER BY \"ENAME\"");
        assertEquals(Arrays.asList("ALLEN", "BLAKE", "JAMES", "MARTIN", "TURNER", "WARD"), column(rows, "ENAME"));
        assertEquals(nums("1600", null, null, "1400", "1500", "1250"), column(rows, "G"));
        assertEquals(nums("300", null, null, "1250", "0", "500"), column(rows, "L"));
    }

    // Ported from greatest_least_null.ost, second query.
    @Test
    void greatestAndLeastWithThreeArguments() throws Exception {
        var rows = scott.select(
                items(
                        "G_FIRST", "GREATEST(comm, sal)",
                        "G3", "GREATEST(sal, comm, 1000)",
                        "L3", "LEAST(comm, sal, 1000)"),
                "emp",
                "WHERE \"DEPTNO\" = 30 ORDER BY \"ENAME\"");
        assertEquals(nums("1600", null, null, "1400", "1500", "1250"), column(rows, "G_FIRST"));
        assertEquals(nums("1600", null, null, "1400", "1500", "1250"), column(rows, "G3"));
        assertEquals(nums("300", null, null, "1000", "0", "500"), column(rows, "L3"));
    }

    // Ported from greatest_least_null.ost, third query.
    @Test
    void countOfGreatestSkipsRowsWithANullArgument() throws Exception {
        var rows = scott.select(
                items("G_COUNT", "COUNT(GREATEST(sal, comm))", "L_COUNT", "COUNT(LEAST(sal, comm))"), "emp", "");
        assertEquals(nums("4"), column(rows, "G_COUNT"));
        assertEquals(nums("4"), column(rows, "L_COUNT"));
    }

    // Ported from integer_true_division.ost, first query.
    @Test
    void negatedIntegerOverIntegerIsTrueDivision() throws Exception {
        var rows = scott.select(items("R", "-deptno / 8"), "dept", "ORDER BY \"DEPTNO\"");
        assertEquals(nums("-1.25", "-2.5", "-3.75", "-5"), column(rows, "R"));
    }

    // Ported from integer_true_division.ost, second query.
    @Test
    void shiftedIntegerOverIntegerIsTrueDivision() throws Exception {
        var rows = scott.select(items("R", "(CAST(deptno AS INTEGER) - 25) / 4"), "dept", "ORDER BY \"DEPTNO\"");
        assertEquals(nums("-3.75", "-1.25", "1.25", "3.75"), column(rows, "R"));
    }

    // Ported from integer_true_division.ost, third and fourth queries.
    @Test
    void integerLiteralsDivideTruly() throws Exception {
        var rows = scott.select(
                items("NEG", "-5 / 2", "POS", "7 / 2", "TYPED", "CAST(-7 AS INTEGER) / CAST(2 AS INTEGER)"),
                "dept",
                "WHERE \"DEPTNO\" = 10");
        assertEquals(nums("-2.5"), column(rows, "NEG"));
        assertEquals(nums("3.5"), column(rows, "POS"));
        assertEquals(nums("-3.5"), column(rows, "TYPED"));
    }

    // Ported from numeric_semantics.ost, first query.
    @Test
    void roundOfDecimalQuotientBreaksTiesAwayFromZero() throws Exception {
        var rows = scott.select(
                items("H", "ROUND(sal / 100, 0)", "N", "ROUND(-sal / 100, 0)"),
                "emp",
                "WHERE \"DEPTNO\" = 30 ORDER BY \"SAL\", \"ENAME\"");
        assertEquals(nums("10", "13", "13", "15", "16", "29"), column(rows, "H"));
        assertEquals(nums("-10", "-13", "-13", "-15", "-16", "-29"), column(rows, "N"));
    }

    // Ported from numeric_semantics.ost, second and third queries.
    @Test
    void roundTieAndIntegerRatio() throws Exception {
        var rows = scott.select(items("R", "ROUND(0.125, 2)"), "dept", "WHERE \"DEPTNO\" = 10");
        assertEquals(nums("0.13"), column(rows, "R"));
        var ratio =
                scott.select(items("R", "deptno / 20"), "dept", "WHERE \"DEPTNO\" IN (10, 20, 30) ORDER BY \"DEPTNO\"");
        assertEquals(nums("0.5", "1", "1.5"), column(ratio, "R"));
    }

    // Ported from decimal_division.ost.
    @Test
    void decimalDivision() throws Exception {
        var rows = scott.select(
                items(
                        "DD", "CAST(deptno AS DECIMAL(8, 2)) / 20",
                        "DV", "-deptno / CAST(12.5 AS DECIMAL(8, 2))"),
                "dept",
                "WHERE \"DEPTNO\" IN (10, 20, 30) ORDER BY \"DEPTNO\"");
        assertEquals(nums("0.5", "1", "1.5"), column(rows, "DD"));
        assertEquals(nums("-0.8", "-1.6", "-2.4"), column(rows, "DV"));
    }

    // Ported from round_fallback.ost (the eight exact decimal ties and neighbours).
    @Test
    void roundExactDecimalTies() throws Exception {
        String[][] cases = {
            {"-1.005", "-1.01"}, {"-0.285", "-0.29"}, {"-0.125", "-0.13"}, {"0.124", "0.12"},
            {"0.125", "0.13"}, {"0.126", "0.13"}, {"0.285", "0.29"}, {"1.005", "1.01"}
        };
        for (String[] c : cases) {
            var rows = scott.select(items("R", "ROUND(" + c[0] + ", 2)"), "dept", "WHERE \"DEPTNO\" = 10");
            assertEquals(nums(c[1]), column(rows, "R"), "ROUND(" + c[0] + ", 2)");
        }
    }

    // Ported from dayofweek_iso.ost, first query.
    @Test
    void dayOfWeekIsIsoNumbered() throws Exception {
        var rows = scott.select(
                items(
                        "ENAME", "ename",
                        "EXTRACTED", "EXTRACT(DAYOFWEEK FROM hiredate)",
                        "PART", "DATE_PART('dayofweek', hiredate)"),
                "emp",
                "WHERE \"DEPTNO\" = 30 ORDER BY \"HIREDATE\", \"ENAME\"");
        assertEquals(Arrays.asList("BLAKE", "ALLEN", "WARD", "TURNER", "MARTIN", "JAMES"), column(rows, "ENAME"));
        assertEquals(nums("1", "5", "7", "2", "1", "4"), column(rows, "EXTRACTED"));
        assertEquals(nums("1", "5", "7", "2", "1", "4"), column(rows, "PART"));
    }

    // Ported from date_time_construction.ost, DATEDIFF(day, ...) queries.
    @Test
    void dateDiffDays() throws Exception {
        var after = scott.select(
                items("ENAME", "ename", "D", "DATEDIFF(day, DATE '1981-02-20', hiredate)"),
                "emp",
                "WHERE \"HIREDATE\" > DATE '1981-02-20' AND \"HIREDATE\" <= DATE '1981-06-09'"
                        + " ORDER BY \"HIREDATE\", \"ENAME\"");
        assertEquals(Arrays.asList("WARD", "CLARK"), column(after, "ENAME"));
        assertEquals(nums("2", "109"), column(after, "D"));
        var before = scott.select(
                items("D", "DATEDIFF(day, hiredate, CAST('1982-01-01' AS DATE))"),
                "emp",
                "WHERE \"HIREDATE\" = DATE '1981-12-03' ORDER BY \"ENAME\"");
        assertEquals(nums("29", "29"), column(before, "D"));
    }

    // Ported from date_time_construction.ost, DATEDIFF(hour, ...) query (TIMESTAMP_NTZ written as
    // TIMESTAMP, which is what the upstream expansion emits).
    @Test
    void dateDiffHours() throws Exception {
        var rows = scott.select(
                items("H", "DATEDIFF(hour, TIMESTAMP '2024-03-31 01:30:00', CAST('2024-03-31 03:30:00' AS TIMESTAMP))"),
                "dept",
                "WHERE \"DEPTNO\" = 10");
        assertEquals(nums("2"), column(rows, "H"));
    }

    // Spec examples, core-spec/expression_language.md "Date Difference".
    @Test
    void dateDiffCountsBoundariesCrossed() throws Exception {
        var rows = scott.select(
                items(
                        "M1", "DATEDIFF(month, DATE '2015-12-31', DATE '2016-01-01')",
                        "Y1", "DATEDIFF(year, DATE '2015-12-31', DATE '2016-01-01')",
                        "M0", "DATEDIFF(month, DATE '2026-01-01', DATE '2026-01-31')",
                        "D1", "DATEDIFF(day, TIMESTAMP '2026-01-01 23:59:59', TIMESTAMP '2026-01-02 00:00:01')",
                        "NEG", "DATEDIFF(month, DATE '2016-01-01', DATE '2015-12-31')",
                        "Q", "DATEDIFF(quarter, DATE '2015-12-31', DATE '2016-01-01')",
                        "W", "DATEDIFF(week, DATE '2026-01-04', DATE '2026-01-05')",
                        "W0", "DATEDIFF(week, DATE '2026-01-05', DATE '2026-01-11')",
                        "MI", "DATEDIFF(minute, TIMESTAMP '2026-01-01 10:59:59', TIMESTAMP '2026-01-01 11:00:00')",
                        "S",
                                "DATEDIFF(second, TIMESTAMP '2026-01-01 10:59:59.900', TIMESTAMP '2026-01-01 11:00:00.100')"),
                "dept",
                "WHERE \"DEPTNO\" = 10");
        Map<String, Object> r = rows.get(0);
        assertEquals(nums("1"), List.of(normalise(r.get("M1"))));
        assertEquals(nums("1"), List.of(normalise(r.get("Y1"))));
        assertEquals(nums("0"), List.of(normalise(r.get("M0"))));
        assertEquals(nums("1"), List.of(normalise(r.get("D1"))));
        assertEquals(nums("-1"), List.of(normalise(r.get("NEG"))));
        assertEquals(nums("1"), List.of(normalise(r.get("Q"))));
        // 2026-01-04 is a Sunday and 2026-01-05 a Monday: one week boundary.
        assertEquals(nums("1"), List.of(normalise(r.get("W"))));
        assertEquals(nums("0"), List.of(normalise(r.get("W0"))));
        assertEquals(nums("1"), List.of(normalise(r.get("MI"))));
        assertEquals(nums("1"), List.of(normalise(r.get("S"))));
    }

    @Test
    void greatestOfNullLiteralIsNull() throws Exception {
        var rows = scott.select(items("G", "GREATEST(1, CAST(NULL AS INTEGER), 3)"), "dept", "WHERE \"DEPTNO\" = 10");
        assertNull(rows.get(0).get("G"));
    }
}
