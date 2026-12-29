/*
 *   Copyright 2026 Spicule Ltd
 *   Apache License, Version 2.0.
 */
package bi.saiku.ossie.sql.semantics;

import static bi.saiku.ossie.sql.OssieSql2026Rewriter.TargetEngine.OTHER;
import static bi.saiku.ossie.sql.OssieSql2026Rewriter.TargetEngine.POSTGRES;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import bi.saiku.ossie.sql.OssieSql2026Rewriter;
import org.junit.jupiter.api.Test;

/** Rewriter inputs that once broke the template expansion or the lexical pre-pass. */
class RewriterEdgeCaseTest {

    @Test
    void placeholderTextInsideAStringLiteralIsNotSubstituted() {
        String sql = OssieSql2026Rewriter.rewrite("GREATEST('{1}', b)", POSTGRES);
        assertEquals(
                "CASE WHEN '{1}' IS NULL OR \"B\" IS NULL THEN NULL WHEN '{1}' >= \"B\" THEN '{1}' ELSE \"B\" END",
                sql);
    }

    @Test
    void apostropheInABlockCommentDoesNotHideDateDiff() {
        String sql =
                assertDoesNotThrow(() -> OssieSql2026Rewriter.rewrite("/* it's */ DATEDIFF(month, D1, D2)", POSTGRES));
        assertFalse(sql.contains("DATEDIFF"), sql);
    }

    @Test
    void apostropheInALineCommentDoesNotHideDateDiff() {
        String sql = assertDoesNotThrow(() ->
                OssieSql2026Rewriter.rewrite("DATEDIFF(day, D1, D2) -- it's\n + DATEDIFF(month, D1, D2)", POSTGRES));
        assertFalse(sql.contains("DATEDIFF"), sql);
    }

    @Test
    void commentMarkersInsideStringsAreNotComments() {
        String sql = OssieSql2026Rewriter.rewrite("CASE WHEN a = '--' THEN DATEDIFF(day, D1, D2) END", POSTGRES);
        assertTrue(sql.contains("'--'"), sql);
        assertFalse(sql.contains("DATEDIFF"), sql);
    }

    @Test
    void dayOfWeekOnAnUnknownEngineIsRejectedClearly() {
        var e = assertThrows(
                IllegalArgumentException.class, () -> OssieSql2026Rewriter.rewrite("EXTRACT(DAYOFWEEK FROM d)", OTHER));
        assertTrue(e.getMessage().contains("DAYOFWEEK"), e.getMessage());
        assertThrows(
                IllegalArgumentException.class, () -> OssieSql2026Rewriter.rewrite("DATE_PART('dayofweek', d)", OTHER));
    }
}
