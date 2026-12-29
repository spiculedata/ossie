/*
 *   Copyright 2026 Spicule Ltd
 *   Apache License, Version 2.0.
 */
package bi.saiku.ossie.sql.internal;

import bi.saiku.ossie.OssieVersions;
import bi.saiku.ossie.model.SemanticModel;
import bi.saiku.ossie.sql.OssieJoinPathException;
import bi.saiku.ossie.sql.OssieQuery;
import bi.saiku.ossie.sql.OssieSql2026Rewriter.TargetEngine;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Compile an {@link OssieQuery} to the SQL string the ossie-sql Calcite adapter executes.
 *
 * <p>The generated shape (illustrative):
 *
 * <pre>{@code
 * SELECT
 *   "customers"."region" AS "customers.region",
 *   SUM("orders"."amount") AS "revenue"
 * FROM "orders", "customers"
 * WHERE "customers"."region" = 'NA'
 * GROUP BY "customers"."region"
 * ORDER BY "customers"."region" ASC
 * LIMIT 100
 * }</pre>
 *
 * <p>Datasets are named unqualified in the FROM clause — the Calcite connection's
 * defaultSchema resolves them. Cross-dataset joins come from the {@link OssieAutoJoinRule} at
 * plan time, driven by the semantic model's relationships block; the emitted SQL only names the
 * datasets. For {@code 0.3.0.dev0} documents the FROM list is a {@link JoinGraph} join plan:
 * intermediate datasets are added, datasets no relationship chain reaches are rejected with
 * {@link OssieJoinPathException}, and {@code AGG} fan-out is checked across the whole query.
 *
 * <p>How field and metric names become SQL depends on the document version (see {@link
 * ShelfExpressions}). Legacy documents ({@code 0.1.x} / {@code 0.2.0.dev0}) read a field's {@code
 * ANSI_SQL} dialect entry as the raw column and a metric's {@code ANSI_SQL} text verbatim. From
 * {@code 0.3.0.dev0} ({@link OssieVersions#usesFieldNameResolution}) the portable {@code
 * expression.sql} is resolved with upstream Apache Ossie name resolution by {@link
 * FieldNameResolver}: rows, columns, filters and sorts use each field's resolved expression (so
 * computed fields group and filter correctly), and {@code values} accept model metrics by name and
 * dataset-scoped metrics as {@code dataset.metric}.
 */
public final class OssieShelfSqlTranslator {

    private static final Logger log = LoggerFactory.getLogger(OssieShelfSqlTranslator.class);

    private static final Set<String> KNOWN_AGGS = Set.of("SUM", "AVG", "MIN", "MAX", "COUNT");
    private static final Pattern OUTER_AGG = Pattern.compile("^\\s*(SUM|AVG|MIN|MAX|COUNT)\\s*\\((.*)\\)\\s*$");

    /**
     * Writes shelf filter values into the SQL text: called once per non-null value, in the order
     * the values appear in the text.
     */
    public interface FilterValueWriter {

        /** SQL for one filter value: a literal, or {@code ?} for a bind parameter. */
        String write(String value);

        /**
         * True when values may be written as bind parameters. IN filters are then written as
         * {@code (col = ? OR col = ?)}: Calcite turns a long IN list into a join with a VALUES
         * list, which some warehouses cannot type when its rows are parameters.
         */
        default boolean bindsParameters() {
            return false;
        }
    }

    /**
     * Every filter value as a SQL string literal (quotes doubled). Calcite converts the literal to
     * the type of the column it is compared with, so {@code '007'} stays text against a VARCHAR
     * column and becomes a number against a numeric one. Calcite reads string literals as
     * ISO-8859-1, so a value outside it only works as a bind parameter.
     */
    public static final FilterValueWriter STRING_LITERALS = OssieShelfSqlTranslator::stringLiteral;

    private final TargetEngine engine;
    private final FilterValueWriter filterValues;

    /** Translator for an unknown warehouse; portable expressions get engine-neutral rewrites. */
    public OssieShelfSqlTranslator() {
        this(TargetEngine.OTHER);
    }

    /** @param engine warehouse that portable (OSSIE_SQL_2026) expressions are rewritten for */
    public OssieShelfSqlTranslator(TargetEngine engine) {
        this(engine, STRING_LITERALS);
    }

    private OssieShelfSqlTranslator(TargetEngine engine, FilterValueWriter filterValues) {
        this.engine = engine == null ? TargetEngine.OTHER : engine;
        this.filterValues = filterValues == null ? STRING_LITERALS : filterValues;
    }

    /**
     * This translator, writing filter values with {@code writer} ({@link #STRING_LITERALS} by
     * default). A writer may keep per-translation state, so use a fresh one per translation.
     */
    public OssieShelfSqlTranslator withFilterValues(FilterValueWriter writer) {
        return new OssieShelfSqlTranslator(engine, writer);
    }

    /** {@code value} as a SQL string literal, single quotes doubled. */
    public static String stringLiteral(String value) {
        return "'" + value.replace("'", "''") + "'";
    }

    /** Translate against a legacy-shaped model (no document version). */
    public String translate(OssieQuery query, SemanticModel semantic) {
        return translate(query, semantic, null);
    }

    /**
     * Translate a shelf query. {@code documentVersion} is the Ossie document's {@code version};
     * it selects upstream name resolution for {@code 0.3.0.dev0} and later.
     */
    public String translate(OssieQuery query, SemanticModel semantic, String documentVersion) {
        if (semantic == null) throw new IllegalStateException("Ossie semantic model is required");
        if (query.getFactDataset() == null || query.getFactDataset().isBlank()) {
            throw new IllegalArgumentException("OssieQuery.factDataset is required");
        }
        ShelfExpressions expressions = OssieVersions.usesFieldNameResolution(documentVersion)
                ? new FieldNameResolver(semantic, engine)
                : new LegacyShelfExpressions(semantic, engine, documentVersion);

        Set<String> datasets = referencedDatasets(query, expressions);
        List<NamedMetric> metrics = new ArrayList<>();
        for (OssieQuery.MetricRef v : query.getValues()) {
            ShelfExpressions.ResolvedSql metric = expressions.metric(v.getMetric());
            datasets.addAll(metric.datasets());
            metrics.add(new NamedMetric(v, metric));
        }

        // --- SELECT + GROUP BY ---
        List<String> selectCols = new ArrayList<>();
        List<String> groupByCols = new ArrayList<>();
        List<OssieQuery.FieldRef> dimensions = new ArrayList<>(query.getRows());
        dimensions.addAll(query.getColumns());
        for (OssieQuery.FieldRef f : dimensions) {
            String qref = qualifiedField(f, expressions);
            selectCols.add(qref + " AS " + quoteAlias(f.getDataset() + "." + f.getField()));
            groupByCols.add(qref);
        }
        for (NamedMetric m : metrics) selectCols.add(metricColumn(m));
        if (selectCols.isEmpty()) {
            throw new IllegalArgumentException("OssieQuery has no columns to select — add rows, columns, or values");
        }

        StringBuilder sql = new StringBuilder("SELECT ").append(String.join(", ", selectCols));

        // --- FROM ---
        List<String> fromRefs = new ArrayList<>();
        for (String ds : fromDatasets(datasets, metrics, expressions)) fromRefs.add(quoteRef(ds));
        sql.append(" FROM ").append(String.join(", ", fromRefs));

        // --- WHERE ---
        List<String> whereClauses = new ArrayList<>();
        for (OssieQuery.FilterExpr f : query.getFilters()) whereClauses.add(filterToSql(f, expressions));
        if (!whereClauses.isEmpty()) sql.append(" WHERE ").append(String.join(" AND ", whereClauses));

        // --- GROUP BY (only when the query has values — otherwise it's a rowset) ---
        if (!query.getValues().isEmpty() && !groupByCols.isEmpty()) {
            sql.append(" GROUP BY ").append(String.join(", ", groupByCols));
        }

        return sql.append(orderByAndLimit(query, expressions)).toString();
    }

    private String orderByAndLimit(OssieQuery query, ShelfExpressions expressions) {
        StringBuilder sql = new StringBuilder();
        if (!query.getSorts().isEmpty()) sql.append(" ORDER BY ").append(orderBy(query, expressions));
        if (query.getLimit() != null && query.getLimit() > 0)
            sql.append(" LIMIT ").append(query.getLimit());
        return sql.toString();
    }

    /** A metric's select item, with any aggregation override applied. */
    private String metricColumn(NamedMetric m) {
        OssieQuery.MetricRef v = m.ref();
        String expr = m.resolved().sql();
        if (v.getAggregationOverride() != null && !v.getAggregationOverride().isBlank()) {
            expr = swapAggregation(expr, v.getAggregationOverride().toUpperCase());
        }
        return expr + " AS " + quoteAlias(v.getMetric());
    }

    /** A selected metric and its resolution. */
    private record NamedMetric(OssieQuery.MetricRef ref, ShelfExpressions.ResolvedSql resolved) {}

    /**
     * The FROM list. For {@code 0.3.0.dev0} documents it is the join plan over every referenced
     * dataset (intermediate datasets added, unconnected ones rejected with {@link
     * OssieJoinPathException}) and each metric's {@code AGG} datasets are checked for fan-out
     * against all of it, shelf-only datasets included. Legacy documents keep their FROM list and
     * only log a warning when the datasets have no join path, as a cross join will run.
     */
    private static List<String> fromDatasets(
            Set<String> datasets, List<NamedMetric> metrics, ShelfExpressions expressions) {
        if (!(expressions instanceof FieldNameResolver resolver)) {
            warnWithoutJoinPath(datasets, expressions);
            return List.copyOf(datasets);
        }
        JoinGraph graph = resolver.joinGraph();
        List<String> plan = graph.joinPlan("query", datasets);
        for (NamedMetric m : metrics) {
            graph.rejectFanOut(
                    "query metric '" + m.ref().getMetric() + "'", m.resolved().aggDatasets(), plan);
        }
        return plan;
    }

    private static void warnWithoutJoinPath(Set<String> datasets, ShelfExpressions expressions) {
        if (!(expressions instanceof LegacyShelfExpressions legacy)) return;
        try {
            new JoinGraph(legacy.model()).joinPlan("query", datasets);
        } catch (IllegalArgumentException e) {
            // Legacy shelf behaviour is unchanged: never reject, only warn.
            log.warn("{} Legacy document: running the query unchanged, which may repeat rows.", e.getMessage());
        }
    }

    /**
     * Datasets the shelf names (fact first), in the model's spelling so the FROM list never names
     * one dataset twice; metric-referenced datasets are added later.
     */
    private static Set<String> referencedDatasets(OssieQuery query, ShelfExpressions expressions) {
        List<String> named = new ArrayList<>();
        named.add(query.getFactDataset());
        for (OssieQuery.FieldRef f : query.getRows()) named.add(f.getDataset());
        for (OssieQuery.FieldRef f : query.getColumns()) named.add(f.getDataset());
        for (OssieQuery.FilterExpr f : query.getFilters()) {
            if (f.getDataset() != null) named.add(f.getDataset());
        }
        for (OssieQuery.SortRef s : query.getSorts()) {
            if (s.getDataset() != null) named.add(s.getDataset());
        }
        Set<String> datasets = new LinkedHashSet<>();
        for (String name : named) datasets.add(name == null ? null : expressions.datasetName(name));
        return datasets;
    }

    private String orderBy(OssieQuery query, ShelfExpressions expressions) {
        List<String> orderCols = new ArrayList<>();
        for (OssieQuery.SortRef s : query.getSorts()) {
            String ref = s.getMetric() != null && !s.getMetric().isBlank()
                    ? quoteRef(s.getMetric())
                    : expressions.field(s.getDataset(), s.getField());
            orderCols.add(ref + " " + normalizedDirection(s.getDirection()));
        }
        return String.join(", ", orderCols);
    }

    /**
     * Rewrite the outer aggregation function on a metric expression. Only fires when the expression
     * looks like {@code AGG(...)} at the top level AND the override is known; otherwise
     * pass-through. Preserves declared {@code COUNT(*)} as-is when the override isn't COUNT —
     * {@code SUM(*)} is a parse error in every ANSI dialect.
     */
    static String swapAggregation(String expr, String override) {
        if (expr == null || override == null || !KNOWN_AGGS.contains(override)) return expr;
        Matcher m = OUTER_AGG.matcher(expr);
        if (!m.matches()) return expr;
        String inner = m.group(2);
        int depth = 0;
        for (int i = 0; i < inner.length(); i++) {
            char c = inner.charAt(i);
            if (c == '(') depth++;
            else if (c == ')') {
                depth--;
                if (depth < 0) return expr;
            }
        }
        if (depth != 0) return expr;
        if ("*".equals(inner.trim()) && !"COUNT".equals(override)) return expr;
        return override + "(" + inner + ")";
    }

    private String qualifiedField(OssieQuery.FieldRef f, ShelfExpressions expressions) {
        if (f.getDataset() == null || f.getField() == null) {
            throw new IllegalArgumentException("FieldRef requires both dataset and field");
        }
        return expressions.field(f.getDataset(), f.getField());
    }

    private String filterToSql(OssieQuery.FilterExpr f, ShelfExpressions expressions) {
        String col;
        if (f.getDataset() != null && !f.getDataset().isBlank()) {
            col = expressions.field(f.getDataset(), f.getField());
        } else {
            col = quoteRef(f.getField());
        }
        String op = f.getOp() == null ? "EQ" : f.getOp().toUpperCase();
        switch (op) {
            case "EQ":
                return col + " = " + literal(f.getValue());
            case "NEQ":
                return col + " <> " + literal(f.getValue());
            case "LT":
                return col + " < " + literal(f.getValue());
            case "LTE":
                return col + " <= " + literal(f.getValue());
            case "GT":
                return col + " > " + literal(f.getValue());
            case "GTE":
                return col + " >= " + literal(f.getValue());
            case "IN":
                return inList(col, f.getValues());
            case "BETWEEN":
                if (f.getValues().size() < 2) throw new IllegalArgumentException("BETWEEN filter requires two values");
                return col + " BETWEEN " + literal(f.getValues().get(0)) + " AND "
                        + literal(f.getValues().get(1));
            case "IS_NULL":
                return col + " IS NULL";
            case "IS_NOT_NULL":
                return col + " IS NOT NULL";
            default:
                throw new IllegalArgumentException("Unsupported filter op: " + f.getOp());
        }
    }

    private String inList(String col, List<String> values) {
        if (values.isEmpty()) return "1 = 0";
        List<String> items = new ArrayList<>();
        if (filterValues.bindsParameters()) {
            for (String v : values) items.add(col + " = " + literal(v));
            return "(" + String.join(" OR ", items) + ")";
        }
        for (String v : values) items.add(literal(v));
        return col + " IN (" + String.join(", ", items) + ")";
    }

    /** A filter value as SQL: written by {@link #filterValues}, whatever the column type. */
    private String literal(String v) {
        if (v == null) return "NULL";
        return filterValues.write(v);
    }

    private String normalizedDirection(String dir) {
        if (dir != null && dir.equalsIgnoreCase("DESC")) return "DESC";
        return "ASC";
    }

    private String quoteRef(String ident) {
        return SqlQuoting.quote(ident);
    }

    private String quoteAlias(String alias) {
        return quoteRef(alias);
    }
}
