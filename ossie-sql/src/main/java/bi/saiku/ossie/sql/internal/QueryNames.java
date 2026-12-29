/*
 *   Copyright 2026 Spicule Ltd
 *   Apache License, Version 2.0.
 */
package bi.saiku.ossie.sql.internal;

import bi.saiku.ossie.sql.OssieQuery;
import bi.saiku.ossie.sql.OssieQueryException;
import java.util.ArrayList;
import java.util.List;

/**
 * The checks of a shelf query that come before splitting its metrics, in the order of {@code
 * wide_table_semantics.md} Section 8: a malformed reference ({@code E_INVALID_QUERY}, row 1), no
 * dimensions or metrics ({@code E_EMPTY_AGGREGATION_QUERY}, row 3), a reference that does not
 * resolve ({@code E_NAME_NOT_FOUND}, row 4), a dimension naming a metric ({@code
 * E_METRIC_IN_DIMENSIONS}, row 5) and a metric naming a field ({@code E_FIELD_IN_METRICS}, row 6).
 * Each row is checked over the whole query before the next.
 */
final class QueryNames {

    static final String E_INVALID = "E_INVALID_QUERY";
    static final String E_EMPTY = "E_EMPTY_AGGREGATION_QUERY";
    static final String E_NOT_FOUND = "E_NAME_NOT_FOUND";
    static final String E_METRIC_IN_DIMENSIONS = "E_METRIC_IN_DIMENSIONS";
    static final String E_FIELD_IN_METRICS = "E_FIELD_IN_METRICS";

    private QueryNames() {}

    static void check(FieldNameResolver resolver, OssieQuery query) {
        List<OssieQuery.FieldRef> dimensions = new ArrayList<>(query.getRows());
        dimensions.addAll(query.getColumns());
        checkWellFormed(dimensions, query);
        if (dimensions.isEmpty() && query.getValues().isEmpty()) {
            throw new OssieQueryException(
                    E_EMPTY, "Ossie query has no columns to select — add rows, columns, or values");
        }
        checkResolve(resolver, dimensions, query);
        for (OssieQuery.FieldRef d : dimensions) {
            if (!resolver.hasField(d.getDataset(), d.getField())) {
                throw new OssieQueryException(
                        E_METRIC_IN_DIMENSIONS,
                        "Ossie query dimension '" + d.getDataset() + "." + d.getField()
                                + "' names a metric; a dimension names a field");
            }
        }
        for (OssieQuery.MetricRef m : query.getValues()) {
            if (!resolver.hasMetric(m.getMetric())) {
                throw new OssieQueryException(
                        E_FIELD_IN_METRICS,
                        "Ossie query metric '" + m.getMetric() + "' names a field; a metric names a metric");
            }
        }
    }

    private static void checkWellFormed(List<OssieQuery.FieldRef> dimensions, OssieQuery query) {
        for (OssieQuery.FieldRef d : dimensions) {
            if (isBlank(d.getDataset()) || isBlank(d.getField())) {
                throw new OssieQueryException(E_INVALID, "Ossie query dimension requires both dataset and field");
            }
        }
        for (OssieQuery.MetricRef m : query.getValues()) {
            if (isBlank(m.getMetric())) throw new OssieQueryException(E_INVALID, "Ossie query metric has no name");
        }
        for (OssieQuery.FilterExpr f : query.getFilters()) {
            if (isBlank(f.getDataset()) || isBlank(f.getField())) {
                throw new OssieQueryException(
                        E_INVALID,
                        "Ossie query filter on '" + f.getField()
                                + "' requires both dataset and field; a filter on a 0.3.0.dev0 document reads a"
                                + " dataset field");
            }
        }
    }

    private static void checkResolve(
            FieldNameResolver resolver, List<OssieQuery.FieldRef> dimensions, OssieQuery query) {
        for (OssieQuery.FieldRef d : dimensions) {
            boolean resolves = resolver.hasField(d.getDataset(), d.getField())
                    || resolver.hasDatasetMetric(d.getDataset(), d.getField());
            if (!resolves) throw notFound("dimension", d.getDataset(), d.getField(), resolver);
        }
        for (OssieQuery.MetricRef m : query.getValues()) {
            String name = m.getMetric();
            int dot = name.indexOf('.');
            boolean isField = dot > 0 && resolver.hasField(name.substring(0, dot), name.substring(dot + 1));
            if (!resolver.hasMetric(name) && !isField) {
                throw new OssieQueryException(
                        E_NOT_FOUND,
                        "Ossie query metric '" + name
                                + "' is not declared (select a model metric by name, a dataset metric as"
                                + " dataset.metric)");
            }
        }
        for (OssieQuery.FilterExpr f : query.getFilters()) {
            if (!resolver.hasField(f.getDataset(), f.getField())) {
                throw notFound("filter", f.getDataset(), f.getField(), resolver);
            }
        }
    }

    private static OssieQueryException notFound(String part, String dataset, String field, FieldNameResolver r) {
        String what = r.hasDataset(dataset)
                ? "field '" + field + "' is not declared in dataset '" + r.datasetName(dataset) + "'"
                : "dataset '" + dataset + "' is not declared";
        return new OssieQueryException(
                E_NOT_FOUND, "Ossie query " + part + " '" + dataset + "." + field + "' does not resolve: " + what);
    }

    private static boolean isBlank(String s) {
        return s == null || s.isBlank();
    }
}
