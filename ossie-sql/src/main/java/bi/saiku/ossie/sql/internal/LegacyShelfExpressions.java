/*
 *   Copyright 2026 Spicule Ltd
 *   Apache License, Version 2.0.
 */
package bi.saiku.ossie.sql.internal;

import bi.saiku.ossie.model.Dataset;
import bi.saiku.ossie.model.DialectExpression;
import bi.saiku.ossie.model.Expression;
import bi.saiku.ossie.model.Field;
import bi.saiku.ossie.model.Metric;
import bi.saiku.ossie.model.SemanticModel;
import java.util.List;

/**
 * Shelf expressions for legacy ({@code 0.1.x} / {@code 0.2.0.dev0}) documents.
 *
 * <p>{@code field.name} is the agent-facing alias and {@code field.expression.dialects[ANSI_SQL]}
 * is the raw warehouse column; a field without an expression falls back to its name (the shape
 * our reference demo YAMLs use where the name IS the raw column). Metric {@code ANSI_SQL} text is
 * emitted verbatim.
 */
final class LegacyShelfExpressions implements ShelfExpressions {

    private final SemanticModel semantic;

    LegacyShelfExpressions(SemanticModel semantic) {
        this.semantic = semantic;
    }

    SemanticModel model() {
        return semantic;
    }

    @Override
    public String datasetName(String datasetName) {
        return datasetName;
    }

    @Override
    public String field(String datasetName, String fieldName) {
        String columnExpr = lookupFieldExpression(datasetName, fieldName);
        String col = (columnExpr != null && !columnExpr.isBlank()) ? columnExpr : fieldName;
        return SqlQuoting.quote(datasetName) + "." + SqlQuoting.quote(col);
    }

    @Override
    public ResolvedSql metric(String metricName) {
        for (Metric m : semantic.getMetrics()) {
            if (metricName.equals(m.getName())) {
                String expr = firstAnsiDialect(m.getExpression());
                if (expr != null && !expr.isBlank()) return new ResolvedSql(expr, List.of(), List.of());
                throw new IllegalStateException(
                        "Ossie metric '" + metricName + "' has no ANSI SQL expression declared in the model");
            }
        }
        throw new IllegalArgumentException(
                "Ossie metric '" + metricName + "' not found in semantic model '" + semantic.getName() + "'");
    }

    /** A field's ANSI_SQL expression, or null when the dataset or field isn't declared. */
    private String lookupFieldExpression(String datasetName, String fieldName) {
        if (datasetName == null || fieldName == null) return null;
        for (Dataset ds : semantic.getDatasets()) {
            if (!datasetName.equalsIgnoreCase(ds.getName())) continue;
            for (Field field : ds.getFields()) {
                if (fieldName.equalsIgnoreCase(field.getName())) {
                    return firstAnsiDialect(field.getExpression());
                }
            }
        }
        return null;
    }

    /** First-declared ANSI_SQL dialect entry, or null when there is none. */
    static String firstAnsiDialect(Expression expr) {
        if (expr == null || expr.getDialects() == null) return null;
        for (DialectExpression de : expr.getDialects()) {
            if (de == null || de.getDialect() == null) continue;
            if (DialectExpression.ANSI_SQL.equalsIgnoreCase(de.getDialect())) return de.getExpression();
        }
        return null;
    }
}
