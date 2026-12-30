/*
 *   Copyright 2026 Spicule Ltd
 *   Apache License, Version 2.0.
 */
package bi.saiku.ossie.sql.internal;

import java.util.List;
import java.util.Locale;
import java.util.Map;
import org.apache.calcite.plan.RelOptLattice;
import org.apache.calcite.plan.RelOptMaterialization;
import org.apache.calcite.plan.RelOptPlanner;
import org.apache.calcite.plan.RelTraitSet;
import org.apache.calcite.rel.RelHomogeneousShuttle;
import org.apache.calcite.rel.RelNode;
import org.apache.calcite.rel.type.RelDataType;
import org.apache.calcite.rex.RexBuilder;
import org.apache.calcite.rex.RexCall;
import org.apache.calcite.rex.RexDynamicParam;
import org.apache.calcite.rex.RexLiteral;
import org.apache.calcite.rex.RexNode;
import org.apache.calcite.rex.RexShuttle;
import org.apache.calcite.rex.RexSubQuery;
import org.apache.calcite.rex.RexUtil;
import org.apache.calcite.sql.SqlKind;
import org.apache.calcite.sql.fun.SqlStdOperatorTable;
import org.apache.calcite.sql.type.SqlTypeFamily;
import org.apache.calcite.sql.type.SqlTypeName;
import org.apache.calcite.tools.Program;
import org.apache.calcite.tools.Programs;
import org.apache.calcite.util.Holder;
import org.apache.calcite.util.Sarg;
import org.checkerframework.checker.nullness.qual.Nullable;

/**
 * Comparisons of an untyped column with character literals, made between the column's text and the
 * literal. A BI filter on a {@code uuid}, an {@code ENUM} or an {@code INET6} column is such a
 * comparison ({@code col IN ('...')}); written as it is, the warehouse would read the literal as a
 * value of the column's type by its own rules. As {@code CAST(col AS VARCHAR) = 'literal'} the
 * result is text equality on every warehouse.
 *
 * <p>Only the types whose text is their value, written one way, are compared so (the warehouse's
 * type name, any case): {@code uuid} and {@code macaddr}/{@code macaddr8} (Postgres), {@code UUID}
 * (H2, DuckDB, MariaDB), {@code ENUM} (H2), {@code INET4} and {@code INET6} (MariaDB). Each of
 * these is written in lower case, so for all but {@code ENUM} the literal is compared in lower case
 * too: {@code 'A0EEBC99-...'} matches the UUID {@code a0eebc99-...}, as the warehouses' own UUID
 * comparison does. A literal in another spelling of the value (an IPv6 address not in its shortest
 * form, a MAC address with dashes) matches nothing. {@code ENUM} labels compare with their case.
 *
 * <p>Other untyped types are not compared with literals ({@link UntypedColumnUses} refuses it):
 * a JSON value's text is not the value ({@code "7abc"} with its quotes), a Postgres {@code inet}
 * host is written with its mask ({@code 10.0.0.7/32}), and the text of a time zone type depends on
 * the session's zone.
 */
final class UntypedText {

    /** The type names compared as text, upper-cased, and whether the literal is lower-cased. */
    private static final Map<String, Boolean> TEXT_TYPES = Map.of(
            "UUID", true,
            "MACADDR", true,
            "MACADDR8", true,
            "INET4", true,
            "INET6", true,
            "ENUM", false);

    private UntypedText() {}

    /** Whether {@code call} is an equality of a text-compared column with a character literal. */
    static boolean isTextEquality(RexCall call, RelNode node) {
        return textOperand(call, node) >= 0;
    }

    /** Whether {@code call} is an {@code IN} or {@code NOT IN} of character literals on such a column. */
    static boolean isTextSearch(RexCall call, RelNode node) {
        if (call.getKind() != SqlKind.SEARCH) return false;
        if (!isTextType(UntypedOperands.typeName(call.getOperands().get(0), node))) return false;
        RexLiteral literal = (RexLiteral) call.getOperands().get(1);
        Sarg<?> sarg = literal.getValueAs(Sarg.class);
        return sarg != null
                && (sarg.isPoints() || sarg.isComplementedPoints())
                && SqlTypeFamily.CHARACTER.contains(literal.getType());
    }

    /**
     * The index of the untyped operand of an equality {@code call} between a text-compared column
     * and a character literal, or -1.
     */
    private static int textOperand(RexCall call, RelNode node) {
        if (call.getOperands().size() != 2) return -1;
        for (int i = 0; i < 2; i++) {
            RexNode column = call.getOperands().get(i);
            RexNode other = call.getOperands().get(1 - i);
            if (UntypedOperands.isUntyped(column.getType())
                    && characterLiteral(other) != null
                    && isTextType(UntypedOperands.typeName(column, node))) {
                return i;
            }
        }
        return -1;
    }

    /**
     * {@code e} without casts when it is a character literal or a parameter, else null. A parameter
     * compared with an untyped column has no type of its own (a shelf filter's values are bound as
     * strings); it is compared as text, as a literal is.
     */
    private static @Nullable RexNode characterLiteral(RexNode e) {
        RexNode n = e;
        while (n.getKind() == SqlKind.CAST) n = ((RexCall) n).getOperands().get(0);
        if (n instanceof RexDynamicParam) return n;
        return n instanceof RexLiteral && SqlTypeFamily.CHARACTER.contains(n.getType()) ? n : null;
    }

    /** {@code typeName} without its parameters ({@code ENUM('b', 'a')} is {@code ENUM}), upper-cased. */
    private static String baseName(String typeName) {
        int paren = typeName.indexOf('(');
        return (paren < 0 ? typeName : typeName.substring(0, paren)).trim().toUpperCase(Locale.ROOT);
    }

    private static boolean isTextType(@Nullable String typeName) {
        return typeName != null && TEXT_TYPES.containsKey(baseName(typeName));
    }

    private static boolean lowersLiteral(@Nullable String typeName) {
        return typeName != null && TEXT_TYPES.getOrDefault(baseName(typeName), false);
    }

    /**
     * Puts the text comparison step in front of the statement program in {@code holder}: the one
     * another {@link org.apache.calcite.runtime.Hook#PROGRAM} handler set, or Calcite's standard
     * program. A program this method made is left as it is.
     */
    static void wrapProgram(Holder<Program> holder) {
        Program current = holder.get();
        if (current instanceof TextComparisonsFirst) return;
        holder.set(new TextComparisonsFirst(current == null ? Programs.standard() : current));
    }

    /** A statement program that first makes comparisons with literals text comparisons. */
    private record TextComparisonsFirst(Program program) implements Program {
        @Override
        public RelNode run(
                RelOptPlanner planner,
                RelNode rel,
                RelTraitSet requiredOutputTraits,
                List<RelOptMaterialization> materializations,
                List<RelOptLattice> lattices) {
            return program.run(planner, rewrite(rel), requiredOutputTraits, materializations, lattices);
        }
    }

    /** {@code rel} with each comparison of a text-compared column with literals made on its text. */
    static RelNode rewrite(RelNode rel) {
        if (UntypedColumnUses.warehouseScans(rel).isEmpty()) return rel;
        return rel.accept(new RelHomogeneousShuttle() {
            @Override
            public RelNode visit(RelNode other) {
                RelNode visited = super.visit(other);
                return visited.accept(new Comparisons(visited, this));
            }
        });
    }

    /** Rewrites the comparisons in the expressions of {@code node}, and its sub-queries. */
    private static final class Comparisons extends RexShuttle {
        private final RelNode node;
        private final RelHomogeneousShuttle plan;
        private final RexBuilder rex;

        Comparisons(RelNode node, RelHomogeneousShuttle plan) {
            this.node = node;
            this.plan = plan;
            this.rex = node.getCluster().getRexBuilder();
        }

        @Override
        public RexNode visitSubQuery(RexSubQuery subQuery) {
            RexSubQuery visited = (RexSubQuery) super.visitSubQuery(subQuery);
            RelNode rel = visited.rel.accept(plan);
            return rel == visited.rel ? visited : visited.clone(rel);
        }

        @Override
        public RexNode visitCall(RexCall call) {
            RexCall visited = (RexCall) super.visitCall(call);
            if (isTextSearch(visited, node)) {
                return RexUtil.expandSearch(rex, null, visited).accept(this);
            }
            int i = textOperand(visited, node);
            if (i < 0) return visited;
            RexNode column = visited.getOperands().get(i);
            RexNode value = characterLiteral(visited.getOperands().get(1 - i));
            boolean lowers = lowersLiteral(UntypedOperands.typeName(column, node));
            RelDataType varchar = rex.getTypeFactory()
                    .createTypeWithNullability(
                            rex.getTypeFactory().createSqlType(SqlTypeName.VARCHAR),
                            column.getType().isNullable());
            RexNode left = rex.makeCast(varchar, column);
            RexNode right;
            if (value instanceof RexLiteral literal) {
                String text = literal.getValueAs(String.class);
                right = rex.makeLiteral(lowers ? text.toLowerCase(Locale.ROOT) : text);
            } else {
                RexNode text = SqlTypeFamily.CHARACTER.contains(value.getType()) ? value : rex.makeCast(varchar, value);
                right = lowers ? rex.makeCall(SqlStdOperatorTable.LOWER, text) : text;
            }
            return rex.makeCall(visited.getOperator(), i == 0 ? List.of(left, right) : List.of(right, left));
        }
    }
}
