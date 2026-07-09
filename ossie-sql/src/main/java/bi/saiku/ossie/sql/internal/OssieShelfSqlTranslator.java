/*
 *   Copyright 2026 Spicule Ltd
 *   Apache License, Version 2.0.
 */
package bi.saiku.ossie.sql.internal;

import bi.saiku.ossie.model.DialectExpression;
import bi.saiku.ossie.model.Field;
import bi.saiku.ossie.model.Metric;
import bi.saiku.ossie.model.SemanticModel;
import bi.saiku.ossie.sql.OssieQuery;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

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
 * datasets.
 *
 * <p>Field references walk the DTO tree for their ANSI_SQL expression: {@code field.name} is the
 * agent-facing alias, {@code field.expression.dialects[ANSI_SQL]} is the raw column. This
 * separation lets converters (dbt/MetricFlow → OSI) name fields as friendly aliases mapped to
 * arbitrary warehouse column names. If a field declares no expression the translator falls
 * back to the field name — the shape our reference demo YAMLs use where the name IS the raw
 * column.
 */
public final class OssieShelfSqlTranslator {

    private static final Set<String> KNOWN_AGGS = Set.of("SUM", "AVG", "MIN", "MAX", "COUNT");
    private static final Pattern OUTER_AGG = Pattern.compile("^\\s*(SUM|AVG|MIN|MAX|COUNT)\\s*\\((.*)\\)\\s*$");

    public String translate(OssieQuery query, SemanticModel semantic) {
        if (semantic == null) throw new IllegalStateException("Ossie semantic model is required");
        if (query.getFactDataset() == null || query.getFactDataset().isBlank()) {
            throw new IllegalArgumentException("OssieQuery.factDataset is required");
        }

        // --- collect referenced datasets ---
        Set<String> datasets = new LinkedHashSet<>();
        datasets.add(query.getFactDataset());
        for (OssieQuery.FieldRef f : query.getRows()) datasets.add(f.getDataset());
        for (OssieQuery.FieldRef f : query.getColumns()) datasets.add(f.getDataset());
        for (OssieQuery.FilterExpr f : query.getFilters()) {
            if (f.getDataset() != null) datasets.add(f.getDataset());
        }
        for (OssieQuery.SortRef s : query.getSorts()) {
            if (s.getDataset() != null) datasets.add(s.getDataset());
        }

        // --- SELECT + GROUP BY ---
        List<String> selectCols = new ArrayList<>();
        List<String> groupByCols = new ArrayList<>();
        for (OssieQuery.FieldRef f : query.getRows()) {
            String qref = qualifiedField(f, semantic);
            selectCols.add(qref + " AS " + quoteAlias(f.getDataset() + "." + f.getField()));
            groupByCols.add(qref);
        }
        for (OssieQuery.FieldRef f : query.getColumns()) {
            String qref = qualifiedField(f, semantic);
            selectCols.add(qref + " AS " + quoteAlias(f.getDataset() + "." + f.getField()));
            groupByCols.add(qref);
        }
        for (OssieQuery.MetricRef v : query.getValues()) {
            String expr = lookupMetricExpression(semantic, v.getMetric());
            if (v.getAggregationOverride() != null
                    && !v.getAggregationOverride().isBlank()) {
                expr = swapAggregation(expr, v.getAggregationOverride().toUpperCase());
            }
            selectCols.add(expr + " AS " + quoteAlias(v.getMetric()));
        }
        if (selectCols.isEmpty()) {
            throw new IllegalArgumentException("OssieQuery has no columns to select — add rows, columns, or values");
        }

        StringBuilder sql = new StringBuilder("SELECT ").append(String.join(", ", selectCols));

        // --- FROM ---
        List<String> fromRefs = new ArrayList<>();
        for (String ds : datasets) fromRefs.add(quoteRef(ds));
        sql.append(" FROM ").append(String.join(", ", fromRefs));

        // --- WHERE ---
        List<String> whereClauses = new ArrayList<>();
        for (OssieQuery.FilterExpr f : query.getFilters()) whereClauses.add(filterToSql(f, semantic));
        if (!whereClauses.isEmpty()) sql.append(" WHERE ").append(String.join(" AND ", whereClauses));

        // --- GROUP BY (only when the query has values — otherwise it's a rowset) ---
        if (!query.getValues().isEmpty() && !groupByCols.isEmpty()) {
            sql.append(" GROUP BY ").append(String.join(", ", groupByCols));
        }

        // --- ORDER BY ---
        if (!query.getSorts().isEmpty()) {
            List<String> orderCols = new ArrayList<>();
            for (OssieQuery.SortRef s : query.getSorts()) {
                String ref;
                if (s.getMetric() != null && !s.getMetric().isBlank()) {
                    ref = quoteRef(s.getMetric());
                } else {
                    String colExpr = lookupFieldExpression(semantic, s.getDataset(), s.getField());
                    String col = (colExpr != null && !colExpr.isBlank()) ? quoteRef(colExpr) : quoteRef(s.getField());
                    ref = quoteRef(s.getDataset()) + "." + col;
                }
                orderCols.add(ref + " " + normalizedDirection(s.getDirection()));
            }
            sql.append(" ORDER BY ").append(String.join(", ", orderCols));
        }

        if (query.getLimit() != null && query.getLimit() > 0)
            sql.append(" LIMIT ").append(query.getLimit());
        return sql.toString();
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

    private String qualifiedField(OssieQuery.FieldRef f, SemanticModel semantic) {
        if (f.getDataset() == null || f.getField() == null) {
            throw new IllegalArgumentException("FieldRef requires both dataset and field");
        }
        String columnExpr = lookupFieldExpression(semantic, f.getDataset(), f.getField());
        String col = (columnExpr != null && !columnExpr.isBlank()) ? quoteRef(columnExpr) : quoteRef(f.getField());
        return quoteRef(f.getDataset()) + "." + col;
    }

    /**
     * Look up a field's ANSI_SQL expression in the semantic model. Returns null if the dataset or
     * field isn't declared. Null triggers the fallback-to-field-name behaviour above.
     */
    private String lookupFieldExpression(SemanticModel semantic, String datasetName, String fieldName) {
        if (semantic == null || datasetName == null || fieldName == null) return null;
        for (bi.saiku.ossie.model.Dataset ds : semantic.getDatasets()) {
            if (!datasetName.equalsIgnoreCase(ds.getName())) continue;
            for (Field field : ds.getFields()) {
                if (fieldName.equalsIgnoreCase(field.getName())) {
                    return firstAnsiDialect(field.getExpression());
                }
            }
        }
        return null;
    }

    private String lookupMetricExpression(SemanticModel semantic, String metricName) {
        for (Metric m : semantic.getMetrics()) {
            if (metricName.equals(m.getName())) {
                String expr = firstAnsiDialect(m.getExpression());
                if (expr != null && !expr.isBlank()) return expr;
                throw new IllegalStateException(
                        "Ossie metric '" + metricName + "' has no ANSI SQL expression declared in the model");
            }
        }
        throw new IllegalArgumentException(
                "Ossie metric '" + metricName + "' not found in semantic model '" + semantic.getName() + "'");
    }

    /**
     * Walk an {@link bi.saiku.ossie.model.Expression} for its ANSI_SQL dialect. First-declared wins
     * if multiple ANSI entries are present. Returns null when the expression or dialects list is
     * empty — the caller decides how to fall back.
     */
    private String firstAnsiDialect(bi.saiku.ossie.model.Expression expr) {
        if (expr == null || expr.getDialects() == null) return null;
        for (DialectExpression de : expr.getDialects()) {
            if (de == null || de.getDialect() == null) continue;
            if ("ANSI_SQL".equalsIgnoreCase(de.getDialect())) return de.getExpression();
        }
        return null;
    }

    private String filterToSql(OssieQuery.FilterExpr f, SemanticModel semantic) {
        String col;
        if (f.getDataset() != null && !f.getDataset().isBlank()) {
            String colExpr = lookupFieldExpression(semantic, f.getDataset(), f.getField());
            String colName = (colExpr != null && !colExpr.isBlank()) ? colExpr : f.getField();
            col = quoteRef(f.getDataset()) + "." + quoteRef(colName);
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
                if (f.getValues().isEmpty()) return "1 = 0";
                List<String> lits = new ArrayList<>();
                for (String v : f.getValues()) lits.add(literal(v));
                return col + " IN (" + String.join(", ", lits) + ")";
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

    private String literal(String v) {
        if (v == null) return "NULL";
        if (v.matches("-?\\d+(\\.\\d+)?")) return v;
        return "'" + v.replace("'", "''") + "'";
    }

    private String normalizedDirection(String dir) {
        if (dir != null && dir.equalsIgnoreCase("DESC")) return "DESC";
        return "ASC";
    }

    private String quoteRef(String ident) {
        if (ident == null) throw new IllegalArgumentException("identifier is null");
        return "\"" + ident.replace("\"", "\"\"") + "\"";
    }

    private String quoteAlias(String alias) {
        return quoteRef(alias);
    }
}
