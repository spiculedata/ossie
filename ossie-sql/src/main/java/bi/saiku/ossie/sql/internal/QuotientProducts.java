/*
 *   Copyright 2026 Spicule Ltd
 *   Apache License, Version 2.0.
 */
package bi.saiku.ossie.sql.internal;

import java.util.ArrayList;
import java.util.List;
import org.apache.calcite.rex.RexCall;
import org.apache.calcite.rex.RexNode;
import org.apache.calcite.rex.RexShuttle;
import org.apache.calcite.sql.SqlKind;
import org.apache.calcite.sql.fun.SqlStdOperatorTable;
import org.apache.calcite.sql.type.SqlTypeName;
import org.apache.calcite.sql.type.SqlTypeUtil;

/**
 * A product of exact quotients as one quotient: {@code (a / b) * (c / e)} as {@code (a * c) / (b *
 * e)}, with the product's type, so that it is rounded once, at the product's scale. Each warehouse
 * computes a quotient to a limited number of places (Postgres about 20 significant digits, DuckDB
 * 38 digits in all), which a product then multiplies: {@code (d / 3) * (d / 7)} of 276.17 was
 * 3631.8985190476190529 on Postgres where it is 3631.8985190476190476 at its scale, 19, and on
 * DuckDB two quotients of 18 places made a DECIMAL(38, 36), which overflowed from 100. A zero
 * divisor fails the division either way.
 */
final class QuotientProducts {

    private static final RexShuttle FOLDED = new RexShuttle() {
        @Override
        public RexNode visitCall(RexCall call) {
            RexNode visited = super.visitCall(call);
            if (!(visited instanceof RexCall product)) return visited;
            RexCall folded = fold(product);
            return folded == null ? visited : folded;
        }
    };

    private QuotientProducts() {}

    /** {@code rex} with each product of quotients folded. */
    static RexNode folded(RexNode rex) {
        return rex instanceof RexCall ? rex.accept(FOLDED) : rex;
    }

    /** {@code product} as one quotient, or null when it is not a product of exact operands with a quotient. */
    static RexCall fold(RexCall product) {
        if (product.getKind() != SqlKind.TIMES || product.getType().getSqlTypeName() != SqlTypeName.DECIMAL) {
            return null;
        }
        List<RexNode> dividends = new ArrayList<>();
        List<RexNode> divisors = new ArrayList<>();
        for (RexNode operand : product.getOperands()) {
            if (!SqlTypeUtil.isExactNumeric(operand.getType())) return null;
            if (operand instanceof RexCall q
                    && !(q instanceof DuckDbWorkingScale.WorkingQuotient)
                    && q.getClass() == RexCall.class
                    && NumericUnparse.isDecimalQuotient(q)) {
                dividends.add(q.getOperands().get(0));
                divisors.add(q.getOperands().get(1));
            } else {
                dividends.add(operand);
            }
        }
        if (divisors.isEmpty()) return null;
        return (RexCall) DuckDbWorkingScale.REX.makeCall(
                product.getType(), SqlStdOperatorTable.DIVIDE, List.of(productOf(dividends), productOf(divisors)));
    }

    private static RexNode productOf(List<RexNode> factors) {
        RexNode product = factors.get(0);
        for (RexNode factor : factors.subList(1, factors.size()))
            product = DuckDbWorkingScale.REX.makeCall(SqlStdOperatorTable.MULTIPLY, product, factor);
        return product;
    }
}
