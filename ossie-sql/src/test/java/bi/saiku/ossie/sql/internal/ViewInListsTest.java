/*
 *   Copyright 2026 Spicule Ltd
 *   Apache License, Version 2.0.
 */
package bi.saiku.ossie.sql.internal;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.util.List;
import java.util.stream.Collectors;
import java.util.stream.IntStream;
import org.junit.jupiter.api.Test;

class ViewInListsTest {

    private static String values(int from, int to) {
        return IntStream.range(from, to).mapToObj(i -> "'v" + i + "'").collect(Collectors.joining(", "));
    }

    @Test
    void leavesShortListsAndOtherSqlAsWritten() {
        String sql =
                "SELECT COUNT(CASE WHEN \"t\".\"c\" IN (" + values(0, 19) + ") THEN 1 END) AS \"m\" FROM \"S\".\"t\"";
        assertEquals(sql, ViewInLists.split(sql));
    }

    @Test
    void splitsAnInListIntoOrsOfShortLists() {
        String sql = "SELECT COUNT(CASE WHEN t.c IN (" + values(0, 20) + ") THEN 1 END) AS \"m\" FROM \"S\".\"t\"";
        assertEquals(
                "SELECT COUNT(CASE WHEN (t.c IN (" + values(0, 19) + ") OR t.c IN ('v19')) THEN 1 END) AS \"m\""
                        + " FROM \"S\".\"t\"",
                ViewInLists.split(sql));
    }

    @Test
    void splitsANotInListIntoAndsKeepingNullsAndLiteralText() {
        String list = values(0, 38) + ",\n NULL, 'it''s'";
        String sql = "SELECT SUM(CASE WHEN x NOT IN (" + list + ") THEN 1 ELSE 0 END) AS \"m\" FROM \"S\".\"t\"";
        assertEquals(
                "SELECT SUM(CASE WHEN (x NOT IN (" + values(0, 19) + ") AND (x NOT IN (" + values(19, 38)
                        + ") AND x NOT IN (NULL, 'it''s'))) THEN 1 ELSE 0 END) AS \"m\" FROM \"S\".\"t\"",
                ViewInLists.split(sql));
    }

    @Test
    void joinsManyTermsAsABalancedTree() {
        String split = ViewInLists.split("SELECT 1 FROM t WHERE c IN (" + values(0, 19 * 4) + ")");
        List<String> terms = List.of(values(0, 19), values(19, 38), values(38, 57), values(57, 76));
        assertEquals(
                "SELECT 1 FROM t WHERE ((c IN (" + terms.get(0) + ") OR c IN (" + terms.get(1) + ")) OR (c IN ("
                        + terms.get(2) + ") OR c IN (" + terms.get(3) + ")))",
                split);
    }

    @Test
    void leavesUnparseableSqlAsWritten() {
        assertEquals("SELECT FROM WHERE", ViewInLists.split("SELECT FROM WHERE"));
    }
}
