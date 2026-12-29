/*
 *   Copyright 2026 Spicule Ltd
 *   Apache License, Version 2.0.
 */
package bi.saiku.ossie.sql.internal;

import bi.saiku.ossie.sql.internal.MetricComponents.Component;
import bi.saiku.ossie.sql.internal.MetricComponents.EmptyValue;
import bi.saiku.ossie.sql.internal.WideTableLowering.Branch;
import bi.saiku.ossie.sql.internal.WideTableLowering.Dimension;
import bi.saiku.ossie.sql.internal.WideTableLowering.Filter;
import bi.saiku.ossie.sql.internal.WideTableLowering.QueriedMetric;
import java.util.ArrayList;
import java.util.List;
import java.util.function.IntFunction;
import org.apache.calcite.sql.SqlNode;

/**
 * Writes the SQL of a {@link WideTableLowering} plan. Datasets are named unqualified, each as its
 * own table alias, as field expressions qualify columns with the dataset name.
 *
 * <p>A single branch is one aggregate query (Section 5.4), its metrics evaluated in place:
 *
 * <pre>{@code
 * SELECT "customers"."REGION" AS "customers.region", SUM("orders"."AMOUNT") AS "revenue"
 * FROM "orders" LEFT JOIN "customers" ON "orders"."CUSTOMER_ID" = "customers"."ID"
 * GROUP BY "customers"."REGION"
 * }</pre>
 *
 * <p>Several branches are combined (Section 5.5) by stacking them with {@code UNION ALL}, each row
 * carrying its own branch's components and a constant {@code 1} presence flag, NULL for the
 * others, then grouping by the dimensions. {@code GROUP BY} treats NULLs as equal, so the groups are
 * exactly the distinct keys of all branches, and since a branch has at most one row per key each
 * component's {@code MAX} is its value in that branch's row. A NULL presence flag marks a missing
 * branch row, whose components take their empty-input value: NULL needs nothing, 0 for a count, and
 * any other value is the component evaluated over no rows ({@code ... WHERE 1 = 0}). With no
 * dimensions every branch has one row and the result one row. This needs no NULL-safe join, which
 * not every warehouse supports.
 */
final class WideTableSql {

    /** A sort on dimension or metric {@code index}. */
    record Sort(boolean isMetric, int index, boolean isDescending) {}

    private static final String GROUPED = "__g";
    private static final String STACKED = "__u";

    private final FieldNameResolver resolver;
    private final List<Dimension> dimensions;
    private final List<Filter> filters;
    private final List<QueriedMetric> metrics;
    private final List<Component> components;

    WideTableSql(
            FieldNameResolver resolver, List<Dimension> dimensions, List<Filter> filters, List<QueriedMetric> metrics) {
        this.resolver = resolver;
        this.dimensions = dimensions;
        this.filters = filters;
        this.metrics = metrics;
        List<Component> all = new ArrayList<>();
        for (QueriedMetric m : metrics) all.addAll(m.split().components());
        this.components = List.copyOf(all);
    }

    /** Section 5.6: the anchor branch, grouped by the dimensions. */
    String dimensionsOnly(Branch anchor) {
        List<String> select = new ArrayList<>();
        for (Dimension d : dimensions) select.add(d.sql() + " AS " + quote(d.alias()));
        return branchQuery(anchor, select);
    }

    /** Sections 5.4 and 5.5: one branch per home dataset, combined when there are several. */
    String withMetrics(List<Branch> branches) {
        return branches.size() == 1 ? singleBranch(branches.get(0)) : combined(branches);
    }

    private String singleBranch(Branch branch) {
        List<String> select = new ArrayList<>();
        for (Dimension d : dimensions) select.add(d.sql() + " AS " + quote(d.alias()));
        int first = 0;
        for (QueriedMetric m : metrics) {
            int offset = first;
            select.add(metricSql(m, i -> components.get(offset + i).node()));
            first += m.split().components().size();
        }
        return branchQuery(branch, select);
    }

    private String combined(List<Branch> branches) {
        List<String> stacked = new ArrayList<>();
        for (int b = 0; b < branches.size(); b++)
            stacked.add(branchQuery(branches.get(b), stackedColumns(branches, b)));
        List<String> grouped = new ArrayList<>();
        for (int d = 0; d < dimensions.size(); d++) grouped.add(quote(dimensionColumn(d)));
        for (int k = 0; k < components.size(); k++) grouped.add(max(componentColumn(k)));
        for (int b = 0; b < branches.size(); b++) grouped.add(max(presenceColumn(b)));
        StringBuilder sql = new StringBuilder("SELECT ");
        sql.append(String.join(", ", outerColumns(branches)));
        sql.append(" FROM (SELECT ").append(String.join(", ", grouped));
        sql.append(" FROM (")
                .append(String.join(" UNION ALL ", stacked))
                .append(") AS ")
                .append(quote(STACKED));
        if (!dimensions.isEmpty()) sql.append(" GROUP BY ").append(String.join(", ", dimensionColumns()));
        sql.append(") AS ").append(quote(GROUPED));
        for (int b = 0; b < branches.size(); b++) {
            if (needsEmptyRow(branches.get(b))) sql.append(" CROSS JOIN ").append(emptyRow(branches.get(b), b));
        }
        return sql.toString();
    }

    /** A branch's select list in the stacked query: every component and flag, NULL if not its own. */
    private List<String> stackedColumns(List<Branch> branches, int b) {
        Branch branch = branches.get(b);
        List<String> select = new ArrayList<>();
        for (int d = 0; d < dimensions.size(); d++) {
            select.add(dimensions.get(d).sql() + " AS " + quote(dimensionColumn(d)));
        }
        for (int k = 0; k < components.size(); k++) {
            String value = branch.components().contains(k) ? componentSql(k) : "NULL";
            select.add(value + " AS " + quote(componentColumn(k)));
        }
        for (int other = 0; other < branches.size(); other++) {
            select.add((other == b ? "1" : "NULL") + " AS " + quote(presenceColumn(other)));
        }
        return select;
    }

    private List<String> outerColumns(List<Branch> branches) {
        List<String> select = new ArrayList<>();
        for (int d = 0; d < dimensions.size(); d++) {
            select.add(qualified(GROUPED, dimensionColumn(d)) + " AS "
                    + quote(dimensions.get(d).alias()));
        }
        int first = 0;
        for (QueriedMetric m : metrics) {
            int offset = first;
            select.add(metricSql(m, i -> combinedValue(branches, offset + i)));
            first += m.split().components().size();
        }
        return select;
    }

    /** Component {@code k}'s value after combination: its branch's, or its empty-input value. */
    private SqlNode combinedValue(List<Branch> branches, int k) {
        int b = branchOf(branches, k);
        String value = qualified(GROUPED, componentColumn(k));
        String missing = qualified(GROUPED, presenceColumn(b)) + " IS NULL";
        String sql =
                switch (components.get(k).empty()) {
                    case NULL -> value;
                    case ZERO -> "CASE WHEN " + missing + " THEN 0 ELSE " + value + " END";
                    case COMPUTED ->
                        "CASE WHEN " + missing + " THEN " + qualified(emptyAlias(b), componentColumn(k)) + " ELSE "
                                + value + " END";
                };
        return FieldNameResolver.parse(sql, "combined component " + k);
    }

    private static int branchOf(List<Branch> branches, int k) {
        for (int b = 0; b < branches.size(); b++) {
            if (branches.get(b).components().contains(k)) return b;
        }
        throw new IllegalStateException("component " + k + " has no branch");
    }

    private boolean needsEmptyRow(Branch branch) {
        return branch.components().stream().anyMatch(k -> components.get(k).empty() == EmptyValue.COMPUTED);
    }

    /** One row holding the branch's components evaluated over no rows of its home dataset. */
    private String emptyRow(Branch branch, int b) {
        List<String> select = new ArrayList<>();
        for (int k : branch.components()) select.add(componentSql(k) + " AS " + quote(componentColumn(k)));
        return "(SELECT " + String.join(", ", select) + " FROM " + quote(branch.home()) + " WHERE 1 = 0) AS "
                + quote(emptyAlias(b));
    }

    /** {@code SELECT <select> FROM <home> LEFT JOIN ... WHERE ... GROUP BY <dimensions>}. */
    private String branchQuery(Branch branch, List<String> select) {
        StringBuilder sql = new StringBuilder("SELECT ").append(String.join(", ", select));
        sql.append(" FROM ").append(quote(branch.home()));
        for (DirectedPaths.Step step : branch.joins()) sql.append(join(step));
        if (!filters.isEmpty()) {
            List<String> predicates = new ArrayList<>();
            for (Filter f : filters) predicates.add(filters.size() == 1 ? f.sql() : "(" + f.sql() + ")");
            sql.append(" WHERE ").append(String.join(" AND ", predicates));
        }
        if (!dimensions.isEmpty()) {
            List<String> groupBy = new ArrayList<>();
            for (Dimension d : dimensions) groupBy.add(d.sql());
            sql.append(" GROUP BY ").append(String.join(", ", groupBy));
        }
        return sql.toString();
    }

    /** {@code LEFT JOIN <end> ON <start>.<key> = <end>.<key> AND ...} over the relationship's keys. */
    private String join(DirectedPaths.Step step) {
        List<String> startKeys = step.startKeys();
        List<String> endKeys = step.endKeys();
        if (startKeys.isEmpty() || startKeys.size() != endKeys.size()) {
            throw new IllegalArgumentException(
                    "Ossie relationship '" + step.relationship().getName() + "' has "
                            + step.relationship().getFromColumns().size() + " from_columns and "
                            + step.relationship().getToColumns().size() + " to_columns; they must pair up one to one");
        }
        List<String> equalities = new ArrayList<>();
        for (int i = 0; i < startKeys.size(); i++) {
            equalities.add(qualified(step.start(), resolver.keyColumn(step.start(), startKeys.get(i))) + " = "
                    + qualified(step.end(), resolver.keyColumn(step.end(), endKeys.get(i))));
        }
        return " LEFT JOIN " + quote(step.end()) + " ON " + String.join(" AND ", equalities);
    }

    /** ORDER BY and LIMIT over the result's columns. */
    String orderByAndLimit(List<Sort> sorts, Integer limit) {
        StringBuilder sql = new StringBuilder();
        List<String> keys = new ArrayList<>();
        for (Sort s : sorts) keys.add(sortKey(s) + (s.isDescending() ? " DESC" : " ASC"));
        if (!keys.isEmpty()) sql.append(" ORDER BY ").append(String.join(", ", keys));
        if (limit != null && limit > 0) sql.append(" LIMIT ").append(limit);
        return sql.toString();
    }

    private String sortKey(Sort s) {
        if (s.isMetric()) return quote(metrics.get(s.index()).alias());
        return quote(dimensions.get(s.index()).alias());
    }

    private String metricSql(QueriedMetric m, IntFunction<SqlNode> component) {
        return resolver.renderNode(m.split().substitute(component)) + " AS " + quote(m.alias());
    }

    private String componentSql(int k) {
        return resolver.renderNode(components.get(k).node());
    }

    private List<String> dimensionColumns() {
        List<String> columns = new ArrayList<>();
        for (int d = 0; d < dimensions.size(); d++) columns.add(quote(dimensionColumn(d)));
        return columns;
    }

    private static String max(String column) {
        return "MAX(" + quote(column) + ") AS " + quote(column);
    }

    private static String dimensionColumn(int d) {
        return "__d" + d;
    }

    private static String componentColumn(int k) {
        return "__c" + k;
    }

    private static String presenceColumn(int b) {
        return "__p" + b;
    }

    private static String emptyAlias(int b) {
        return "__e" + b;
    }

    private static String qualified(String table, String column) {
        return quote(table) + "." + quote(column);
    }

    private static String quote(String identifier) {
        return SqlQuoting.quote(identifier);
    }
}
