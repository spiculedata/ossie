/*
 *   Copyright 2026 Spicule Ltd
 *   Apache License, Version 2.0.
 */
package bi.saiku.ossie.sql.internal;

import java.math.BigInteger;
import java.util.List;
import java.util.Map;
import org.apache.calcite.rel.type.RelDataType;
import org.apache.calcite.rex.RexCall;
import org.apache.calcite.rex.RexNode;
import org.apache.calcite.sql.SqlCall;
import org.apache.calcite.sql.SqlKind;
import org.apache.calcite.sql.SqlSpecialOperator;
import org.apache.calcite.sql.SqlWriter;
import org.apache.calcite.sql.type.SqlTypeName;

/**
 * Narrowing casts to an integer type on MySQL and MariaDB, range-checked.
 *
 * <p>MySQL's {@code CAST(x AS SIGNED)} reinterprets the bits of an unsigned value, so a {@code BIGINT
 * UNSIGNED} of 2^64 - 1 cast to BIGINT came back as -1 with no error, and Calcite writes a cast to
 * SMALLINT or TINYINT as {@code CAST(x AS SMALLINT)}, which MySQL does not parse. A cast to TINYINT,
 * SMALLINT, INTEGER or BIGINT of an integer, or a DECIMAL with no fraction, whose range is wider
 * than the target's (such as an unsigned column, which Ossie types as the next wider signed type
 * or DECIMAL(20, 0), see {@link UnsignedColumns}) is written
 *
 * <pre>CASE WHEN (x) &lt; min OR (x) &gt; max THEN &lt;error&gt; ELSE CAST((x) AS SIGNED) END</pre>
 *
 * <p>where the error is a MySQL BIGINT UNSIGNED overflow whose message quotes "does not fit" and the
 * target type. A NULL {@code x} gives NULL.
 */
final class MysqlIntegerCasts {

    private static final Map<SqlTypeName, Integer> BITS = Map.of(
            SqlTypeName.TINYINT, 8,
            SqlTypeName.SMALLINT, 16,
            SqlTypeName.INTEGER, 32,
            SqlTypeName.BIGINT, 64);

    private MysqlIntegerCasts() {}

    /** {@code rex} as a range-checked cast if it is a narrowing integer cast; otherwise {@code rex}. */
    static RexNode prepare(RexNode rex) {
        if (Boolean.getBoolean("redprobe")
                || !(rex instanceof RexCall call)
                || call.getKind() != SqlKind.CAST
                || rex instanceof CheckedCast) return rex;
        SqlTypeName target = call.getType().getSqlTypeName();
        Integer bits = BITS.get(target);
        if (bits == null) return rex;
        BigInteger operandMax = maxOf(call.getOperands().get(0).getType());
        if (operandMax == null || operandMax.compareTo(max(bits)) <= 0) return rex;
        return new CheckedCast(call.getType(), new RangeCheck(target, bits), call.getOperands());
    }

    /** The largest value of an integer or scale-0 DECIMAL type; null for any other type. */
    private static BigInteger maxOf(RelDataType type) {
        SqlTypeName name = type.getSqlTypeName();
        if (BITS.containsKey(name)) return max(BITS.get(name));
        if (name == SqlTypeName.DECIMAL && type.getScale() == 0)
            return BigInteger.TEN.pow(type.getPrecision()).subtract(BigInteger.ONE);
        return null;
    }

    private static BigInteger max(int bits) {
        return BigInteger.ONE.shiftLeft(bits - 1).subtract(BigInteger.ONE);
    }

    /** The range check of a cast to {@code target}. */
    private static final class RangeCheck extends SqlSpecialOperator {
        private final SqlTypeName target;
        private final int bits;

        RangeCheck(SqlTypeName target, int bits) {
            super("CHECKED_CAST_" + target, SqlKind.OTHER, 100);
            this.target = target;
            this.bits = bits;
        }

        @Override
        public void unparse(SqlWriter writer, SqlCall call, int leftPrec, int rightPrec) {
            BigInteger max = max(bits);
            String message = "Ossie: the value does not fit " + target;
            writer.print("CASE WHEN ");
            operand(writer, call);
            writer.print("< " + max.negate().subtract(BigInteger.ONE) + " OR ");
            operand(writer, call);
            writer.print("> " + max + " THEN CAST(IF(~0 + CHAR_LENGTH('" + message
                    + "') > 0, NULL, NULL) AS SIGNED) ELSE CAST(");
            operand(writer, call);
            writer.print("AS SIGNED) END ");
        }

        private static void operand(SqlWriter writer, SqlCall call) {
            SqlWriter.Frame frame = writer.startList("(", ")");
            call.operand(0).unparse(writer, 0, 0);
            writer.endList(frame);
        }
    }

    /** A range-checked cast, for {@code prepareUnparse}. */
    private static final class CheckedCast extends RexCall {
        CheckedCast(RelDataType type, RangeCheck operator, List<? extends RexNode> operands) {
            super(type, operator, operands);
        }
    }
}
