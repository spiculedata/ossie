/*
 *   Copyright 2026 Spicule Ltd
 *   Apache License, Version 2.0.
 */
package bi.saiku.ossie.sql.internal;

import java.math.BigDecimal;
import java.sql.SQLDataException;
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
import org.apache.calcite.rel.core.TableScan;
import org.apache.calcite.rel.type.RelDataType;
import org.apache.calcite.rex.RexCall;
import org.apache.calcite.rex.RexDynamicParam;
import org.apache.calcite.rex.RexNode;
import org.apache.calcite.rex.RexShuttle;
import org.apache.calcite.runtime.Hook;
import org.apache.calcite.schema.Table;
import org.apache.calcite.sql.SqlKind;
import org.apache.calcite.sql.type.SqlTypeName;
import org.apache.calcite.sql.type.SqlTypeUtil;
import org.apache.calcite.tools.Program;
import org.apache.calcite.tools.Programs;
import org.apache.calcite.util.Holder;

/**
 * Refuses a bound parameter value that does not fit the type Calcite gave the parameter. Calcite
 * types {@code ?} from what it meets ({@code b + ?} is BIGINT, {@code COALESCE(d, ?)} is d's
 * DECIMAL) and the generated code then reads the bound value as that type: 1.5 was read as 1, and
 * 3000000000 as an INTEGER wrapped to -1294967296, with no error.
 *
 * <p>Through the global {@link Hook#PROGRAM}, a statement over an Ossie table gets a check on top
 * of its plan that runs when the statement is executed, before any row is read. It reads each
 * bound value of an exact numeric parameter (integer or DECIMAL) and fails if the value would
 * change in that type. A parameter that is only an operand of a comparison pushed down to the
 * warehouse is not checked: the warehouse receives the value as bound and compares it exactly.
 * Other Calcite connections in the same JVM are unchanged.
 */
public final class ParameterFit {

    /** Part of the error message for a value that does not fit. */
    static final String FIT_ERROR = "does not fit";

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
        if (!parameters.isOssie || parameters.types.isEmpty()) return rel;
        return new ParameterCheck(rel.getCluster(), rel.getTraitSet(), rel, spec(parameters.types));
    }

    /** {@code index:TYPE:precision:scale} for each parameter, joined by {@code ;}. */
    private static String spec(Map<Integer, RelDataType> types) {
        StringBuilder b = new StringBuilder();
        for (Map.Entry<Integer, RelDataType> e : types.entrySet()) {
            RelDataType t = e.getValue();
            if (b.length() > 0) b.append(';');
            b.append(e.getKey())
                    .append(':')
                    .append(t.getSqlTypeName())
                    .append(':')
                    .append(t.getPrecision())
                    .append(':')
                    .append(t.getScale());
        }
        return b.toString();
    }

    /**
     * Called by the generated code: fails if a bound value in {@code root} does not fit its
     * parameter's type in {@code spec}. Unchecked, as the generated code declares no exception;
     * the driver reports it as an SQLException.
     */
    public static void check(DataContext root, String spec) {
        for (String entry : spec.split(";")) {
            String[] p = entry.split(":");
            int index = Integer.parseInt(p[0]);
            Object value = root.get("?" + index);
            BigDecimal number = number(value);
            if (number == null) continue;
            SqlTypeName type = SqlTypeName.valueOf(p[1]);
            int precision = Integer.parseInt(p[2]);
            int scale = Integer.parseInt(p[3]);
            if (!fits(number, type, precision, scale)) {
                String typeName =
                        type == SqlTypeName.DECIMAL ? "DECIMAL(" + precision + ", " + scale + ")" : type.getName();
                String message = ("Parameter " + (index + 1) + " is " + value + ", which " + FIT_ERROR
                        + " the type it is given here, " + typeName + ", and would be changed; cast the parameter"
                        + " to a type that holds the value, for example CAST(? AS DECIMAL(19, 4))");
                throw new IllegalArgumentException(message, new SQLDataException(message));
            }
        }
    }

    /** {@code value} as a number, or null when it is not one this check reads. */
    private static BigDecimal number(Object value) {
        if (value instanceof BigDecimal bd) return bd;
        if (value instanceof Double || value instanceof Float) {
            double d = ((Number) value).doubleValue();
            return Double.isFinite(d) ? BigDecimal.valueOf(d) : null;
        }
        if (value instanceof Number n) return new BigDecimal(n.toString());
        if (value instanceof String s) {
            try {
                return new BigDecimal(s.trim());
            } catch (NumberFormatException e) {
                return null;
            }
        }
        return null;
    }

    private static boolean fits(BigDecimal value, SqlTypeName type, int precision, int scale) {
        BigDecimal stripped = value.stripTrailingZeros();
        return switch (type) {
            case TINYINT -> isIntegralWithin(stripped, Byte.MIN_VALUE, Byte.MAX_VALUE);
            case SMALLINT -> isIntegralWithin(stripped, Short.MIN_VALUE, Short.MAX_VALUE);
            case INTEGER -> isIntegralWithin(stripped, Integer.MIN_VALUE, Integer.MAX_VALUE);
            case BIGINT -> isIntegralWithin(stripped, Long.MIN_VALUE, Long.MAX_VALUE);
            case DECIMAL ->
                Math.max(stripped.scale(), 0) <= scale && stripped.precision() - stripped.scale() <= precision - scale;
            default -> true;
        };
    }

    private static boolean isIntegralWithin(BigDecimal value, long min, long max) {
        return value.scale() <= 0
                && value.compareTo(BigDecimal.valueOf(min)) >= 0
                && value.compareTo(BigDecimal.valueOf(max)) <= 0;
    }

    /** Collects the exact numeric parameters to check, and whether an Ossie table is read. */
    private static final class Parameters extends RelVisitor {
        final Map<Integer, RelDataType> types = new TreeMap<>();
        boolean isOssie;

        @Override
        public void visit(RelNode node, int ordinal, RelNode parent) {
            if (node instanceof TableScan scan && isOssieTable(scan)) isOssie = true;
            boolean pushed = node.getConvention() instanceof JdbcConvention;
            node.accept(new RexShuttle() {
                @Override
                public RexNode visitCall(RexCall call) {
                    if (!pushed || !call.isA(SqlKind.COMPARISON)) return super.visitCall(call);
                    for (RexNode operand : call.getOperands()) {
                        if (!(operand instanceof RexDynamicParam)) operand.accept(this);
                    }
                    return call;
                }

                @Override
                public RexNode visitDynamicParam(RexDynamicParam param) {
                    if (SqlTypeUtil.isExactNumeric(param.getType())) types.put(param.getIndex(), param.getType());
                    return param;
                }
            });
            super.visit(node, ordinal, parent);
        }

        private static boolean isOssieTable(TableScan scan) {
            Table table = scan.getTable().unwrap(Table.class);
            return table instanceof WarehouseTable
                    || table instanceof OssieDatasetTable
                    || table instanceof OssieMetricViewTable
                    || table instanceof OssieRelationshipViewTable;
        }
    }

    /** Runs {@link #check} when the statement is executed, then reads its input. */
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
                    Expressions.call(ParameterFit.class, "check", DataContext.ROOT, Expressions.constant(spec))));
            for (Statement statement : input.block.statements) block.add(statement);
            return implementor.result(input.physType, block.toBlock());
        }
    }
}
