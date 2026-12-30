/*
 *   Copyright 2026 Spicule Ltd
 *   Apache License, Version 2.0.
 */
package bi.saiku.ossie.sql.internal;

import java.math.BigDecimal;
import java.util.List;
import org.apache.calcite.rel.RelHomogeneousShuttle;
import org.apache.calcite.rel.RelNode;
import org.apache.calcite.rel.core.Project;
import org.apache.calcite.rel.core.SetOp;
import org.apache.calcite.rel.core.Sort;
import org.apache.calcite.rel.core.Values;
import org.apache.calcite.rel.type.RelDataType;
import org.apache.calcite.rex.RexBuilder;
import org.apache.calcite.rex.RexCall;
import org.apache.calcite.rex.RexLiteral;
import org.apache.calcite.rex.RexNode;
import org.apache.calcite.rex.RexShuttle;
import org.apache.calcite.rex.RexSubQuery;
import org.apache.calcite.rex.RexVisitorImpl;
import org.apache.calcite.sql.SqlKind;
import org.apache.calcite.sql.type.SqlTypeName;

/**
 * Values that Calcite would give a common DECIMAL type too narrow for them fail with an error that
 * says so.
 *
 * <p>Where two exact numbers need one type ({@code COALESCE}, {@code CASE}, {@code NULLIF}, the
 * columns of {@code UNION}, {@code INTERSECT} and {@code EXCEPT}, {@code VALUES} rows, and the
 * operands of a comparison), Calcite takes their least restrictive DECIMAL type, which has at most
 * the type system's precision (38, or 19 on a connection with Calcite's default type system) and
 * keeps the integer digits by dropping decimal places. {@code COALESCE(k, 1.5)} on a {@code
 * DECIMAL(38, 0)} column, or on a BIGINT under 19 digits, returned {@code 1}; {@code COALESCE(w10,
 * w2)} on {@code DECIMAL(38, 10)} and {@code DECIMAL(38, 2)} columns returned {@code w10} at two
 * places. No type of at most that precision holds both values, so there is no exact type to widen
 * to, and the statement fails instead. The converted plan has:
 *
 * <ul>
 *   <li>a literal of the full-precision DECIMAL type that is a literal of the statement with its
 *       extra places dropped (Calcite converts a coerced literal straight to the narrower type); or
 *   <li>a cast to the full-precision DECIMAL type with fewer places than its operand, as a value of
 *       a {@code CASE} or as a column of an input of a set operation.
 * </ul>
 *
 * <p>Comparisons are left to {@link ExactComparisons}, which makes the literal ones exact. An
 * explicit {@code CAST} to the full precision in a {@code CASE} value or a set operation's column
 * looks the same as Calcite's and fails too.
 */
final class ExactCommonTypes {

    private ExactCommonTypes() {}

    /**
     * Throws when {@code rel} gives a value a common type that drops some of its places; {@code
     * literals} are the statement's literals that have decimal places.
     */
    static void check(RelNode rel, List<BigDecimal> literals) {
        rel.accept(new RelHomogeneousShuttle() {
            @Override
            public RelNode visit(RelNode other) {
                RelNode node = super.visit(other);
                if (node instanceof Values values) {
                    values.getTuples().forEach(row -> row.forEach(literal -> checkLiteral(node, literal, literals)));
                }
                if (node instanceof SetOp setOp) setOp.getInputs().forEach(ExactCommonTypes::checkColumns);
                Visitor visitor = new Visitor(node, literals);
                node.accept(new RexShuttle() {
                    @Override
                    public RexNode visitCall(RexCall call) {
                        call.accept(visitor);
                        return call;
                    }

                    @Override
                    public RexNode visitLiteral(RexLiteral literal) {
                        literal.accept(visitor);
                        return literal;
                    }

                    @Override
                    public RexNode visitSubQuery(RexSubQuery subQuery) {
                        subQuery.accept(visitor);
                        return subQuery;
                    }
                });
                return node;
            }
        });
    }

    /** Checks the columns an input of a set operation was cast to. */
    private static void checkColumns(RelNode input) {
        RelNode node = input;
        while (node instanceof Sort sort) node = sort.getInput();
        if (!(node instanceof Project project)) return;
        RexBuilder rexBuilder = project.getCluster().getRexBuilder();
        for (RexNode column : project.getProjects()) {
            if (narrowsUnguarded(project, column)) throw notExact((RexCall) column);
        }
    }

    /**
     * Whether {@code expression} of {@code node} is a narrowing cast of a value that is not a guarded
     * column's: reading a guarded column fails with an error that names it.
     */
    private static boolean narrowsUnguarded(RelNode node, RexNode expression) {
        RexBuilder rexBuilder = node.getCluster().getRexBuilder();
        return ExactComparisons.narrows(rexBuilder, expression)
                && !ExactComparisons.readsGuard(
                        node, ((RexCall) expression).getOperands().get(0));
    }

    /** Finds the narrowing literals and CASE values of one node's expressions. */
    private static final class Visitor extends RexVisitorImpl<Void> {
        private final RelNode node;
        private final List<BigDecimal> literals;

        Visitor(RelNode node, List<BigDecimal> literals) {
            super(true);
            this.node = node;
            this.literals = literals;
        }

        @Override
        public Void visitLiteral(RexLiteral literal) {
            checkLiteral(node, literal, literals);
            return null;
        }

        @Override
        public Void visitCall(RexCall call) {
            if (call.getKind() == SqlKind.CASE) {
                List<RexNode> operands = call.getOperands();
                for (int i = 0; i < operands.size(); i++) {
                    boolean isValue = i % 2 == 1 || i == operands.size() - 1;
                    if (isValue && narrowsUnguarded(node, operands.get(i))) {
                        throw notExact((RexCall) operands.get(i));
                    }
                }
            }
            return super.visitCall(call);
        }

        @Override
        public Void visitSubQuery(RexSubQuery subQuery) {
            check(subQuery.rel, literals);
            return super.visitSubQuery(subQuery);
        }
    }

    /** Throws when {@code literal} is one of {@code literals} with places dropped by its type. */
    private static void checkLiteral(RelNode node, RexLiteral literal, List<BigDecimal> literals) {
        RelDataType type = literal.getType();
        int max = node.getCluster().getTypeFactory().getTypeSystem().getMaxPrecision(SqlTypeName.DECIMAL);
        if (type.getSqlTypeName() != SqlTypeName.DECIMAL || type.getPrecision() != max || literals.isEmpty()) return;
        BigDecimal value = literal.getValueAs(BigDecimal.class);
        if (value == null) return;
        BigDecimal step = BigDecimal.ONE.movePointLeft(type.getScale());
        for (BigDecimal original : literals) {
            if (original.scale() > type.getScale()
                    && original.subtract(value.abs()).abs().compareTo(step) < 0) {
                throw new IllegalStateException("The literal " + original.toPlainString()
                        + " cannot be given its common type with the other values here, "
                        + type.getFullTypeString().replace(" NOT NULL", "")
                        + ", which would drop decimal places; cast the other values to a DECIMAL that holds"
                        + " every value, with fewer integer digits");
            }
        }
    }

    private static IllegalStateException notExact(RexCall cast) {
        RelDataType source = cast.getOperands().get(0).getType();
        return new IllegalStateException("A " + source.getFullTypeString().replace(" NOT NULL", "")
                + " cannot be given its common type with the other values here, "
                + cast.getType().getFullTypeString().replace(" NOT NULL", "")
                + ", which would drop decimal places; cast the values to a DECIMAL that holds every value,"
                + " with fewer integer digits");
    }
}
