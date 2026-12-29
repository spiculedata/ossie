/*
 *   Copyright 2026 Spicule Ltd
 *   Apache License, Version 2.0.
 */
package bi.saiku.ossie.sql.internal;

import bi.saiku.ossie.model.Metric;
import bi.saiku.ossie.sql.OssieQueryException;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import org.apache.calcite.sql.SqlCall;
import org.apache.calcite.sql.SqlIdentifier;
import org.apache.calcite.sql.SqlKind;
import org.apache.calcite.sql.SqlNode;
import org.apache.calcite.sql.util.SqlBasicVisitor;
import org.apache.calcite.sql.util.SqlShuttle;

/**
 * Splits a model-scoped metric into components ({@code wide_table_semantics.md}, Section 5.2) and
 * rejects the expressions that section rules out:
 *
 * <ul>
 *   <li>a field reference outside every aggregate: {@code E_UNAGGREGATED_FINER_GRAIN_REFERENCE};
 *   <li>a window function: {@code E_DEFERRED_WINDOWED_METRIC};
 *   <li>an aggregate whose arguments read several datasets or none, or whose {@code FILTER} reads a
 *       dataset other than its arguments': {@code E_AMBIGUOUS_MEASURE_GRAIN}.
 * </ul>
 */
final class MetricSplitter extends SqlShuttle {

    static final String E_UNAGGREGATED = "E_UNAGGREGATED_FINER_GRAIN_REFERENCE";
    static final String E_WINDOWED = "E_DEFERRED_WINDOWED_METRIC";
    static final String E_GRAIN = "E_AMBIGUOUS_MEASURE_GRAIN";

    private final FieldNameResolver resolver;
    private final String label;
    private final List<MetricComponents.Component> components = new ArrayList<>();

    private MetricSplitter(FieldNameResolver resolver, String label) {
        this.resolver = resolver;
        this.label = label;
    }

    static MetricComponents split(FieldNameResolver resolver, Metric metric) {
        String label = "model metric '" + metric.getName() + "'";
        SqlNode parsed = resolver.parseModelMetric(metric, label);
        rejectWindows(parsed, label);
        MetricSplitter splitter = new MetricSplitter(resolver, label);
        SqlNode template = parsed.accept(splitter);
        return new MetricComponents(metric.getName(), template, splitter.components);
    }

    private static void rejectWindows(SqlNode parsed, String label) {
        parsed.accept(new SqlBasicVisitor<Void>() {
            @Override
            public Void visit(SqlCall call) {
                if (call.getKind() == SqlKind.OVER) {
                    throw new OssieQueryException(
                            E_WINDOWED,
                            "Ossie " + label + " contains the window function " + call
                                    + "; windowed model metrics are deferred by the wide-table specification");
                }
                return super.visit(call);
            }
        });
    }

    @Override
    public SqlNode visit(SqlIdentifier id) {
        SqlCall niladic = id.isStar() ? null : ResolvingShuttle.nullaryCall(id);
        if (niladic != null) return niladic;
        throw new OssieQueryException(
                E_UNAGGREGATED,
                "Ossie " + label + " refers to '" + id
                        + "' outside every aggregate; a model metric reads fields only inside aggregate calls"
                        + " (e.g. SUM(dataset.field)) or through AGG(dataset.metric)");
    }

    @Override
    public SqlNode visit(SqlCall call) {
        if (call.getKind().belongsTo(SqlKind.QUERY)) {
            throw new IllegalArgumentException("Ossie " + label + " contains a subquery (" + call
                    + "); Ossie expressions cannot contain subqueries");
        }
        if (ResolvingShuttle.isAgg(call)) return add(aggComponent(call));
        if (MetricComponents.isAggregateCall(call)) return add(aggregateComponent(call));
        return super.visit(call);
    }

    private SqlNode add(MetricComponents.Component component) {
        components.add(component);
        return MetricComponents.placeholder(components.size() - 1);
    }

    /** {@code AGG(dataset.metric)}: one component evaluated as that dataset metric. */
    private MetricComponents.Component aggComponent(SqlCall call) {
        FieldNameResolver.ResolvedNode resolved = resolver.resolveInModelMetric(call, label);
        return new MetricComponents.Component(resolved.datasets().get(0), resolved.node());
    }

    /** An aggregate call: its home is the one dataset its arguments read. */
    private MetricComponents.Component aggregateComponent(SqlCall call) {
        SqlCall aggregate = MetricComponents.unwrapAggregate(call);
        FieldNameResolver.ResolvedNode arguments = resolver.resolveInModelMetric(aggregate, label);
        String home = homeOf(aggregate, arguments.datasets());
        if (aggregate == call) return new MetricComponents.Component(home, arguments.node());
        List<SqlNode> operands = new ArrayList<>();
        operands.add(arguments.node());
        Set<String> clauseDatasets = new LinkedHashSet<>();
        for (SqlNode operand : call.getOperandList().subList(1, call.operandCount())) {
            FieldNameResolver.ResolvedNode resolved = resolver.resolveInModelMetric(operand, label);
            operands.add(resolved.node());
            if (call.getKind() == SqlKind.FILTER) clauseDatasets.addAll(resolved.datasets());
            else if (!resolved.datasets().stream().allMatch(home::equals)) throw severalDatasets(call);
        }
        clauseDatasets.remove(home);
        if (!clauseDatasets.isEmpty()) {
            throw new OssieQueryException(
                    E_GRAIN,
                    "Ossie " + label + " filters the aggregate " + aggregate
                            + " of dataset '" + home + "' on dataset(s) " + clauseDatasets
                            + "; an aggregate's FILTER may read only the dataset its arguments read");
        }
        return new MetricComponents.Component(
                home, call.getOperator().createCall(call.getFunctionQuantifier(), call.getParserPosition(), operands));
    }

    private String homeOf(SqlCall aggregate, List<String> datasets) {
        if (datasets.size() == 1) return datasets.get(0);
        if (datasets.isEmpty()) {
            throw new OssieQueryException(
                    E_GRAIN,
                    "Ossie " + label + " has the aggregate " + aggregate
                            + ", whose arguments read no dataset, so it has no home dataset; use a dataset-scoped"
                            + " metric (e.g. COUNT(*) on the dataset) and AGG(dataset.metric)");
        }
        throw severalDatasets(aggregate);
    }

    private OssieQueryException severalDatasets(SqlCall aggregate) {
        return new OssieQueryException(
                E_GRAIN,
                "Ossie " + label + " has the aggregate " + aggregate
                        + ", whose arguments read more than one dataset; each aggregate of a model metric must read"
                        + " one dataset (cross-dataset aggregates are deferred by the wide-table specification)");
    }
}
