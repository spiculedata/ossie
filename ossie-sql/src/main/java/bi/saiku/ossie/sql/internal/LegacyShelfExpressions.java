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
import org.apache.calcite.sql.SqlIdentifier;
import org.apache.calcite.sql.SqlNode;
import org.apache.calcite.sql.parser.SqlParserPos;

/**
 * Shelf expressions for legacy ({@code 0.1.x} / {@code 0.2.0.dev0}) documents.
 *
 * <p>{@code field.name} is the agent-facing alias and the field's chosen expression (see {@link
 * PortableExpressions}) is the raw warehouse column when it is a bare identifier; a field without
 * an expression falls back to its name (the shape our reference demo YAMLs use where the name IS
 * the raw column). A portable ({@code 0.2.0.dev0} {@code OSSIE_SQL_2026}) field expression that is
 * not a bare identifier has its unqualified column names qualified with the dataset, so two joined
 * datasets sharing a column name stay unambiguous, and is emitted rewritten, in parentheses. Metric
 * {@code ANSI_SQL} text is emitted verbatim; a portable metric expression is rewritten for the
 * target engine.
 */
final class LegacyShelfExpressions implements ShelfExpressions {

    /** A bare (unquoted) identifier: such a field expression names a column of its dataset. */
    private static final Pattern BARE_IDENTIFIER = Pattern.compile("[A-Za-z_][A-Za-z0-9_$]*");

    private final SemanticModel semantic;
    private final TargetEngine engine;
    private final String documentVersion;

    /**
     * @param engine warehouse portable expressions are rewritten for
     * @param documentVersion the legacy document's version; only {@code 0.2.0.dev0} has portable
     *     entries
     */
    LegacyShelfExpressions(SemanticModel semantic, TargetEngine engine, String documentVersion) {
        this.semantic = semantic;
        this.engine = engine == null ? TargetEngine.OTHER : engine;
        this.documentVersion = documentVersion;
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
            return "(" + portableFieldSql(datasetName, fieldName, text) + ")";
        }
        String column = choice.isPortable() ? text.strip() : text;
        return SqlQuoting.quote(datasetName) + "." + SqlQuoting.quote(column);
    }

    /** A portable field expression with its unqualified columns qualified, rewritten for the engine. */
    private String portableFieldSql(String datasetName, String fieldName, String text) {
        String label = "field '" + datasetName + "." + fieldName + "'";
        SqlNode qualified = FieldNameResolver.parse(text, label).accept(new QualifyingShuttle(datasetName, label));
        return FieldNameResolver.renderPortable(qualified, engine);
    }

    /**
     * Qualifies one-part column names with the dataset; names a legacy expression already
     * qualified are kept as written.
     */
    private static final class QualifyingShuttle extends ResolvingShuttle {
        private final String datasetName;

        QualifyingShuttle(String datasetName, String label) {
            super(label);
            this.datasetName = datasetName;
        }

        @Override
        protected SqlNode resolveIdentifier(SqlIdentifier id) {
            if (id.names.size() != 1) return id;
            return new SqlIdentifier(List.of(datasetName, id.names.get(0)), SqlParserPos.ZERO);
        }
    }

    @Override
    public ResolvedSql metric(String metricName) {
        for (Metric m : semantic.getMetrics()) {
            if (!metricName.equals(m.getName())) continue;
            PortableExpressions.Choice choice = PortableExpressions.choose(m.getExpression(), documentVersion);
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
                    return PortableExpressions.choose(field.getExpression(), documentVersion);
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
