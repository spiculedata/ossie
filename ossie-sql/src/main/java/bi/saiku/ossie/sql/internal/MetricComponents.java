/*
 *   Copyright 2026 Spicule Ltd
 *   Apache License, Version 2.0.
 */
package bi.saiku.ossie.sql.internal;

import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.function.IntFunction;
import org.apache.calcite.sql.SqlCall;
import org.apache.calcite.sql.SqlIdentifier;
import org.apache.calcite.sql.SqlKind;
import org.apache.calcite.sql.SqlNode;
import org.apache.calcite.sql.parser.SqlParserPos;
import org.apache.calcite.sql.util.SqlShuttle;

/**
 * A queried metric split into <b>components</b> ({@code wide_table_semantics.md}, Section 5.2):
 * aggregate expressions over the fields of one <b>home dataset</b> each. A dataset-scoped metric is
 * one component; in a model-scoped metric each aggregate call and each {@code AGG(dataset.metric)}
 * is one. {@code template} is the metric's scalar expression with each component replaced by a
 * placeholder, evaluated from the component values once they are computed.
 *
 * @param metric the metric's name as the query selects it
 * @param template the scalar expression over component placeholders (resolved, not yet rendered)
 * @param components the components, in placeholder order
 */
record MetricComponents(String metric, SqlNode template, List<Component> components) {

    /** Value of a component over no rows ({@code wide_table_semantics.md}, Section 5.2). */
    enum EmptyValue {
        /** NULL, as for {@code SUM}, {@code AVG}, {@code MIN} or {@code MAX}. */
        NULL,
        /** 0, as for {@code COUNT}. */
        ZERO,
        /** Any other value, e.g. {@code COALESCE(SUM(x), 0)}: evaluated over no rows. */
        COMPUTED
    }

    /**
     * One component.
     *
     * @param home the home dataset (model spelling)
     * @param node the resolved aggregate expression
     * @param empty how its empty-input value is obtained
     */
    record Component(String home, SqlNode node, EmptyValue empty) {
        Component(String home, SqlNode node) {
            this(home, node, emptyValueOf(node));
        }
    }

    private static final String PLACEHOLDER = "$ossie_component_";

    /** Aggregate functions of OSSIE_SQL_2026 and common engine extensions, upper case. */
    private static final Set<String> AGGREGATES = Set.of(
            "SUM",
            "COUNT",
            "AVG",
            "MIN",
            "MAX",
            "STDDEV",
            "STDDEV_POP",
            "STDDEV_SAMP",
            "VARIANCE",
            "VAR_POP",
            "VAR_SAMP",
            "MEDIAN",
            "PERCENTILE_CONT",
            "PERCENTILE_DISC",
            "APPROX_COUNT_DISTINCT",
            "APPROX_PERCENTILE",
            "ANY_VALUE",
            "BOOL_AND",
            "BOOL_OR",
            "EVERY",
            "ARRAY_AGG",
            "STRING_AGG",
            "LISTAGG",
            "COUNT_IF",
            "MODE",
            "CORR",
            "COVAR_POP",
            "COVAR_SAMP",
            "BIT_AND",
            "BIT_OR",
            "BIT_XOR",
            "REGR_COUNT");

    /** Aggregates whose value over no rows is 0 rather than NULL. */
    private static final Set<String> COUNTING = Set.of("COUNT", "COUNT_IF", "APPROX_COUNT_DISTINCT", "REGR_COUNT");

    private static final Set<SqlKind> AGGREGATE_WRAPPERS =
            Set.of(SqlKind.FILTER, SqlKind.WITHIN_GROUP, SqlKind.WITHIN_DISTINCT);

    MetricComponents {
        components = List.copyOf(components);
    }

    /** The placeholder standing for component {@code index} in a template. */
    static SqlIdentifier placeholder(int index) {
        return new SqlIdentifier(PLACEHOLDER + index, SqlParserPos.ZERO);
    }

    /** Whether the metric is exactly one component, with no scalar expression around it. */
    boolean isSingleComponent() {
        return components.size() == 1 && template instanceof SqlIdentifier id && isPlaceholder(id);
    }

    /** The home datasets of the components, model spelling, first occurrence order. */
    List<String> homes() {
        return components.stream().map(Component::home).distinct().toList();
    }

    /** The template with every placeholder replaced by {@code replacement.apply(index)}. */
    SqlNode substitute(IntFunction<SqlNode> replacement) {
        return template.accept(new SqlShuttle() {
            @Override
            public SqlNode visit(SqlIdentifier id) {
                if (!isPlaceholder(id)) return id;
                return replacement.apply(Integer.parseInt(id.getSimple().substring(PLACEHOLDER.length())));
            }
        });
    }

    private static boolean isPlaceholder(SqlIdentifier id) {
        return id.isSimple() && id.getSimple().startsWith(PLACEHOLDER);
    }

    /** Whether {@code call} is an aggregate function call, possibly with FILTER or WITHIN GROUP. */
    static boolean isAggregateCall(SqlCall call) {
        SqlCall aggregate = unwrapAggregate(call);
        String name = aggregate.getOperator().getName().toUpperCase(Locale.ROOT);
        return aggregate.getOperator().isAggregator() || AGGREGATES.contains(name);
    }

    /** The aggregate call inside a FILTER / WITHIN GROUP wrapper, or {@code call} itself. */
    static SqlCall unwrapAggregate(SqlCall call) {
        if (AGGREGATE_WRAPPERS.contains(call.getKind()) && call.operand(0) instanceof SqlCall inner) return inner;
        return call;
    }

    /** A single aggregate call has a known empty-input value; any other expression is computed. */
    static EmptyValue emptyValueOf(SqlNode node) {
        if (!(node instanceof SqlCall call) || !isAggregateCall(call)) return EmptyValue.COMPUTED;
        String name = unwrapAggregate(call).getOperator().getName().toUpperCase(Locale.ROOT);
        return COUNTING.contains(name) ? EmptyValue.ZERO : EmptyValue.NULL;
    }

    /** The empty-input value of an aggregate named {@code function}, e.g. after an override. */
    static EmptyValue emptyValueOfFunction(String function) {
        return COUNTING.contains(function.toUpperCase(Locale.ROOT)) ? EmptyValue.ZERO : EmptyValue.NULL;
    }
}
