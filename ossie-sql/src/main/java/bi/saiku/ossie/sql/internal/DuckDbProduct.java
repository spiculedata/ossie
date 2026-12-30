/*
 *   Copyright 2026 Spicule Ltd
 *   Apache License, Version 2.0.
 */
package bi.saiku.ossie.sql.internal;

import static bi.saiku.ossie.sql.internal.NumericUnparse.call;
import static bi.saiku.ossie.sql.internal.NumericUnparse.cast;
import static bi.saiku.ossie.sql.internal.NumericUnparse.decimal;
import static bi.saiku.ossie.sql.internal.NumericUnparse.exact;

import org.apache.calcite.rel.type.RelDataType;
import org.apache.calcite.sql.SqlNode;
import org.apache.calcite.sql.fun.SqlStdOperatorTable;

/**
 * A DuckDB product of two DECIMALs, at least one with more places than Calcite's type of it (a
 * quotient computed below, {@link DuckDbPlaces}), rounded once at the product's scale. DuckDB
 * gives a product the sum of its operands' scales in at most 38 digits, so two sums of 18-place
 * quotients overflowed; rounding each to its declared scale first (as before) put that rounding,
 * squared, into the product: legacy {@code VAR_SAMP(d / 3)} of 276.17, -2.50, 1.00 was 2840.513838,
 * not 2840.513848.
 *
 * <p>Each operand {@code x} is split into {@code xh}, rounded to its declared scale, and the rest
 * {@code xl} (less than half a unit of that scale, so it has no integer digits). {@code xh * yh} has
 * the product's scale exactly; {@code xh * yl + xl * yh + xl * yl} is small and is summed at a
 * working scale that cannot overflow, then rounded once to the product's scale. The rest is kept
 * to as many places as the declared integer digits leave room for: none, and the operand is rounded
 * to its declared scale as before.
 */
final class DuckDbProduct {

    private static final int MAX = 38;

    /** Places of {@code xl * yl} kept when both rests are long: an error far below any scale's unit. */
    private static final int HALF = MAX / 2;

    private DuckDbProduct() {}

    /** One factor: its SQL, its declared type, and the places DuckDB computes it with. */
    record Factor(SqlNode sql, RelDataType type, int places) {
        int scale() {
            return Math.max(type.getScale(), 0);
        }

        int integerDigits() {
            return Math.max(type.getPrecision() - scale(), 0);
        }
    }

    /**
     * {@code x * y} rounded once at {@code scale}, or null when the split does not apply (neither
     * operand has extra places, the product's scale is less than the operands' declared scales add
     * to, or the declared integer digits leave no room for a rest).
     */
    static SqlNode rounded(Factor x, Factor y, int scale) {
        if (scale < x.scale() + y.scale()) return null;
        int lx = restPlaces(x, y);
        int ly = restPlaces(y, x);
        if (lx <= x.scale() && ly <= y.scale()) return null;
        SqlNode xh = head(x);
        SqlNode yh = head(y);
        int bound = Math.max(x.integerDigits() - y.scale(), y.integerDigits() - x.scale());
        int working = MAX - Math.max(bound, 0) - 2;
        if (working <= scale) return null;
        SqlNode rest = null;
        if (ly > y.scale()) rest = add(rest, atScale(times(xh, rest(y, yh, ly)), working));
        if (lx > x.scale()) rest = add(rest, atScale(times(rest(x, xh, lx), yh), working));
        if (lx > x.scale() && ly > y.scale()) {
            int px = lx + ly > MAX ? Math.min(lx, HALF) : lx;
            int py = lx + ly > MAX ? Math.min(ly, HALF) : ly;
            rest = add(rest, atScale(times(rest(x, xh, px), rest(y, yh, py)), working));
        }
        SqlNode low = atScale(rest, scale);
        return call(SqlStdOperatorTable.PLUS, times(xh, yh), low);
    }

    /** Places of {@code x}'s rest that keep {@code rest * y}'s head within 38 digits. */
    private static int restPlaces(Factor x, Factor other) {
        int room = MAX - other.integerDigits() - other.scale() + x.scale();
        return Math.min(x.places(), Math.min(room, MAX));
    }

    private static SqlNode head(Factor x) {
        if (x.places() <= x.scale()) return x.sql();
        return roundTo(x.sql(), x.scale(), MAX);
    }

    /** {@code x - xh} to {@code places} places, as a DECIMAL with no integer digits. */
    private static SqlNode rest(Factor x, SqlNode head, int places) {
        SqlNode difference = call(SqlStdOperatorTable.MINUS, x.sql(), head);
        return roundTo(difference, places, places);
    }

    private static SqlNode atScale(SqlNode value, int scale) {
        return roundTo(value, scale, MAX);
    }

    private static SqlNode roundTo(SqlNode value, int scale, int precision) {
        return cast(call(SqlStdOperatorTable.ROUND, value, exact(Integer.toString(scale))), decimal(precision, scale));
    }

    private static SqlNode times(SqlNode left, SqlNode right) {
        return call(SqlStdOperatorTable.MULTIPLY, left, right);
    }

    private static SqlNode add(SqlNode sum, SqlNode term) {
        return sum == null ? term : call(SqlStdOperatorTable.PLUS, sum, term);
    }
}
