/*
 *   Copyright 2026 Spicule Ltd
 *   Apache License, Version 2.0.
 */
package bi.saiku.ossie.sql.internal;

import java.util.List;

/**
 * How {@link OssieShelfSqlTranslator} turns the names on a shelf (dataset fields and metrics)
 * into SQL text. Two implementations, chosen by document version:
 *
 * <ul>
 *   <li>{@link LegacyShelfExpressions} — {@code 0.1.x} / {@code 0.2.0.dev0}: a field's
 *       {@code ANSI_SQL} dialect entry is a raw source column, a metric's {@code ANSI_SQL} entry
 *       is emitted verbatim.
 *   <li>{@link FieldNameResolver} — {@code 0.3.0.dev0} and later: upstream Apache Ossie name
 *       resolution over the portable {@code expression.sql}.
 * </ul>
 */
interface ShelfExpressions {

    /** The model's spelling of a dataset name the shelf refers to (legacy: unchanged). */
    String datasetName(String datasetName);

    /** SQL for a dataset field, qualified with the dataset name as table alias. */
    String field(String datasetName, String fieldName);

    /** SQL for a metric selected by name, plus the datasets it reads. */
    ResolvedSql metric(String metricName);

    /**
     * A resolved metric expression.
     *
     * @param sql the SQL text to select
     * @param datasets the datasets the expression reads, as a join plan (intermediate datasets
     *     included); empty when unknown (legacy documents)
     * @param aggDatasets the datasets whose metric is evaluated over the joined rows (via {@code
     *     AGG}, or a dataset metric selected directly), checked for fan-out against the query
     */
    record ResolvedSql(String sql, List<String> datasets, List<String> aggDatasets) {
        public ResolvedSql {
            datasets = List.copyOf(datasets);
            aggDatasets = List.copyOf(aggDatasets);
        }
    }
}
