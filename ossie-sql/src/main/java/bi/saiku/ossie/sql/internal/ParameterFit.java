/*
 *   Copyright 2026 Spicule Ltd
 *   Apache License, Version 2.0.
 */
package bi.saiku.ossie.sql.internal;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;
import org.apache.calcite.DataContext;
import org.apache.calcite.adapter.enumerable.EnumerableRel;
import org.apache.calcite.adapter.enumerable.EnumerableRelImplementor;
import org.apache.calcite.adapter.jdbc.JdbcConvention;
import org.apache.calcite.linq4j.tree.BlockBuilder;
import org.apache.calcite.linq4j.tree.Expressions;
import org.apache.calcite.linq4j.tree.Statement;
import org.apache.calcite.plan.RelOptCluster;
import org.apache.calcite.plan.RelTraitSet;
import org.apache.calcite.rel.RelNode;
import org.apache.calcite.rel.RelVisitor;
import org.apache.calcite.rel.RelWriter;
import org.apache.calcite.rel.SingleRel;
import org.apache.calcite.rel.core.Sort;
import org.apache.calcite.rel.core.TableScan;
import org.apache.calcite.rex.RexCall;
import org.apache.calcite.rex.RexDynamicParam;
import org.apache.calcite.rex.RexNode;
import org.apache.calcite.rex.RexShuttle;
import org.apache.calcite.runtime.Hook;
import org.apache.calcite.schema.Table;
import org.apache.calcite.sql.SqlDialect;
import org.apache.calcite.sql.SqlKind;
import org.apache.calcite.tools.Program;
import org.apache.calcite.tools.Programs;
import org.apache.calcite.util.Holder;
import org.checkerframework.checker.nullness.qual.Nullable;

/**
 * Refuses a bound parameter value that the statement would not use as bound. Calcite types {@code
 * ?} from what it meets ({@code b + ?} is BIGINT, {@code COALESCE(d, ?)} is d's DECIMAL) and the
 * generated code then reads the bound value as that type: 1.5 was read as 1, and 3000000000 as an
 * INTEGER wrapped to -1294967296, with no error.
 *
 * <p>Through the global {@link Hook#PROGRAM}, a statement over an Ossie table gets a check on top
 * of its plan that runs when the statement is executed, before any row is read ({@link
 * ParameterValues}). A parameter that is only an operand of a comparison pushed down to the
 * warehouse is not checked for fit: the warehouse receives the value as bound and compares it
 * exactly. LIMIT and OFFSET pushed down take any BIGINT. Other Calcite connections in the same JVM
 * are unchanged.
 */
public final class ParameterFit {

    private static final AtomicBoolean INSTALLED = new AtomicBoolean();

    private ParameterFit() {}

    /** Registers the check once per JVM. */
    static void install() {
        if (!INSTALLED.compareAndSet(false, true)) return;
        Hook.PROGRAM.add((Consumer<Holder<Program>>) holder -> {
            Program inner = holder.get() == null ? Programs.standard() : holder.get();
            holder.set((planner, rel, traits, materializations, lattices) ->
                    withCheck(inner.run(planner, rel, traits, materializations, lattices)));
        });
    }

    /** {@code rel} under a check of its parameters, if it reads an Ossie table and has any to check. */
    static RelNode withCheck(RelNode rel) {
        if (!(rel instanceof EnumerableRel)) return rel;
        Parameters parameters = new Parameters();
        parameters.go(rel);
        if (!parameters.isOssie || parameters.uses.isEmpty()) return rel;
        String spec = ParameterValues.spec(parameters.uses.values());
        return new ParameterCheck(rel.getCluster(), rel.getTraitSet(), rel, spec);
    }

    /** Collects the parameters to check, how each is used, and whether an Ossie table is read. */
    private static final class Parameters extends RelVisitor {
        final Map<Integer, ParameterValues.Use> uses = new TreeMap<>();
        boolean isOssie;

        @Override
        public void visit(RelNode node, int ordinal, RelNode parent) {
            if (node instanceof TableScan scan && isOssieTable(scan)) isOssie = true;
            SqlDialect dialect = node.getConvention() instanceof JdbcConvention jdbc ? jdbc.dialect : null;
            boolean pushed = dialect != null;
            List<RexNode> limits = pushed && node instanceof Sort sort ? limits(sort) : List.of();
            node.accept(new RexShuttle() {
                @Override
                public RexNode visitCall(RexCall call) {
                    if (!pushed || !call.isA(SqlKind.COMPARISON)) return super.visitCall(call);
                    for (RexNode operand : call.getOperands()) {
                        if (operand instanceof RexDynamicParam param)
                            add(param, ParameterValues.Role.COMPARED, dialect);
                        else operand.accept(this);
                    }
                    return call;
                }

                @Override
                public RexNode visitDynamicParam(RexDynamicParam param) {
                    boolean isLimit = limits.stream().anyMatch(param::equals);
                    add(param, isLimit ? ParameterValues.Role.LIMIT : ParameterValues.Role.VALUE, dialect);
                    return param;
                }
            });
            super.visit(node, ordinal, parent);
        }

        /** @param dialect the dialect of the pushed-down SQL {@code param} is in, or null when Calcite reads it */
        private void add(RexDynamicParam param, ParameterValues.Role role, @Nullable SqlDialect dialect) {
            // A datetime the dialect marks reaches the warehouse as text, not as Calcite's number.
            boolean pushed = dialect != null && !DatetimeParameters.isMarkedBy(dialect, param);
            ParameterValues.Use use = ParameterValues.Use.of(param.getIndex(), param.getType(), role, pushed);
            if (use != null) uses.merge(use.index(), use, ParameterValues.Use::merge);
        }

        private static List<RexNode> limits(Sort sort) {
            List<RexNode> limits = new ArrayList<>(2);
            if (sort.offset != null) limits.add(sort.offset);
            if (sort.fetch != null) limits.add(sort.fetch);
            return limits;
        }

        private static boolean isOssieTable(TableScan scan) {
            Table table = scan.getTable().unwrap(Table.class);
            return table instanceof WarehouseTable
                    || table instanceof OssieDatasetTable
                    || table instanceof OssieMetricViewTable
                    || table instanceof OssieRelationshipViewTable;
        }
    }

    /** Runs {@link ParameterValues#check} when the statement is executed, then reads its input. */
    static final class ParameterCheck extends SingleRel implements EnumerableRel {
        private final String spec;

        ParameterCheck(RelOptCluster cluster, RelTraitSet traits, RelNode input, String spec) {
            super(cluster, traits, input);
            this.spec = spec;
        }

        @Override
        public RelNode copy(RelTraitSet traitSet, List<RelNode> inputs) {
            return new ParameterCheck(getCluster(), traitSet, sole(inputs), spec);
        }

        @Override
        public RelWriter explainTerms(RelWriter pw) {
            return super.explainTerms(pw).item("parameters", spec);
        }

        @Override
        public Result implement(EnumerableRelImplementor implementor, Prefer pref) {
            Result input = implementor.visitChild(this, 0, (EnumerableRel) getInput(), pref);
            BlockBuilder block = new BlockBuilder();
            block.add(Expressions.statement(
                    Expressions.call(ParameterValues.class, "check", DataContext.ROOT, Expressions.constant(spec))));
            for (Statement statement : input.block.statements) block.add(statement);
            return implementor.result(input.physType, block.toBlock());
        }
    }
}
