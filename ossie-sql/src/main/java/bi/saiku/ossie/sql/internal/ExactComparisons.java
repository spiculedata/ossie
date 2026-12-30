/*
 *   Copyright 2026 Spicule Ltd
 *   Apache License, Version 2.0.
 */
package bi.saiku.ossie.sql.internal;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;
import org.apache.calcite.rel.RelHomogeneousShuttle;
import org.apache.calcite.rel.RelNode;
import org.apache.calcite.rel.core.Aggregate;
import org.apache.calcite.rel.core.Correlate;
import org.apache.calcite.rel.core.Filter;
import org.apache.calcite.rel.core.Join;
import org.apache.calcite.rel.core.Project;
import org.apache.calcite.rel.core.SetOp;
import org.apache.calcite.rel.core.Sort;
import org.apache.calcite.rel.core.TableScan;
import org.apache.calcite.rel.core.Values;
import org.apache.calcite.rel.type.RelDataType;
import org.apache.calcite.rex.RexBuilder;
import org.apache.calcite.rex.RexCall;
import org.apache.calcite.rex.RexInputRef;
import org.apache.calcite.rex.RexLiteral;
import org.apache.calcite.rex.RexNode;
import org.apache.calcite.rex.RexShuttle;
import org.apache.calcite.rex.RexSubQuery;
import org.apache.calcite.runtime.Hook;
import org.apache.calcite.sql.SqlBasicTypeNameSpec;
import org.apache.calcite.sql.SqlCall;
import org.apache.calcite.sql.SqlDataTypeSpec;
import org.apache.calcite.sql.SqlKind;
import org.apache.calcite.sql.SqlLiteral;
import org.apache.calcite.sql.SqlNode;
import org.apache.calcite.sql.SqlNumericLiteral;
import org.apache.calcite.sql.fun.SqlStdOperatorTable;
import org.apache.calcite.sql.type.SqlTypeName;
import org.apache.calcite.sql.util.SqlBasicVisitor;
import org.apache.calcite.tools.Program;
import org.apache.calcite.tools.Programs;
import org.apache.calcite.util.Holder;

/**
 * Comparisons that Calcite would make in a DECIMAL too narrow for both operands are made exactly,
 * or fail with an error that says so.
 *
 * <p>Calcite compares two exact numbers in their least restrictive DECIMAL type, which has at most
 * the type system's precision (38, or 19 on a connection with Calcite's default type system) and
 * keeps the integer digits by dropping decimal places. A {@code DECIMAL(38, 0)} column compared with
 * {@code 1.2345} was compared with {@code CAST(1.2345 AS DECIMAL(38, 0))}, that is {@code 1}, and
 * {@code k = 1.2345} held for {@code k = 1}. Such a cast, to the type system's full precision with
 * fewer decimal places than its operand, in an operand of a comparison, is here:
 *
 * <ul>
 *   <li>for a literal, replaced by the exact comparison: {@code k = 1.2345} is FALSE (NULL for a
 *       NULL {@code k}), {@code k < 1.2345} is {@code k <= 1}, {@code k > 1.2345} is {@code k >= 2}
 *       (bounds at the scale of the comparison type, which holds every value of {@code k});
 *   <li>for any other operand (a column of a narrower type with more decimal places), an error.
 * </ul>
 *
 * <p>An explicit {@code CAST} looks the same, so in a statement that casts to a DECIMAL of 19 or
 * more digits a literal comparison that would drop places fails too, rather than being made exact
 * where the cast may have been meant.
 *
 * <p>The cast is visible only in the plan as converted: Calcite folds it when it trims the plan. So
 * the converted plan is checked through the global {@link Hook#CONVERTED} ({@link #install}); when
 * it has such a comparison, the rewritten plan replaces the trimmed one when the statement is
 * optimized ({@link Hook#PROGRAM}). The hooks act only on statements with such a comparison, which
 * every Calcite connection in the JVM gets wrong the same way.
 */
final class ExactComparisons {

    private static final AtomicBoolean INSTALLED = new AtomicBoolean();

    /** The statement being prepared on this thread, from its parse tree to its optimization. */
    private static final ThreadLocal<Statement> STATEMENT = new ThreadLocal<>();

    private static final Set<SqlKind> COMPARISONS = Set.of(
            SqlKind.EQUALS,
            SqlKind.NOT_EQUALS,
            SqlKind.LESS_THAN,
            SqlKind.LESS_THAN_OR_EQUAL,
            SqlKind.GREATER_THAN,
            SqlKind.GREATER_THAN_OR_EQUAL,
            SqlKind.IS_DISTINCT_FROM,
            SqlKind.IS_NOT_DISTINCT_FROM);

    /** An explicit cast to a DECIMAL of at least this many digits may be one Calcite also writes. */
    private static final int WIDE_CAST_DIGITS = 19;

    private ExactComparisons() {}

    /** What a statement's preparation has found so far. */
    private static final class Statement {
        final boolean castsToWideDecimal;
        final List<BigDecimal> fractionalLiterals;
        RelNode rewritten;
        RelNode trimmed;

        Statement(boolean castsToWideDecimal, List<BigDecimal> fractionalLiterals) {
            this.castsToWideDecimal = castsToWideDecimal;
            this.fractionalLiterals = fractionalLiterals;
        }
    }

    /** Registers the hooks, once per JVM. */
    static void install() {
        if (!INSTALLED.compareAndSet(false, true)) return;
        Hook.PARSE_TREE.add((Consumer<Object>) args -> {
            STATEMENT.remove();
            if (args instanceof Object[] parsed && parsed.length > 1 && parsed[1] instanceof SqlNode tree) {
                STATEMENT.set(new Statement(castsToWideDecimal(tree), fractionalLiterals(tree)));
            }
        });
        Hook.CONVERTED.add((Consumer<Object>) converted -> {
            if (!(converted instanceof RelNode rel)) return;
            Statement statement = STATEMENT.get();
            boolean explicit = statement == null || statement.castsToWideDecimal;
            ExactCommonTypes.check(rel, statement == null ? List.of() : statement.fractionalLiterals);
            RelNode rewritten = rewrite(rel, explicit);
            if (rewritten == rel) {
                STATEMENT.remove();
                return;
            }
            Statement current = statement == null ? new Statement(true, List.of()) : statement;
            current.rewritten = rewritten;
            STATEMENT.set(current);
        });
        Hook.TRIMMED.add((Consumer<Object>) trimmed -> {
            Statement statement = STATEMENT.get();
            if (statement != null && statement.rewritten != null && trimmed instanceof RelNode rel) {
                statement.trimmed = rel;
            }
        });
        Hook.PROGRAM.add((Consumer<Holder<Program>>) holder -> {
            Program base = holder.get() == null ? Programs.standard() : holder.get();
            holder.set((planner, rel, traits, materializations, lattices) ->
                    base.run(planner, substitute(rel), traits, materializations, lattices));
        });
    }

    /** The rewritten plan in place of {@code rel}, the trimmed plan it was made for. */
    private static RelNode substitute(RelNode rel) {
        Statement statement = STATEMENT.get();
        STATEMENT.remove();
        if (statement == null || statement.rewritten == null) return rel;
        if (statement.trimmed != rel) {
            throw new IllegalStateException("A comparison of DECIMALs in this statement cannot be compared exactly"
                    + " here; cast one side to a DECIMAL that holds both");
        }
        return statement.rewritten;
    }

    /** Whether {@code tree} has a CAST to a DECIMAL of {@value #WIDE_CAST_DIGITS} or more digits. */
    private static boolean castsToWideDecimal(SqlNode tree) {
        boolean[] found = {false};
        tree.accept(new SqlBasicVisitor<Void>() {
            @Override
            public Void visit(SqlCall call) {
                if (call.getKind() == SqlKind.CAST
                        && call.operandCount() > 1
                        && call.operand(1) instanceof SqlDataTypeSpec spec
                        && spec.getTypeNameSpec() instanceof SqlBasicTypeNameSpec name
                        && isDecimal(name.getTypeName().getSimple())
                        && (name.getPrecision() < 0 || name.getPrecision() >= WIDE_CAST_DIGITS)) {
                    found[0] = true;
                }
                return super.visit(call);
            }
        });
        return found[0];
    }

    /** The exact numeric literals of {@code tree} that have decimal places, without sign. */
    private static List<BigDecimal> fractionalLiterals(SqlNode tree) {
        List<BigDecimal> found = new ArrayList<>();
        tree.accept(new SqlBasicVisitor<Void>() {
            @Override
            public Void visit(SqlLiteral literal) {
                if (literal instanceof SqlNumericLiteral numeric && numeric.isExact()) {
                    BigDecimal value =
                            numeric.getValueAs(BigDecimal.class).abs().stripTrailingZeros();
                    if (value.scale() > 0) found.add(value);
                }
                return null;
            }
        });
        return List.copyOf(found);
    }

    private static boolean isDecimal(String typeName) {
        String name = typeName.toUpperCase(java.util.Locale.ROOT);
        return name.equals("DECIMAL") || name.equals("NUMERIC") || name.equals("DEC");
    }

    /** {@code rel} with its narrowing comparisons made exact; {@code rel} itself when it has none. */
    static RelNode rewrite(RelNode rel, boolean explicitCasts) {
        return rel.accept(new RelHomogeneousShuttle() {
            @Override
            public RelNode visit(RelNode other) {
                RelNode node = super.visit(other);
                if (node instanceof Join join) checkJoin(join);
                return node.accept(new Comparisons(node, explicitCasts));
            }
        });
    }

    /** Rewrites the comparisons of one expression. */
    private static final class Comparisons extends RexShuttle {
        private final RexBuilder rexBuilder;
        private final boolean explicitCasts;
        private final RelNode node;

        Comparisons(RelNode node, boolean explicitCasts) {
            this.node = node;
            this.rexBuilder = node.getCluster().getRexBuilder();
            this.explicitCasts = explicitCasts;
        }

        @Override
        public RexNode visitSubQuery(RexSubQuery subQuery) {
            RexSubQuery visited = (RexSubQuery) super.visitSubQuery(subQuery);
            RelNode rel = rewrite(visited.rel, explicitCasts);
            return rel == visited.rel ? visited : visited.clone(rel);
        }

        @Override
        public RexNode visitCall(RexCall original) {
            RexNode visited = super.visitCall(original);
            if (!(visited instanceof RexCall call)
                    || !COMPARISONS.contains(call.getKind())
                    || call.getOperands().size() != 2) {
                return visited;
            }
            for (int side = 0; side < 2; side++) {
                RexNode operand = call.getOperands().get(side);
                if (!narrows(rexBuilder, operand)) continue;
                RexNode other = call.getOperands().get(1 - side);
                RexNode inner = ((RexCall) operand).getOperands().get(0);
                // a guarded column's values need not lie on its type's scale; reading it fails anyway
                if (readsGuard(node, other)) return visited;
                if (!(inner instanceof RexLiteral literal) || explicitCasts) {
                    throw notExact(other.getType(), inner.getType());
                }
                SqlKind kind = side == 0 ? call.getKind().reverse() : call.getKind();
                return exact(kind, other, literal.getValueAs(BigDecimal.class), operand.getType());
            }
            return visited;
        }

        /** {@code a kind value} exactly, for {@code a} whose values all lie on {@code type}'s scale. */
        private RexNode exact(SqlKind kind, RexNode a, BigDecimal value, RelDataType type) {
            int scale = type.getScale();
            RexNode isNull = rexBuilder.makeCall(SqlStdOperatorTable.IS_NULL, a);
            RexNode isNotNull = rexBuilder.makeCall(SqlStdOperatorTable.IS_NOT_NULL, a);
            RexNode unknown =
                    rexBuilder.makeNullLiteral(rexBuilder.getTypeFactory().createSqlType(SqlTypeName.BOOLEAN));
            // NULL for a NULL a, otherwise FALSE / TRUE
            RexNode never = rexBuilder.makeCall(SqlStdOperatorTable.AND, isNull, unknown);
            RexNode always = rexBuilder.makeCall(SqlStdOperatorTable.OR, isNotNull, unknown);
            switch (kind) {
                case EQUALS:
                    return never;
                case NOT_EQUALS:
                    return always;
                case IS_NOT_DISTINCT_FROM:
                    return rexBuilder.makeLiteral(false);
                case IS_DISTINCT_FROM:
                    return rexBuilder.makeLiteral(true);
                default:
                    break;
            }
            boolean below = kind == SqlKind.LESS_THAN || kind == SqlKind.LESS_THAN_OR_EQUAL;
            BigDecimal bound = value.setScale(scale, below ? RoundingMode.FLOOR : RoundingMode.CEILING);
            if (bound.precision() - bound.scale() > type.getPrecision() - scale) {
                // beyond every value of the type
                return below == (bound.signum() > 0) ? always : never;
            }
            RelDataType boundType = rexBuilder.getTypeFactory().createTypeWithNullability(type, false);
            RexNode literal = rexBuilder.makeExactLiteral(bound, boundType);
            return rexBuilder.makeCall(
                    below ? SqlStdOperatorTable.LESS_THAN_OR_EQUAL : SqlStdOperatorTable.GREATER_THAN_OR_EQUAL,
                    a,
                    literal);
        }
    }

    /**
     * Whether {@code expr}, an expression of {@code node}, reads a column through the guard of
     * {@link UntypedGuard}, following its input fields down the plan.
     */
    static boolean readsGuard(RelNode node, RexNode expr) {
        if (UntypedGuard.reads(expr)) return true;
        for (RexNode ref : inputRefs(expr)) {
            if (inputReadsGuard(node, ((RexInputRef) ref).getIndex())) return true;
        }
        return false;
    }

    /** Whether field {@code index} of {@code node}'s inputs, numbered across them, reads a guard. */
    private static boolean inputReadsGuard(RelNode node, int index) {
        int offset = 0;
        for (RelNode input : node.getInputs()) {
            int count = input.getRowType().getFieldCount();
            if (index < offset + count) return outputReadsGuard(input, index - offset);
            offset += count;
        }
        return false;
    }

    /** Whether output field {@code field} of {@code rel} reads a guard. */
    private static boolean outputReadsGuard(RelNode rel, int field) {
        if (rel instanceof Project project)
            return readsGuard(project, project.getProjects().get(field));
        if (rel instanceof Filter || rel instanceof Sort) return outputReadsGuard(rel.getInput(0), field);
        if (rel instanceof Join || rel instanceof Correlate) return inputReadsGuard(rel, field);
        if (rel instanceof SetOp) {
            return rel.getInputs().stream().anyMatch(input -> outputReadsGuard(input, field));
        }
        if (rel instanceof Aggregate aggregate) {
            int groups = aggregate.getGroupCount();
            if (field < groups)
                return outputReadsGuard(
                        aggregate.getInput(), aggregate.getGroupSet().nth(field));
            return aggregate.getAggCallList().get(field - groups).getArgList().stream()
                    .anyMatch(arg -> outputReadsGuard(aggregate.getInput(), arg));
        }
        if (rel instanceof TableScan || rel instanceof Values) return false;
        // a plan this does not follow
        throw new IllegalStateException("A comparison of DECIMALs in this statement cannot be compared exactly"
                + " here; cast one side to a DECIMAL that holds both");
    }

    private static List<RexNode> inputRefs(RexNode expr) {
        List<RexNode> refs = new ArrayList<>();
        expr.accept(new RexShuttle() {
            @Override
            public RexNode visitInputRef(RexInputRef ref) {
                refs.add(ref);
                return ref;
            }
        });
        return refs;
    }

    /** Fails for a join condition that compares an input field that narrows ({@link #narrows}). */
    private static void checkJoin(Join join) {
        int leftCount = join.getLeft().getRowType().getFieldCount();
        RexBuilder rexBuilder = join.getCluster().getRexBuilder();
        join.getCondition().accept(new RexShuttle() {
            @Override
            public RexNode visitCall(RexCall call) {
                if (COMPARISONS.contains(call.getKind()) && call.getOperands().size() == 2) {
                    for (int side = 0; side < 2; side++) {
                        if (!(call.getOperands().get(side) instanceof RexInputRef ref)) continue;
                        int index = ref.getIndex();
                        RelNode input = index < leftCount ? join.getLeft() : join.getRight();
                        int field = index < leftCount ? index : index - leftCount;
                        if (input instanceof Project project
                                && narrows(rexBuilder, project.getProjects().get(field))) {
                            RexNode inner = ((RexCall) project.getProjects().get(field))
                                    .getOperands()
                                    .get(0);
                            throw notExact(call.getOperands().get(1 - side).getType(), inner.getType());
                        }
                    }
                }
                return super.visitCall(call);
            }
        });
    }

    /**
     * Whether {@code node} is a CAST to a DECIMAL of the type system's full precision with fewer
     * decimal places than its operand, as Calcite writes to compare two DECIMALs whose common type
     * does not fit.
     */
    static boolean narrows(RexBuilder rexBuilder, RexNode node) {
        if (node.getKind() != SqlKind.CAST || !(node instanceof RexCall cast)) return false;
        RelDataType target = cast.getType();
        RelDataType source = cast.getOperands().get(0).getType();
        int max = rexBuilder.getTypeFactory().getTypeSystem().getMaxPrecision(SqlTypeName.DECIMAL);
        return target.getSqlTypeName() == SqlTypeName.DECIMAL
                && source.getSqlTypeName() == SqlTypeName.DECIMAL
                && target.getPrecision() == max
                && source.getScale() > target.getScale();
    }

    private static IllegalStateException notExact(RelDataType a, RelDataType b) {
        return new IllegalStateException("A " + a.getFullTypeString().replace(" NOT NULL", "") + " and a "
                + b.getFullTypeString().replace(" NOT NULL", "")
                + " cannot be compared exactly here: their common DECIMAL type would drop decimal places;"
                + " cast one side to a DECIMAL that holds both values, or compare with a literal");
    }
}
