/*
 *   Copyright 2026 Spicule Ltd
 *   Apache License, Version 2.0.
 */
package bi.saiku.ossie.sql;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Objects;

/**
 * Immutable shelf-state query against an OSI semantic model. Composed via {@link Builder} — the
 * request is typed the same way the workbench UI shelves are typed: {@code rows}, {@code columns},
 * {@code values}, {@code filters}, {@code sorts}, {@code limit}. The engine walks the semantic
 * model at compile time and produces SQL against the underlying warehouse.
 *
 * <p>All references (dataset name, field name, metric name) are looked up against the
 * {@link bi.saiku.ossie.model.OssieDocument} the engine was built with. Unknown names throw at
 * compile-time with a message naming the offending identifier — same shape errors take across
 * agent, IDE, and workbench consumers.
 */
public final class OssieQuery {

    private final String modelName;
    private final String factDataset;
    private final List<FieldRef> rows;
    private final List<FieldRef> columns;
    private final List<MetricRef> values;
    private final List<FilterExpr> filters;
    private final List<SortRef> sorts;
    private final Integer limit;

    private OssieQuery(Builder b) {
        this.modelName = b.modelName;
        this.factDataset = b.factDataset;
        this.rows = List.copyOf(b.rows);
        this.columns = List.copyOf(b.columns);
        this.values = List.copyOf(b.values);
        this.filters = List.copyOf(b.filters);
        this.sorts = List.copyOf(b.sorts);
        this.limit = b.limit;
    }

    public String getModelName() {
        return modelName;
    }

    public String getFactDataset() {
        return factDataset;
    }

    public List<FieldRef> getRows() {
        return rows;
    }

    public List<FieldRef> getColumns() {
        return columns;
    }

    public List<MetricRef> getValues() {
        return values;
    }

    public List<FilterExpr> getFilters() {
        return filters;
    }

    public List<SortRef> getSorts() {
        return sorts;
    }

    public Integer getLimit() {
        return limit;
    }

    public static Builder builder() {
        return new Builder();
    }

    /**
     * Reference to a field on a dataset. Used on Rows and Columns shelves.
     */
    public static final class FieldRef {
        private final String dataset;
        private final String field;

        public FieldRef(String dataset, String field) {
            this.dataset = dataset;
            this.field = field;
        }

        public String getDataset() {
            return dataset;
        }

        public String getField() {
            return field;
        }
    }

    /**
     * Reference to a metric. The metric expression comes from the semantic model. An optional
     * {@code aggregationOverride} rewrites the outer aggregation function ({@code SUM} → {@code AVG}
     * etc.) at compile time; only wraps if the metric's declared expression matches
     * {@code AGG(...)} exactly.
     */
    public static final class MetricRef {
        private final String metric;
        private final String aggregationOverride;

        public MetricRef(String metric) {
            this(metric, null);
        }

        public MetricRef(String metric, String aggregationOverride) {
            this.metric = metric;
            this.aggregationOverride = aggregationOverride;
        }

        public String getMetric() {
            return metric;
        }

        public String getAggregationOverride() {
            return aggregationOverride;
        }
    }

    /**
     * Predicate over a single field. Operators: EQ, NEQ, LT, LTE, GT, GTE, IN, BETWEEN, IS_NULL,
     * IS_NOT_NULL. Single-value ops use {@link #getValue()}; IN and BETWEEN use
     * {@link #getValues()}. IS_NULL and IS_NOT_NULL take neither.
     */
    public static final class FilterExpr {
        private final String dataset;
        private final String field;
        private final String op;
        private final String value;
        private final List<String> values;

        public FilterExpr(String dataset, String field, String op, String value) {
            this(dataset, field, op, value, null);
        }

        public FilterExpr(String dataset, String field, String op, List<String> values) {
            this(dataset, field, op, null, values);
        }

        public FilterExpr(String dataset, String field, String op) {
            this(dataset, field, op, null, null);
        }

        private FilterExpr(String dataset, String field, String op, String value, List<String> values) {
            this.dataset = dataset;
            this.field = field;
            this.op = op;
            this.value = value;
            if (values != null && values.stream().anyMatch(Objects::isNull)) {
                throw new IllegalArgumentException(
                        "Filter on " + dataset + "." + field + " has a null value; use IS_NULL to match nulls");
            }
            // IN with one value given as a string: a list of one, not the empty list, which matches nothing
            boolean isOneOfOne = values == null && value != null && "IN".equalsIgnoreCase(op);
            List<String> list = isOneOfOne ? List.of(value) : values;
            this.values = list == null ? Collections.emptyList() : List.copyOf(list);
        }

        public String getDataset() {
            return dataset;
        }

        public String getField() {
            return field;
        }

        public String getOp() {
            return op;
        }

        public String getValue() {
            return value;
        }

        public List<String> getValues() {
            return values;
        }
    }

    /**
     * Sort key. Either a metric alias (aggregated column) or a field on a dataset. Direction is
     * "ASC" or "DESC".
     */
    public static final class SortRef {
        private final String metric;
        private final String dataset;
        private final String field;
        private final String direction;

        public static SortRef byMetric(String metric, String direction) {
            return new SortRef(metric, null, null, direction);
        }

        public static SortRef byField(String dataset, String field, String direction) {
            return new SortRef(null, dataset, field, direction);
        }

        private SortRef(String metric, String dataset, String field, String direction) {
            this.metric = metric;
            this.dataset = dataset;
            this.field = field;
            this.direction = direction;
        }

        public String getMetric() {
            return metric;
        }

        public String getDataset() {
            return dataset;
        }

        public String getField() {
            return field;
        }

        public String getDirection() {
            return direction;
        }
    }

    public static final class Builder {
        private String modelName;
        private String factDataset;
        private final List<FieldRef> rows = new ArrayList<>();
        private final List<FieldRef> columns = new ArrayList<>();
        private final List<MetricRef> values = new ArrayList<>();
        private final List<FilterExpr> filters = new ArrayList<>();
        private final List<SortRef> sorts = new ArrayList<>();
        private Integer limit;

        public Builder model(String name) {
            this.modelName = name;
            return this;
        }

        public Builder factDataset(String name) {
            this.factDataset = name;
            return this;
        }

        public Builder rows(String dataset, String field) {
            rows.add(new FieldRef(dataset, field));
            return this;
        }

        public Builder columns(String dataset, String field) {
            columns.add(new FieldRef(dataset, field));
            return this;
        }

        public Builder values(String metric) {
            values.add(new MetricRef(metric));
            return this;
        }

        public Builder values(String metric, String aggregationOverride) {
            values.add(new MetricRef(metric, aggregationOverride));
            return this;
        }

        public Builder filter(String dataset, String field, String op, String value) {
            filters.add(new FilterExpr(dataset, field, op, value));
            return this;
        }

        public Builder filter(String dataset, String field, String op, List<String> values) {
            filters.add(new FilterExpr(dataset, field, op, values));
            return this;
        }

        public Builder filter(String dataset, String field, String op) {
            filters.add(new FilterExpr(dataset, field, op));
            return this;
        }

        public Builder sortByMetric(String metric, String direction) {
            sorts.add(SortRef.byMetric(metric, direction));
            return this;
        }

        public Builder sortByField(String dataset, String field, String direction) {
            sorts.add(SortRef.byField(dataset, field, direction));
            return this;
        }

        public Builder limit(int n) {
            this.limit = n;
            return this;
        }

        public OssieQuery build() {
            return new OssieQuery(this);
        }
    }
}
