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
import bi.saiku.ossie.sql.OssieSql2026Rewriter.TargetEngine;
import java.util.List;
import java.util.regex.Pattern;

/**
 * Shelf expressions for legacy ({@code 0.1.x} / {@code 0.2.0.dev0}) documents.
 *
 * <p>{@code field.name} is the agent-facing alias and the field's chosen expression (see {@link
 * PortableExpressions}) is the raw warehouse column when it is a bare identifier; a field without
 * an expression falls back to its name (the shape our reference demo YAMLs use where the name IS
 * the raw column). A portable field expression that is not a bare identifier is emitted rewritten,
 * in parentheses. Metric {@code ANSI_SQL} text is emitted verbatim; a portable metric expression is
 * rewritten for the target engine.
 */
final class LegacyShelfExpressions implements ShelfExpressions {

    /** A bare (unquoted) identifier: such a field expression names a column of its dataset. */
    private static final Pattern BARE_IDENTIFIER = Pattern.compile("[A-Za-z_][A-Za-z0-9_$]*");

    private final SemanticModel semantic;
    private final TargetEngine engine;

    LegacyShelfExpressions(SemanticModel semantic) {
        this(semantic, TargetEngine.OTHER);
    }

    LegacyShelfExpressions(SemanticModel semantic, TargetEngine engine) {
        this.semantic = semantic;
        this.engine = engine == null ? TargetEngine.OTHER : engine;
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
        PortableExpressions.Choice choice = lookupFieldExpression(datasetName, fieldName);
        if (choice == null) return SqlQuoting.quote(datasetName) + "." + SqlQuoting.quote(fieldName);
        String text = choice.text();
        if (choice.isPortable() && !BARE_IDENTIFIER.matcher(text.strip()).matches()) {
            return "(" + PortableExpressions.engineSql(choice, engine) + ")";
        }
        String column = choice.isPortable() ? text.strip() : text;
        return SqlQuoting.quote(datasetName) + "." + SqlQuoting.quote(column);
    }

    @Override
    public ResolvedSql metric(String metricName) {
        for (Metric m : semantic.getMetrics()) {
            if (!metricName.equals(m.getName())) continue;
            PortableExpressions.Choice choice = PortableExpressions.choose(m.getExpression());
            if (choice != null) {
                return new ResolvedSql(PortableExpressions.engineSql(choice, engine), List.of(), List.of());
            }
            throw new IllegalStateException("Ossie metric '" + metricName
                    + "' has no OSSIE_SQL_2026 or ANSI_SQL expression declared in the model");
        }
        throw new IllegalArgumentException(
                "Ossie metric '" + metricName + "' not found in semantic model '" + semantic.getName() + "'");
    }

    /** A field's chosen expression, or null when the dataset or field isn't declared or has none. */
    private PortableExpressions.Choice lookupFieldExpression(String datasetName, String fieldName) {
        if (datasetName == null || fieldName == null) return null;
        for (Dataset ds : semantic.getDatasets()) {
            if (!datasetName.equalsIgnoreCase(ds.getName())) continue;
            for (Field field : ds.getFields()) {
                if (fieldName.equalsIgnoreCase(field.getName())) {
                    return PortableExpressions.choose(field.getExpression());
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
