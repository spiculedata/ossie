/*
 *   Copyright 2026 Spicule Ltd
 *   Apache License, Version 2.0.
 */
package bi.saiku.ossie.sql.internal;

import org.apache.calcite.rel.type.RelDataType;
import org.apache.calcite.rex.RexCall;
import org.apache.calcite.sql.SqlCall;
import org.apache.calcite.sql.SqlKind;
import org.apache.calcite.sql.SqlSpecialOperator;
import org.apache.calcite.sql.SqlWriter;
import org.apache.calcite.sql.type.SqlTypeName;
import org.apache.calcite.sql.type.SqlTypeUtil;

/**
 * A DECIMAL quotient on DuckDB, computed exactly. DuckDB divides DECIMALs in DOUBLE, so {@code
 * CAST(SUM(k) AS DECIMAL(38, 6)) / COUNT(k)} (Calcite's AVG) or {@code d / 3} of a value with more
 * than 16 digits comes back with wrong digits and no error. The quotient is instead worked out on
 * the operands' unscaled values as HUGEINT (128-bit integers): with {@code a} of scale {@code s1},
 * {@code b} of scale {@code s2} and a quotient worked out to {@code s} places (its type's scale, but
 * no more than the dividend's or 12, whichever is more: Calcite can type a quotient with more places
 * than 128 bits then hold, and the other warehouses round theirs too),
 *
 * <pre>
 * N = a * 10^s1 * 10^(s - s1 + s2),  D = b * 10^s2   (the power on D when the exponent is negative)
 * t = (2 * N) // D                    twice the quotient, truncated toward zero
 * q = (t + SIGN(t)) // 2              the quotient rounded half away from zero, as PostgreSQL does
 * CAST(CAST(q AS DECIMAL(38, 0)) * 0.0...1 AS DECIMAL(38, s))
 * </pre>
 *
 * <p>The result has scale {@code s} and precision 38, not the quotient type's precision, which Calcite can derive too small
 * for the value (DECIMAL(19, 6) for a DECIMAL(30, 4) divided by 3): the other warehouses return the
 * value they computed whatever its declared precision, and DuckDB would raise an error.
 *
 * <p>DuckDB multiplies DECIMALs exactly, and an intermediate value outside HUGEINT or DECIMAL(38)
 * raises DuckDB's overflow error rather than a wrong value. A divisor that is not a non-zero literal
 * is written in {@code NULLIF(..., 0)} with the error of {@link DivisionGuard}, as for any other
 * division. Each operand is written twice.
 */
final class DuckDbExactDivision {

    /** The longest power of ten written as one integer literal (10^18 fits in BIGINT). */
    private static final int MAX_LITERAL_EXPONENT = 18;

    /**
     * The fewest decimal places a quotient is worked out to, unless its type has fewer; it gets the
     * dividend's places when that has more.
     */
    private static final int MIN_QUOTIENT_SCALE = 12;

    /** DuckDB's largest DECIMAL precision. */
    private static final int MAX_PRECISION = 38;

    private DuckDbExactDivision() {}

    /** Whether {@code call}, a DIVIDE, has a DECIMAL quotient of two exact operands, not both integers. */
    static boolean applies(RexCall call) {
        if (call.getKind() != SqlKind.DIVIDE || call.getOperands().size() != 2) return false;
        if (call.getType().getSqlTypeName() != SqlTypeName.DECIMAL) return false;
        RelDataType a = call.getOperands().get(0).getType();
        RelDataType b = call.getOperands().get(1).getType();
        return SqlTypeUtil.isExactNumeric(a)
                && SqlTypeUtil.isExactNumeric(b)
                && !(SqlTypeUtil.isIntType(a) && SqlTypeUtil.isIntType(b));
    }

    /**
     * The operator for {@code call}; {@code error} raises the division-by-zero error, or is null for
     * a divisor that is a non-zero literal.
     */
    static SqlSpecialOperator operator(RexCall call, String error) {
        int dividendScale = scale(call.getOperands().get(0).getType());
        int quotientScale = Math.min(call.getType().getScale(), Math.max(dividendScale, MIN_QUOTIENT_SCALE));
        return new Quotient(dividendScale, scale(call.getOperands().get(1).getType()), quotientScale, error);
    }

    private static int scale(RelDataType type) {
        return SqlTypeUtil.isIntType(type) ? 0 : Math.max(type.getScale(), 0);
    }

    /** Operands: the dividend, the divisor, then the leaves tested before raising the error. */
    private static final class Quotient extends SqlSpecialOperator {
        private final int dividendScale;
        private final int divisorScale;
        private final int scale;
        private final String error;

        Quotient(int dividendScale, int divisorScale, int scale, String error) {
            super("EXACT_DECIMAL_DIVISION", SqlKind.OTHER, 100);
            this.dividendScale = dividendScale;
            this.divisorScale = divisorScale;
            this.scale = scale;
            this.error = error;
        }

        @Override
        public void unparse(SqlWriter writer, SqlCall call, int leftPrec, int rightPrec) {
            if (error == null) {
                value(writer, call);
                return;
            }
            SqlWriter.Frame coalesce = writer.startFunCall("COALESCE");
            value(writer, call);
            writer.sep(",", true);
            if (call.operandCount() == 2) {
                writer.literal(error);
            } else {
                writer.keyword("CASE WHEN");
                for (int k = 2; k < call.operandCount(); k++) {
                    if (k > 2) writer.keyword("AND");
                    DivisionGuard.parenthesized(writer, call.operand(k));
                    writer.keyword("IS NOT NULL");
                }
                writer.keyword("THEN");
                writer.literal(error);
                writer.keyword("END");
            }
            writer.endFunCall(coalesce);
        }

        /** {@code CAST(CAST(q AS DECIMAL(38, 0)) * 0.0...1 AS DECIMAL(38, s))}. */
        private void value(SqlWriter writer, SqlCall call) {
            SqlWriter.Frame cast = writer.startFunCall("CAST");
            SqlWriter.Frame unscaled = writer.startFunCall("CAST");
            writer.print("(");
            twiceTruncated(writer, call);
            writer.print("+ SIGN(");
            twiceTruncated(writer, call);
            writer.print(")) // 2 ");
            writer.keyword("AS DECIMAL(38, 0)");
            writer.endFunCall(unscaled);
            if (scale > 0) writer.print("* 0." + "0".repeat(scale - 1) + "1 ");
            writer.keyword("AS DECIMAL(" + MAX_PRECISION + ", " + scale + ")");
            writer.endFunCall(cast);
        }

        /** {@code ((2 * N) // D)}, the divisor in {@code NULLIF(..., 0)} when guarded. */
        private void twiceTruncated(SqlWriter writer, SqlCall call) {
            int exponent = scale - dividendScale + divisorScale;
            writer.print("((2 * ");
            unscaled(writer, call, 0, dividendScale, Math.max(exponent, 0));
            writer.print(") // ");
            if (error != null) writer.print("NULLIF(");
            unscaled(writer, call, 1, divisorScale, Math.max(-exponent, 0));
            if (error != null) writer.print(", 0)");
            writer.print(") ");
        }

        /**
         * {@code x} times {@code 10^(s + e)} as HUGEINT. A DECIMAL is unscaled through its text,
         * {@code CAST(replace(CAST(CAST((x) AS DECIMAL(38, s)) AS VARCHAR), '.', '') AS HUGEINT)}
         * (DuckDB writes every decimal place): multiplying it by {@code 10^s} would overflow
         * DECIMAL(38) for a value whose unscaled form still fits in HUGEINT.
         */
        private static void unscaled(SqlWriter writer, SqlCall call, int operand, int scale, int exponent) {
            writer.print("CAST(");
            if (scale > 0) writer.print("replace(CAST(CAST(");
            DivisionGuard.parenthesized(writer, call.operand(operand));
            if (scale > 0) writer.print("AS DECIMAL(" + MAX_PRECISION + ", " + scale + ")) AS VARCHAR), '.', '') ");
            writer.print("AS HUGEINT)");
            if (exponent > 0) writer.print(" * " + powerOfTen(exponent));
        }
    }

    /** {@code 10^n} as a product of integer literals of at most 19 digits. */
    static String powerOfTen(int n) {
        StringBuilder sql = new StringBuilder();
        int left = n;
        do {
            int chunk = Math.min(left, MAX_LITERAL_EXPONENT);
            if (!sql.isEmpty()) sql.append(" * ");
            sql.append("CAST(1").append("0".repeat(chunk)).append(" AS HUGEINT)");
            left -= chunk;
        } while (left > 0);
        return sql.toString();
    }
}
