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
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;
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
 * branch row, whose components take their empty-input value: NULL needs nothing, and 0 for a count.
 * Any other component, such as {@code COALESCE(SUM(x), 0)}, is stacked as its aggregate calls and
 * evaluated after the grouping, each aggregate at its own empty-input value when its branch row is
 * missing (see {@link AggregateParts}). With no dimensions every branch has one row and the result
 * one row. This needs no NULL-safe join, which not every warehouse supports.
 *
 * <p>A branch that joins other datasets to its home dataset aggregates each home row once per group
 * (Section 4): it groups {@code SELECT DISTINCT} of the home row identity, the dimensions and the
 * home columns its components read, so data that breaks a declared to-one relationship (two rows on
 * the "one" side for a key) does not count a home row twice. The row identity is the home dataset's
 * declared primary key; without one (or with a computed one) it is a row number synthesized over
 * the home dataset ({@code ROW_NUMBER() OVER ()}), as Layer 2 Section 9 allows ("a single key column
 * {@code k} synthesized when the measure is defined (for example from a declared key, or by row
 * numbering)"). A branch whose every join matches the joined dataset's declared primary key cannot
 * repeat a home row and skips this.
 */
final class WideTableSql {

    /** A sort on dimension or metric {@code index}. */
    record Sort(boolean isMetric, int index, boolean isDescending) {}

    private static final String GROUPED = "__g";
    private static final String STACKED = "__u";
    /** Synthesized row identity of a home dataset without a usable primary key. */
    private static final String ROW_ID = "__rid";

    private final FieldNameResolver resolver;
    private final List<Dimension> dimensions;
    private final List<Filter> filters;
    private final List<QueriedMetric> metrics;
    private final List<Component> components;
    /** Per component: its aggregate calls when it is stacked as them, else null. */
    private final List<AggregateParts> parts;

    WideTableSql(
            FieldNameResolver resolver, List<Dimension> dimensions, List<Filter> filters, List<QueriedMetric> metrics) {
        this.resolver = resolver;
        this.dimensions = dimensions;
        this.filters = filters;
        this.metrics = metrics;
        List<Component> all = new ArrayList<>();
        for (QueriedMetric m : metrics) all.addAll(m.split().components());
        this.components = List.copyOf(all);
        List<AggregateParts> split = new ArrayList<>();
        for (Component c : components) split.add(c.empty() == EmptyValue.COMPUTED ? AggregateParts.of(c.node()) : null);
        this.parts = Collections.unmodifiableList(split);
    }

    /** Section 5.6: the anchor branch, grouped by the dimensions. */
    String dimensionsOnly(Branch anchor) {
        return branchQuery(anchor, dimensionAliases(), List.of());
    }

    /** Sections 5.4 and 5.5: one branch per home dataset, combined when there are several. */
    String withMetrics(List<Branch> branches) {
        return branches.size() == 1 ? singleBranch(branches.get(0)) : combined(branches);
    }

    private String singleBranch(Branch branch) {
        List<String> select = new ArrayList<>();
        int first = 0;
        for (QueriedMetric m : metrics) {
            int offset = first;
            select.add(metricSql(m, i -> components.get(offset + i).node()));
            first += m.split().components().size();
        }
        return branchQuery(branch, dimensionAliases(), select);
    }

    private String combined(List<Branch> branches) {
        List<String> stackedDimensions = new ArrayList<>();
        for (int d = 0; d < dimensions.size(); d++) stackedDimensions.add(dimensionColumn(d));
        List<String> stacked = new ArrayList<>();
        for (int b = 0; b < branches.size(); b++)
            stacked.add(branchQuery(branches.get(b), stackedDimensions, stackedColumns(branches, b)));
        List<String> grouped = new ArrayList<>();
        for (int d = 0; d < dimensions.size(); d++) grouped.add(quote(dimensionColumn(d)));
        for (int k = 0; k < components.size(); k++) {
            for (String column : componentColumns(k)) grouped.add(max(column));
        }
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
        return sql.toString();
    }

    /** A branch's select list in the stacked query: every component and flag, NULL if not its own. */
    private List<String> stackedColumns(List<Branch> branches, int b) {
        Branch branch = branches.get(b);
        List<String> select = new ArrayList<>();
        for (int k = 0; k < components.size(); k++) {
            List<String> columns = componentColumns(k);
            List<String> values = branch.components().contains(k) ? componentValues(k) : null;
            for (int i = 0; i < columns.size(); i++) {
                select.add((values == null ? "NULL" : values.get(i)) + " AS " + quote(columns.get(i)));
            }
        }
        for (int other = 0; other < branches.size(); other++) {
            select.add((other == b ? "1" : "NULL") + " AS " + quote(presenceColumn(other)));
        }
        return select;
    }

    /** The stacked columns of component {@code k}: one, or one per aggregate call. */
    private List<String> componentColumns(int k) {
        AggregateParts p = parts.get(k);
        if (p == null) return List.of(componentColumn(k));
        List<String> columns = new ArrayList<>();
        for (int i = 0; i < p.aggregates().size(); i++) columns.add(componentColumn(k) + "_" + i);
        return columns;
    }

    /** The SQL of {@link #componentColumns}, in its branch. */
    private List<String> componentValues(int k) {
        AggregateParts p = parts.get(k);
        if (p == null) return List.of(componentSql(k));
        List<String> values = new ArrayList<>();
        for (SqlNode aggregate : p.aggregates()) values.add(resolver.renderNode(aggregate));
        return values;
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
        AggregateParts p = parts.get(k);
        if (p != null) {
            // Present: the aggregates' values. Missing: NULL, and a count's NULL read as 0.
            return p.substitute(i -> {
                String value = qualified(GROUPED, componentColumn(k) + "_" + i);
                String sql = p.isCounting(i) ? "COALESCE(" + value + ", 0)" : value;
                return FieldNameResolver.parse(sql, "combined component " + k);
            });
        }
        String value = qualified(GROUPED, componentColumn(k));
        String missing = qualified(GROUPED, presenceColumn(branchOf(branches, k))) + " IS NULL";
        // A computed component that reads a row outside its aggregates has no value over no rows.
        String sql = components.get(k).empty() == EmptyValue.ZERO
                ? "CASE WHEN " + missing + " THEN 0 ELSE " + value + " END"
                : value;
        return FieldNameResolver.parse(sql, "combined component " + k);
    }

    private static int branchOf(List<Branch> branches, int k) {
        for (int b = 0; b < branches.size(); b++) {
            if (branches.get(b).components().contains(k)) return b;
        }
        throw new IllegalStateException("component " + k + " has no branch");
    }

    /**
     * {@code SELECT <dimensions AS aliases>, <values> FROM <home> LEFT JOIN ... WHERE ... GROUP BY
     * <dimensions>}, over the distinct home rows of each group when {@link #distinctHomeColumns}
     * says so.
     */
    private String branchQuery(Branch branch, List<String> dimensionAliases, List<String> values) {
        HomeRows homeRows = distinctHomeRows(branch);
        List<String> select = new ArrayList<>();
        List<String> groupBy = new ArrayList<>();
        StringBuilder from = new StringBuilder();
        if (homeRows == null) {
            for (int d = 0; d < dimensions.size(); d++) {
                select.add(dimensions.get(d).sql() + " AS " + quote(dimensionAliases.get(d)));
                groupBy.add(dimensions.get(d).sql());
            }
            from.append(joinedRows(branch, false));
        } else {
            List<String> distinct = new ArrayList<>();
            for (String column : homeRows.columns()) distinct.add(qualified(branch.home(), column));
            for (int d = 0; d < dimensions.size(); d++) {
                distinct.add(dimensions.get(d).sql() + " AS " + quote(distinctDimension(d)));
                select.add(qualified(branch.home(), distinctDimension(d)) + " AS " + quote(dimensionAliases.get(d)));
                groupBy.add(qualified(branch.home(), distinctDimension(d)));
            }
            from.append("(SELECT DISTINCT ")
                    .append(String.join(", ", distinct))
                    .append(joinedRows(branch, homeRows.isNumbered()))
                    .append(") AS ")
                    .append(quote(branch.home()));
        }
        select.addAll(values);
        StringBuilder sql = new StringBuilder("SELECT ").append(String.join(", ", select));
        if (homeRows == null) sql.append(from);
        else sql.append(" FROM ").append(from);
        if (!groupBy.isEmpty()) sql.append(" GROUP BY ").append(String.join(", ", groupBy));
        return sql.toString();
    }

    /**
     * {@code FROM <home> LEFT JOIN ... WHERE ...}; with {@code numbered}, the home dataset carries
     * its synthesized row identity: {@code FROM (SELECT <home>.*, ROW_NUMBER() OVER () AS __rid FROM
     * <home>) AS <home> LEFT JOIN ...}.
     */
    private String joinedRows(Branch branch, boolean numbered) {
        String home = quote(branch.home());
        StringBuilder sql = new StringBuilder(" FROM ");
        if (numbered) {
            sql.append("(SELECT ")
                    .append(home)
                    .append(".*, ROW_NUMBER() OVER () AS ")
                    .append(quote(ROW_ID))
                    .append(" FROM ")
                    .append(home)
                    .append(") AS ");
        }
        sql.append(home);
        for (DirectedPaths.Step step : branch.joins()) sql.append(join(step));
        if (!filters.isEmpty()) {
            List<String> predicates = new ArrayList<>();
            for (Filter f : filters) predicates.add(filters.size() == 1 ? f.sql() : "(" + f.sql() + ")");
            sql.append(" WHERE ").append(String.join(" AND ", predicates));
        }
        return sql.toString();
    }

    /** The home columns to take distinct rows of, and whether they include the synthesized row id. */
    private record HomeRows(List<String> columns, boolean isNumbered) {}

    /**
     * The home columns to take distinct rows of before aggregating: the home row identity (the
     * declared primary key of plain columns, else the synthesized {@value #ROW_ID}) and every column
     * the branch's components read. Null, aggregating the joined rows directly, when no home row can
     * repeat: the branch joins nothing, or joins each dataset on its declared primary key, or
     * aggregates nothing.
     *
     * @throws IllegalArgumentException ({@code E_UNSUPPORTED_QUERY}) when a component reads
     *     something other than a home column, so its home rows cannot be told apart
     */
    private HomeRows distinctHomeRows(Branch branch) {
        if (branch.components().isEmpty() || branch.joins().stream().allMatch(this::joinsOnPrimaryKey)) return null;
        List<String> key = resolver.primaryKeyColumns(branch.home());
        boolean numbered = key.isEmpty();
        LinkedHashSet<String> columns = new LinkedHashSet<>(numbered ? List.of(ROW_ID) : key);
        for (int k : branch.components()) {
            List<String> read = HomeColumns.of(components.get(k).node(), branch.home());
            if (read == null) throw readsOutsideHome(branch, k);
            columns.addAll(read);
        }
        return new HomeRows(List.copyOf(columns), numbered);
    }

    private IllegalArgumentException readsOutsideHome(Branch branch, int k) {
        return new IllegalArgumentException(WideTableLowering.E_UNSUPPORTED + ": the aggregate "
                + resolver.renderNode(components.get(k).node()) + " of dataset '" + branch.home()
                + "' reads a value that is not a column of '" + branch.home() + "', so its rows cannot be counted"
                + " once per group across the joins of this query");
    }

    /** Whether {@code step} matches at most one row of its end, by the end's declared primary key. */
    private boolean joinsOnPrimaryKey(DirectedPaths.Step step) {
        List<String> key = resolver.primaryKeyColumns(step.end());
        if (key.isEmpty() || key.size() != step.endKeys().size()) return false;
        Set<String> joined = new TreeSet<>(String.CASE_INSENSITIVE_ORDER);
        for (String field : step.endKeys()) joined.add(resolver.keyColumn(step.end(), field));
        Set<String> declared = new TreeSet<>(String.CASE_INSENSITIVE_ORDER);
        declared.addAll(key);
        return joined.equals(declared);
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

    private List<String> dimensionAliases() {
        List<String> aliases = new ArrayList<>();
        for (Dimension d : dimensions) aliases.add(d.alias());
        return aliases;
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

    private static String distinctDimension(int d) {
        return "__k" + d;
    }

    private static String qualified(String table, String column) {
        return quote(table) + "." + quote(column);
    }

    private static String quote(String identifier) {
        return SqlQuoting.quote(identifier);
    }
}
