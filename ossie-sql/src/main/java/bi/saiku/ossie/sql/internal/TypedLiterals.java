/*
 *   Copyright 2026 Spicule Ltd
 *   Apache License, Version 2.0.
 */
package bi.saiku.ossie.sql.internal;

import org.apache.calcite.sql.SqlAggFunction;
import org.apache.calcite.sql.SqlBasicTypeNameSpec;
import org.apache.calcite.sql.SqlCall;
import org.apache.calcite.sql.SqlDataTypeSpec;
import org.apache.calcite.sql.SqlKind;
import org.apache.calcite.sql.SqlNode;
import org.apache.calcite.sql.SqlNodeList;
import org.apache.calcite.sql.SqlNumericLiteral;
import org.apache.calcite.sql.SqlWindow;
import org.apache.calcite.sql.fun.SqlStdOperatorTable;
import org.apache.calcite.sql.parser.SqlParserPos;
import org.apache.calcite.sql.type.SqlTypeName;
import org.apache.calcite.sql.util.SqlBasicVisitor;

/**
 * Gives each exact literal with decimal places in a parse tree its own type explicitly: {@code 1.5}
 * becomes {@code CAST(1.5 AS DECIMAL(2, 1))}, which Calcite converts back to the same literal.
 *
 * <p>Calcite converts a literal that it coerces to a common type straight to that type: in {@code
 * COALESCE(k, 1.5)} or {@code k IN (SELECT 1.5 …)} on a {@code DECIMAL(38, 0)} column, {@code 1.5}
 * became the literal {@code 1}, with no trace of the places it lost. An expression it coerces gets a
 * visible CAST instead, which {@link ExactDecimalRewrite} can make exact or reject.
 *
 * <p>Literals are left as they are where Calcite expects a literal (the arguments of aggregate
 * functions such as {@code PERCENTILE_CONT(0.5)}, window bounds) or where they already have a
 * cast, and where they have more digits than {@code maxPrecision}.
 */
final class TypedLiterals {

    private TypedLiterals() {}

    /** Wraps the literals of {@code tree} in place. */
    static void type(SqlNode tree, int maxPrecision) {
        tree.accept(new SqlBasicVisitor<Void>() {
            @Override
            public Void visit(SqlCall call) {
                if (keepsLiterals(call)) return null;
                for (int i = 0; i < call.operandCount(); i++) {
                    SqlNode operand = call.operand(i);
                    SqlNode typed = typed(operand, maxPrecision);
                    if (typed != operand) call.setOperand(i, typed);
                }
                return super.visit(call);
            }

            @Override
            public Void visit(SqlNodeList list) {
                for (int i = 0; i < list.size(); i++) {
                    SqlNode element = list.get(i);
                    SqlNode typed = typed(element, maxPrecision);
                    if (typed != element) list.set(i, typed);
                }
                return super.visit(list);
            }
        });
    }

    private static boolean keepsLiterals(SqlCall call) {
        return call.getKind() == SqlKind.CAST
                || call.getKind() == SqlKind.WITHIN_GROUP
                || call.getKind() == SqlKind.WITHIN_DISTINCT
                || call.getOperator() instanceof SqlAggFunction
                || call instanceof SqlWindow;
    }

    private static SqlNode typed(SqlNode node, int maxPrecision) {
        if (!(node instanceof SqlNumericLiteral literal) || !literal.isExact()) return node;
        Integer scale = literal.getScale();
        Integer precision = literal.getPrec();
        if (scale == null || precision == null || scale <= 0) return node;
        int digits = Math.max(precision, scale);
        if (digits > maxPrecision) return node;
        SqlDataTypeSpec type = new SqlDataTypeSpec(
                new SqlBasicTypeNameSpec(SqlTypeName.DECIMAL, digits, scale, literal.getParserPosition()),
                SqlParserPos.ZERO);
        return SqlStdOperatorTable.CAST.createCall(literal.getParserPosition(), literal, type);
    }
}
