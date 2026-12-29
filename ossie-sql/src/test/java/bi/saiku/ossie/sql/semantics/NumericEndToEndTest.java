/*
 *   Copyright 2026 Spicule Ltd
 *   Apache License, Version 2.0.
 */
package bi.saiku.ossie.sql.semantics;

import static bi.saiku.ossie.sql.OssieSql2026Rewriter.TargetEngine.H2;
import static bi.saiku.ossie.sql.OssieSql2026Rewriter.TargetEngine.POSTGRES;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import bi.saiku.ossie.sql.OssieSql2026Rewriter.TargetEngine;
import java.math.BigDecimal;
import java.util.Map;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

/**
 * Numeric semantics executed end to end on H2 through the engine's Calcite connection: the expanded
 * ROUND (the Postgres/MySQL form) and true division of wide operands.
 */
class NumericEndToEndTest {

    private static ScottH2 scott;

    @BeforeAll
    static void setUp() throws Exception {
        scott = new ScottH2();
        scott.warehouse(
                "CREATE TABLE WIDE (ID INT PRIMARY KEY, BIG BIGINT, AMT DECIMAL(18, 4))",
                "INSERT INTO WIDE VALUES (1, 3000000000000000000, 1), (2, 9223372036854775807, 2)");
    }

    @AfterAll
    static void tearDown() throws Exception {
        if (scott != null) scott.close();
    }

    private static BigDecimal one(String expression, TargetEngine target) throws Exception {
        var rows = scott.select(Map.of("R", expression), "dept", "WHERE \"DEPTNO\" = 10", target);
        Object v = rows.get(0).get("R");
        return v == null ? null : new BigDecimal(v.toString()).stripTrailingZeros();
    }

    private static void assertRound(String expression, String expected) throws Exception {
        assertEquals(new BigDecimal(expected).stripTrailingZeros(), one(expression, POSTGRES), expression);
    }

    // round_fallback.ost exact decimal ties, through the expanded (Postgres) ROUND.
    @Test
    void expandedRoundBreaksDecimalTiesAwayFromZero() throws Exception {
        assertRound("ROUND(-1.005, 2)", "-1.01");
        assertRound("ROUND(-0.285, 2)", "-0.29");
        assertRound("ROUND(-0.125, 2)", "-0.13");
        assertRound("ROUND(0.124, 2)", "0.12");
        assertRound("ROUND(0.125, 2)", "0.13");
        assertRound("ROUND(0.126, 2)", "0.13");
        assertRound("ROUND(0.285, 2)", "0.29");
        assertRound("ROUND(1.005, 2)", "1.01");
    }

    @Test
    void expandedRoundWithoutScaleAndWithNegativeScale() throws Exception {
        assertRound("ROUND(2.5)", "3");
        assertRound("ROUND(-2.5)", "-3");
        assertRound("ROUND(-2.4)", "-2");
        assertRound("ROUND(1250, -2)", "1300");
        assertRound("ROUND(-1250, -2)", "-1300");
        assertRound("ROUND(-1249, -2)", "-1200");
        assertRound("ROUND(CAST(2.5 AS DOUBLE))", "3");
        assertRound("ROUND(CAST(-0.5 AS DOUBLE))", "-1");
    }

    @Test
    void expandedRoundOfAColumnQuotient() throws Exception {
        var rows = scott.select(
                Map.of("N", "ROUND(-sal / 100, 0)"),
                "emp",
                "WHERE \"DEPTNO\" = 30 ORDER BY \"SAL\", \"ENAME\"",
                POSTGRES);
        StringBuilder got = new StringBuilder();
        for (var r : rows)
            got.append(new BigDecimal(r.get("N").toString())
                            .stripTrailingZeros()
                            .toPlainString())
                    .append(' ');
        assertEquals("-10 -13 -13 -15 -16 -29 ", got.toString());
    }

    @Test
    void bigintDivisionDoesNotOverflow() throws Exception {
        assertEquals(
                new BigDecimal("1500000000000000000").stripTrailingZeros(),
                one("CAST(3000000000000000000 AS BIGINT) / 2", H2));
        assertEquals(
                new BigDecimal("4611686018427387903.5").stripTrailingZeros(),
                one("CAST(9223372036854775807 AS BIGINT) / 2", H2));
    }

    @Test
    void bigintColumnDivisionDoesNotOverflow() throws Exception {
        var rows = scott.select(Map.of("R", "big / 2"), "wide", "ORDER BY \"ID\"", H2);
        assertEquals(
                0,
                new BigDecimal("1500000000000000000")
                        .compareTo(new BigDecimal(rows.get(0).get("R").toString())));
        assertEquals(
                0,
                new BigDecimal("4611686018427387903.5")
                        .compareTo(new BigDecimal(rows.get(1).get("R").toString())));
    }

    @Test
    void decimalColumnDividedByIntegerKeepsMoreThanSixDecimalPlaces() throws Exception {
        var rows = scott.select(Map.of("R", "amt / 3"), "wide", "WHERE \"ID\" = 1", H2);
        BigDecimal third = new BigDecimal(rows.get(0).get("R").toString());
        assertTrue(third.scale() > 6 && third.toPlainString().startsWith("0.3333333"), third.toPlainString());
    }

    @Test
    void decimalDividedByIntegerKeepsMoreThanSixDecimalPlaces() throws Exception {
        BigDecimal third = one("CAST(1 AS DECIMAL(18, 4)) / 3", H2);
        assertEquals(
                0, new BigDecimal("0.33333333").compareTo(third.setScale(8, java.math.RoundingMode.DOWN)), "" + third);
    }
}
