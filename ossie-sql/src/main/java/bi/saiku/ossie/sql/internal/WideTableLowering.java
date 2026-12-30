/*
 *   Copyright 2026 Spicule Ltd
 *   Apache License, Version 2.0.
 */
package bi.saiku.ossie.sql.internal;

import bi.saiku.ossie.sql.OssieJoinPathException;
import bi.saiku.ossie.sql.OssieQuery;
import bi.saiku.ossie.sql.OssieQueryException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;
import org.apache.calcite.sql.SqlCall;
import org.apache.calcite.sql.SqlKind;
import org.apache.calcite.sql.SqlNode;
import org.apache.calcite.sql.SqlOperator;
import org.apache.calcite.sql.fun.SqlStdOperatorTable;

/**
 * Plans a shelf query on a {@code 0.3.0.dev0} or later document with the Layer 3 wide-table
 * lowering of the Apache Ossie specification ({@code wide_table_semantics.md}, Section 5); {@link
 * WideTableSql} writes the SQL.
 *
 * <ol>
 *   <li>Each queried metric is split into components with home datasets (Section 5.2, {@link
 *       MetricSplitter}).
 *   <li>Every dimension and filter dataset must be reachable from every home dataset of every
 *       metric, along directed to-one steps ({@link DirectedPaths}); otherwise {@code E_NO_PATH},
 *       {@code E_PARTIAL_DIMENSION_REACHABILITY} or {@code E_UNSUPPORTED_FILTER_PATH} (Section 5.3).
 *       Two paths to a dataset the lowering joins raise {@code E_AMBIGUOUS_PATH} (Section 4).
 *   <li>Components sharing a home dataset form a branch: the home dataset {@code LEFT JOIN}ed along
 *       the paths to the dimension and filter datasets, filtered and grouped by the dimensions
 *       (Section 5.4). Branches are combined over the union of their keys (Section 5.5).
 *   <li>A query without metrics reads from its anchor dataset (Section 5.6).
 * </ol>
 *
 * <p>Engine extensions beyond the specification, which accepts at most one filter and no sorts or
 * limits: every filter applies in every branch and must be reachable from every metric; sorts and
 * the limit apply to the combined result; an aggregation override applies only to a metric that is
 * a single plain (not DISTINCT) aggregate call. The fact dataset is ignored: branches come from
 * the metrics' home datasets and the anchor from the dimensions.
 *
 * <p>Errors follow the first matching row of Section 8: {@link QueryNames} (rows 1 to 6), then
 * splitting (rows 10 to 12), reachability and paths (rows 13 to 17), and last what this engine
 * declines (row 18: overrides, metrics with no aggregate, sorts on unselected columns).
 */
final class WideTableLowering {

    static final String E_PARTIAL = "E_PARTIAL_DIMENSION_REACHABILITY";
    static final String E_FILTER_PATH = "E_UNSUPPORTED_FILTER_PATH";
    static final String E_NO_ANCHOR = "E_NO_ANCHOR";
    static final String E_UNSUPPORTED = "E_UNSUPPORTED_QUERY";

    /** Overrides accepted on a single-aggregate metric, and the functions they substitute. */
    private static final Map<String, SqlOperator> OVERRIDES = Map.of(
            "SUM", SqlStdOperatorTable.SUM,
            "AVG", SqlStdOperatorTable.AVG,
            "MIN", SqlStdOperatorTable.MIN,
            "MAX", SqlStdOperatorTable.MAX,
            "COUNT", SqlStdOperatorTable.COUNT);

    /** A dimension: its dataset (model spelling), resolved SQL and output column name. */
    record Dimension(String dataset, String sql, String alias) {}

    /** A filter: its dataset (model spelling), SQL predicate and how errors name it. */
    record Filter(String dataset, String sql, String label) {}

    /** A queried metric: its output column name and components. */
    record QueriedMetric(String alias, MetricComponents split) {}

    /** Components sharing a home dataset, and the joins from it, in join order. */
    record Branch(String home, List<DirectedPaths.Step> joins, List<Integer> components) {}

    private final FieldNameResolver resolver;
    private final DirectedPaths paths;
    private final Function<OssieQuery.FilterExpr, String> filterSql;

    /**
     * @param filterSql renders a shelf filter as a SQL predicate (the translator's filter syntax)
     */
    WideTableLowering(FieldNameResolver resolver, Function<OssieQuery.FilterExpr, String> filterSql) {
        this.resolver = resolver;
        this.paths = resolver.directedPaths();
        this.filterSql = filterSql;
    }

    /** The SQL for {@code query}. */
    String lower(OssieQuery query) {
        QueryNames.check(resolver, query);
        List<Dimension> dimensions = dimensions(query);
        List<QueriedMetric> metrics = metrics(query);
        List<Filter> filters = filters(query);
        String sql = metrics.isEmpty()
                ? dimensionsOnly(query, dimensions, filters)
                : withMetrics(query, dimensions, filters, metrics);
        // Last, as Section 3.8.2 raises it only for a query that raises no other error.
        OutputNames.requireUnique(query);
        return sql;
    }

    private String dimensionsOnly(OssieQuery query, List<Dimension> dimensions, List<Filter> filters) {
        Branch anchor = branch(anchor(dimensions, filters), List.of(), dimensions, filters);
        WideTableSql sql = new WideTableSql(resolver, dimensions, filters, List.of());
        List<WideTableSql.Sort> sorts = sorts(query, dimensions, List.of());
        return sql.dimensionsOnly(anchor) + sql.orderByAndLimit(sorts, query.getLimit());
    }

    private String withMetrics(
            OssieQuery query, List<Dimension> dimensions, List<Filter> filters, List<QueriedMetric> metrics) {
        List<Branch> branches = branches(dimensions, filters, metrics);
        WideTableSql sql = new WideTableSql(resolver, dimensions, filters, evaluated(query, metrics));
        List<WideTableSql.Sort> sorts = sorts(query, dimensions, metrics);
        return sql.withMetrics(branches) + sql.orderByAndLimit(sorts, query.getLimit());
    }

    // --- query parts ------------------------------------------------------------------------

    private List<Dimension> dimensions(OssieQuery query) {
        List<OssieQuery.FieldRef> refs = new ArrayList<>(query.getRows());
        refs.addAll(query.getColumns());
        List<Dimension> dimensions = new ArrayList<>();
        for (OssieQuery.FieldRef f : refs) {
            dimensions.add(new Dimension(
                    resolver.datasetName(f.getDataset()),
                    resolver.field(f.getDataset(), f.getField()),
                    OutputNames.of(f)));
        }
        return List.copyOf(dimensions);
    }

    private List<Filter> filters(OssieQuery query) {
        List<Filter> filters = new ArrayList<>();
        for (OssieQuery.FilterExpr f : query.getFilters()) {
            filters.add(new Filter(
                    resolver.datasetName(f.getDataset()), filterSql.apply(f), f.getDataset() + "." + f.getField()));
        }
        return List.copyOf(filters);
    }

    private List<QueriedMetric> metrics(OssieQuery query) {
        List<QueriedMetric> metrics = new ArrayList<>();
        for (OssieQuery.MetricRef ref : query.getValues()) {
            metrics.add(new QueriedMetric(ref.getMetric(), resolver.components(ref.getMetric())));
        }
        return List.copyOf(metrics);
    }

    /**
     * The metrics as evaluated, after the checks of Section 8 row 18: a metric with no aggregate is
     * declined, and an aggregation override is applied or declined.
     */
    private static List<QueriedMetric> evaluated(OssieQuery query, List<QueriedMetric> metrics) {
        List<QueriedMetric> evaluated = new ArrayList<>();
        for (int i = 0; i < metrics.size(); i++) {
            QueriedMetric m = metrics.get(i);
            if (m.split().components().isEmpty()) {
                throw new OssieQueryException(
                        E_UNSUPPORTED,
                        "Ossie query metric '" + m.alias()
                                + "' contains no aggregate, so it has no home dataset to evaluate it over");
            }
            String override = query.getValues().get(i).getAggregationOverride();
            boolean hasOverride = override != null && !override.isBlank();
            evaluated.add(hasOverride ? new QueriedMetric(m.alias(), overridden(m.alias(), m.split(), override)) : m);
        }
        return List.copyOf(evaluated);
    }

    /**
     * Replace the aggregate function of a metric that is exactly one aggregate call, keeping its
     * arguments; any other metric, or override, is rejected rather than ignored.
     */
    private static MetricComponents overridden(String metric, MetricComponents split, String override) {
        SqlOperator function = OVERRIDES.get(override.toUpperCase(Locale.ROOT));
        MetricComponents.Component only = split.components().get(0);
        boolean isPlainCall = split.isSingleComponent()
                && only.node() instanceof SqlCall call
                && call.getKind() != SqlKind.FILTER
                && call.getFunctionQuantifier() == null
                && OVERRIDES.containsKey(call.getOperator().getName().toUpperCase(Locale.ROOT));
        if (function == null || !isPlainCall) {
            throw new OssieQueryException(
                    E_UNSUPPORTED,
                    "Ossie query cannot apply aggregation override '" + override
                            + "' to metric '" + metric + "': an override (one of " + OVERRIDES.keySet()
                            + ") applies only to a metric that is a single SUM, AVG, MIN, MAX or COUNT call, without"
                            + " DISTINCT or FILTER");
        }
        SqlCall call = (SqlCall) only.node();
        boolean isStar = call.operandCount() == 1 && call.operand(0).toString().equals("*");
        if (isStar && function != SqlStdOperatorTable.COUNT) {
            throw new OssieQueryException(
                    E_UNSUPPORTED,
                    "Ossie query cannot apply aggregation override '" + override + "' to metric '" + metric
                            + "', which counts rows (COUNT(*))");
        }
        SqlNode swapped =
                function.createCall(call.getFunctionQuantifier(), call.getParserPosition(), call.getOperandList());
        return new MetricComponents(
                split.metric(), split.template(), List.of(new MetricComponents.Component(only.home(), swapped)));
    }

    // --- Sections 5.3 and 5.4: reachability and branches -------------------------------------

    private List<Branch> branches(List<Dimension> dimensions, List<Filter> filters, List<QueriedMetric> metrics) {
        checkReachability(dimensions, filters, metrics);
        Map<String, List<Integer>> byHome = new LinkedHashMap<>();
        int index = 0;
        for (QueriedMetric m : metrics) {
            for (MetricComponents.Component c : m.split().components()) {
                byHome.computeIfAbsent(c.home(), k -> new ArrayList<>()).add(index++);
            }
        }
        List<Branch> branches = new ArrayList<>();
        byHome.forEach((home, components) -> branches.add(branch(home, components, dimensions, filters)));
        return List.copyOf(branches);
    }

    /** Errors of Section 5.3, in the order of Section 8 (rows 13, 14, 16). */
    private void checkReachability(List<Dimension> dimensions, List<Filter> filters, List<QueriedMetric> metrics) {
        for (Dimension d : dimensions) {
            if (metrics.stream().noneMatch(m -> reachesAll(m, d.dataset()))) {
                QueriedMetric first = metrics.get(0);
                throw new OssieJoinPathException(
                        OssieJoinPathException.E_NO_PATH,
                        "Ossie query dimension '" + d.alias()
                                + "' reads dataset '" + d.dataset() + "', which no queried metric reaches: metric '"
                                + first.alias() + "' (home dataset(s) "
                                + first.split().homes() + ") does not"
                                + manySideHint(first, d.dataset()),
                        datasets(first, d.dataset()),
                        d.dataset());
            }
        }
        for (Dimension d : dimensions) {
            for (QueriedMetric m : metrics) {
                if (reachesAll(m, d.dataset())) continue;
                throw new OssieJoinPathException(
                        E_PARTIAL,
                        "Ossie query dimension '" + d.alias() + "' reads dataset '"
                                + d.dataset() + "', which some queried metrics reach but metric '" + m.alias()
                                + "' (home dataset(s) " + m.split().homes() + ") does not"
                                + manySideHint(m, d.dataset()),
                        datasets(m, d.dataset()),
                        d.dataset());
            }
        }
        for (Filter f : filters) {
            for (QueriedMetric m : metrics) {
                if (reachesAll(m, f.dataset())) continue;
                throw new OssieJoinPathException(
                        E_FILTER_PATH,
                        "Ossie query filter on '" + f.label()
                                + "' reads dataset '" + f.dataset() + "', which metric '" + m.alias()
                                + "' (home dataset(s) "
                                + m.split().homes() + ") does not" + manySideHint(m, f.dataset()),
                        datasets(m, f.dataset()),
                        f.dataset());
            }
        }
    }

    private boolean reachesAll(QueriedMetric m, String dataset) {
        return m.split().homes().stream().allMatch(home -> paths.reaches(home, dataset));
    }

    /** Diagnostic for a dataset that is related to a home dataset only across a to-many step. */
    private String manySideHint(QueriedMetric m, String dataset) {
        for (String home : m.split().homes()) {
            if (!paths.reaches(home, dataset) && paths.connectedIgnoringDirection(home, dataset)) {
                return " reach it: '" + dataset + "' is related to '" + home + "' only across a relationship"
                        + " towards its many side, where each '" + home + "' row would fan out (repeat once per '"
                        + dataset + "' row). Query it from a metric of '" + dataset + "', or use a Layer 2 query";
            }
        }
        return " reach it: no chain of ManyToOne or OneToOne relationship steps leads there; add a relationship"
                + " to the model";
    }

    private static List<String> datasets(QueriedMetric m, String dataset) {
        List<String> all = new ArrayList<>(m.split().homes());
        all.add(dataset);
        return all;
    }

    /** The home dataset with the joins along its paths to every dimension and filter dataset. */
    private Branch branch(String home, List<Integer> components, List<Dimension> dimensions, List<Filter> filters) {
        Set<String> targets = new LinkedHashSet<>();
        dimensions.forEach(d -> targets.add(d.dataset()));
        filters.forEach(f -> targets.add(f.dataset()));
        Map<String, DirectedPaths.Step> stepTo = new LinkedHashMap<>();
        for (String target : targets) {
            for (DirectedPaths.Step step : onlyPath(home, target)) {
                DirectedPaths.Step known = stepTo.putIfAbsent(key(step.end()), step);
                if (known != null && !sameStep(known, step)) throw ambiguous(home, step.end(), List.of());
            }
        }
        return new Branch(home, List.copyOf(stepTo.values()), List.copyOf(components));
    }

    private List<DirectedPaths.Step> onlyPath(String home, String target) {
        List<List<DirectedPaths.Step>> found = paths.paths(home, target, 2);
        if (found.size() == 1) return found.get(0);
        if (found.isEmpty()) {
            throw new OssieJoinPathException(
                    OssieJoinPathException.E_NO_PATH,
                    "Ossie query reads dataset '" + target + "', which dataset '" + home + "' does not reach",
                    List.of(home, target),
                    target);
        }
        throw ambiguous(home, target, found);
    }

    private static boolean sameStep(DirectedPaths.Step a, DirectedPaths.Step b) {
        return a.relationship() == b.relationship() && a.start().equals(b.start());
    }

    private static OssieJoinPathException ambiguous(
            String home, String target, List<List<DirectedPaths.Step>> alternatives) {
        List<String> described = new ArrayList<>();
        for (List<DirectedPaths.Step> path : alternatives) {
            List<String> hops = new ArrayList<>(List.of(home));
            for (DirectedPaths.Step step : path)
                hops.add("(" + step.relationship().getName() + ") " + step.end());
            described.add(String.join(" -> ", hops));
        }
        return new OssieJoinPathException(
                OssieJoinPathException.E_AMBIGUOUS_PATH,
                "Ossie query joins dataset '"
                        + target + "' to '" + home + "', but more than one path leads there"
                        + (described.isEmpty() ? "" : ": " + String.join("; ", described))
                        + "; ossie-sql will not guess a join path, so remove a relationship"
                        + " from the model or use a Layer 2 query that picks one",
                List.of(home, target),
                target);
    }

    // --- Section 5.6: anchor -----------------------------------------------------------------

    /** The dimension dataset that reaches every other dimension dataset. */
    private String anchor(List<Dimension> dimensions, List<Filter> filters) {
        Set<String> datasets = new LinkedHashSet<>();
        dimensions.forEach(d -> datasets.add(d.dataset()));
        List<String> candidates = new ArrayList<>();
        for (String candidate : datasets) {
            if (datasets.stream().allMatch(other -> paths.reaches(candidate, other))) candidates.add(candidate);
        }
        if (candidates.isEmpty()) {
            throw new OssieJoinPathException(
                    E_NO_ANCHOR,
                    "Ossie query has no metrics, and none of the dimension"
                            + " datasets " + datasets
                            + " reaches all the others along ManyToOne or OneToOne relationship"
                            + " steps; add a metric of a dataset that reaches them all",
                    List.copyOf(datasets),
                    null);
        }
        for (Filter f : filters) {
            if (candidates.stream().noneMatch(c -> paths.reaches(c, f.dataset()))) {
                throw new OssieJoinPathException(
                        E_FILTER_PATH,
                        "Ossie query filter on '" + f.label()
                                + "' reads dataset '" + f.dataset() + "', which the query's anchor dataset "
                                + candidates.get(0) + " does not reach",
                        List.of(candidates.get(0), f.dataset()),
                        f.dataset());
            }
        }
        if (candidates.size() > 1) {
            throw new OssieJoinPathException(
                    OssieJoinPathException.E_AMBIGUOUS_PATH,
                    "Ossie query has no metrics,"
                            + " and more than one dimension dataset " + candidates + " reaches all the others, so its"
                            + " anchor is ambiguous; add a metric",
                    candidates,
                    null);
        }
        return candidates.get(0);
    }

    // --- sorts --------------------------------------------------------------------------------

    /** Sorts on the result: each names a dimension or a selected metric. */
    private List<WideTableSql.Sort> sorts(OssieQuery query, List<Dimension> dimensions, List<QueriedMetric> metrics) {
        List<WideTableSql.Sort> sorts = new ArrayList<>();
        for (OssieQuery.SortRef s : query.getSorts()) {
            boolean isDescending = "DESC".equalsIgnoreCase(s.getDirection());
            if (s.getMetric() != null && !s.getMetric().isBlank()) {
                int at = indexOfMetric(metrics, s.getMetric());
                if (at < 0) throw unsortable("metric '" + s.getMetric() + "', which the query does not select");
                sorts.add(new WideTableSql.Sort(true, at, isDescending));
            } else {
                int at = indexOfDimension(dimensions, s);
                if (at < 0)
                    throw unsortable("field '" + s.getDataset() + "." + s.getField() + "', which is not a dimension");
                sorts.add(new WideTableSql.Sort(false, at, isDescending));
            }
        }
        return List.copyOf(sorts);
    }

    private static int indexOfMetric(List<QueriedMetric> metrics, String name) {
        for (int i = 0; i < metrics.size(); i++) {
            if (metrics.get(i).alias().equals(name)) return i;
        }
        return -1;
    }

    private int indexOfDimension(List<Dimension> dimensions, OssieQuery.SortRef s) {
        if (s.getDataset() == null || s.getField() == null) return -1;
        String sql = resolver.field(s.getDataset(), s.getField());
        for (int i = 0; i < dimensions.size(); i++) {
            if (dimensions.get(i).sql().equals(sql)) return i;
        }
        return -1;
    }

    private static OssieQueryException unsortable(String what) {
        return new OssieQueryException(
                E_UNSUPPORTED,
                "Ossie query sorts by " + what
                        + "; a shelf query on a 0.3.0.dev0 document sorts by its dimensions and metrics only");
    }

    private static String key(String name) {
        return name.toLowerCase(Locale.ROOT);
    }
}
