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
import bi.saiku.ossie.model.Relationship;
import bi.saiku.ossie.model.SemanticModel;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import org.apache.calcite.avatica.util.Casing;
import org.apache.calcite.avatica.util.Quoting;
import org.apache.calcite.sql.SqlCall;
import org.apache.calcite.sql.SqlDialect;
import org.apache.calcite.sql.SqlIdentifier;
import org.apache.calcite.sql.SqlNode;
import org.apache.calcite.sql.dialect.CalciteSqlDialect;
import org.apache.calcite.sql.parser.SqlParseException;
import org.apache.calcite.sql.parser.SqlParser;
import org.apache.calcite.sql.parser.SqlParserPos;
import org.apache.calcite.sql.validate.SqlConformanceEnum;

/**
 * Upstream Apache Ossie name resolution for {@code 0.3.0.dev0} documents (core spec, "Name
 * Resolution"):
 *
 * <ul>
 *   <li>A <b>field</b> expression names columns of its dataset's {@code source}, unqualified. It is
 *       emitted with the dataset name as table alias: {@code LOWER(COUNTRY)} in {@code customers}
 *       becomes {@code LOWER("customers"."COUNTRY")}.
 *   <li>A <b>dataset-scoped metric</b> names that dataset's fields unqualified (each replaced by
 *       the field's resolved expression) and raw source columns as {@code source.column}. {@code
 *       AGG(source.measure)} needs a measure-relation source, which this adapter doesn't read, so
 *       it is rejected.
 *   <li>A <b>model-scoped metric</b> names fields as {@code dataset.field}; {@code
 *       AGG(dataset.metric)} inlines that dataset-scoped metric's resolved aggregate.
 * </ul>
 *
 * <p>Expressions are parsed with Calcite's SQL parser, identifiers are rewritten on the tree, and
 * the result is unparsed once with double-quoted identifiers — so substituted field expressions
 * keep their precedence ({@code SUM(amount_cents)} with {@code amount_cents = ORDER_TOTAL * 100}
 * stays one operand). The ossie-sql Calcite connection is case-insensitive, so quoting every
 * identifier is safe. Model objects are only read.
 */
final class FieldNameResolver implements ShelfExpressions {

    private static final String SOURCE = "source";
    private static final SqlDialect DIALECT = CalciteSqlDialect.DEFAULT;
    private static final SqlParser.Config PARSER_CONFIG = SqlParser.config()
            .withQuoting(Quoting.DOUBLE_QUOTE)
            .withUnquotedCasing(Casing.UNCHANGED)
            .withQuotedCasing(Casing.UNCHANGED)
            .withConformance(SqlConformanceEnum.LENIENT);

    private final SemanticModel model;

    FieldNameResolver(SemanticModel model) {
        this.model = Objects.requireNonNull(model, "model");
    }

    @Override
    public String datasetName(String datasetName) {
        return requireDataset(datasetName).getName();
    }

    @Override
    public String field(String datasetName, String fieldName) {
        return render(fieldNode(requireDataset(datasetName), fieldName));
    }

    /**
     * Resolve a metric selected by name: a model-scoped metric by its name, or a dataset-scoped
     * metric as {@code dataset.metric}.
     */
    @Override
    public ResolvedSql metric(String metricName) {
        for (Metric m : model.getMetrics()) {
            if (m != null && metricName.equals(m.getName())) return modelMetric(m);
        }
        int dot = metricName.indexOf('.');
        if (dot > 0) {
            Dataset ds = findDataset(metricName.substring(0, dot));
            Metric dm = ds == null ? null : ds.findMetric(metricName.substring(dot + 1));
            if (dm != null) return new ResolvedSql(render(datasetMetricNode(ds, dm)), List.of(ds.getName()));
        }
        throw new IllegalArgumentException("Ossie metric '" + metricName + "' not found in semantic model '"
                + model.getName() + "' (select a model metric by name, a dataset metric as dataset.metric)");
    }

    /** Resolve a model-scoped metric. */
    ResolvedSql modelMetric(Metric metric) {
        String label = "model metric '" + metric.getName() + "'";
        ModelMetricShuttle shuttle = new ModelMetricShuttle(label);
        SqlNode resolved = parseExpression(metric.getExpression(), label).accept(shuttle);
        rejectFanOut(label, shuttle.aggDatasets, shuttle.datasets);
        return new ResolvedSql(render(resolved), List.copyOf(shuttle.datasets));
    }

    /**
     * The source column a relationship or key field reads, for joins planned on raw table
     * columns. Only a field whose expression is a bare source column has one.
     *
     * @throws IllegalArgumentException when the field is undeclared or computed
     */
    String keyColumn(String datasetName, String fieldName) {
        Dataset ds = requireDataset(datasetName);
        Field field = requireField(ds, fieldName);
        if (expressionText(field.getExpression()) == null) return field.getName();
        SqlNode node = parseExpression(field.getExpression(), fieldLabel(ds, field));
        if (node instanceof SqlIdentifier id && id.names.size() == 1 && !id.isStar()) {
            return id.names.get(0);
        }
        throw new IllegalArgumentException("Ossie key field '" + ds.getName() + "." + field.getName()
                + "' is a computed expression (" + expressionText(field.getExpression())
                + "); relationship keys must be fields whose expression is a single source column");
    }

    // --- fields -------------------------------------------------------------------------------

    private SqlNode fieldNode(Dataset ds, String fieldName) {
        Field field = requireField(ds, fieldName);
        if (expressionText(field.getExpression()) == null) return column(ds, field.getName());
        String label = fieldLabel(ds, field);
        return parseExpression(field.getExpression(), label).accept(new SourceColumnShuttle(ds, label));
    }

    /** Field expressions: every identifier is an unqualified column of the dataset's source. */
    private static final class SourceColumnShuttle extends ResolvingShuttle {
        private final Dataset dataset;

        SourceColumnShuttle(Dataset dataset, String label) {
            super(label);
            this.dataset = dataset;
        }

        @Override
        protected SqlNode resolveIdentifier(SqlIdentifier id) {
            if (id.names.size() == 1) return column(dataset, id.names.get(0));
            throw new IllegalArgumentException("Ossie " + label + " refers to '" + id
                    + "'; a field expression names columns of its dataset's source, unqualified");
        }
    }

    // --- dataset-scoped metrics ---------------------------------------------------------------

    private SqlNode datasetMetricNode(Dataset ds, Metric metric) {
        String label = "dataset metric '" + ds.getName() + "." + metric.getName() + "'";
        return parseExpression(metric.getExpression(), label).accept(new DatasetMetricShuttle(ds, label));
    }

    /** Unqualified names are the dataset's fields; {@code source.column} is a raw source column. */
    private final class DatasetMetricShuttle extends ResolvingShuttle {
        private final Dataset dataset;

        DatasetMetricShuttle(Dataset dataset, String label) {
            super(label);
            this.dataset = dataset;
        }

        @Override
        protected SqlNode resolveAgg(SqlCall call) {
            throw new IllegalArgumentException("Ossie " + label + " calls " + call
                    + ": a dataset metric may only call AGG(source.measure), which evaluates a measure of a"
                    + " measure-relation source, but dataset '" + dataset.getName()
                    + "' reads a table, which has no measures");
        }

        @Override
        protected SqlNode resolveIdentifier(SqlIdentifier id) {
            if (id.names.size() == 1) return datasetField(id.names.get(0));
            if (id.names.size() == 2 && isSourceQualifier(id.names.get(0))) {
                return column(dataset, id.names.get(1));
            }
            throw new IllegalArgumentException("Ossie " + label + " refers to '" + id
                    + "'; a dataset metric names its dataset's fields unqualified, or source columns as"
                    + " source.column");
        }

        private SqlNode datasetField(String name) {
            if (dataset.findField(name) == null) {
                throw new IllegalArgumentException("Ossie " + label + " refers to '" + name
                        + "', which is not a field of dataset '" + dataset.getName() + "' (fields: "
                        + fieldNames(dataset) + "); write source." + name + " for a source column");
            }
            return fieldNode(dataset, name);
        }

        /** {@code source} qualifies source columns unless the dataset declares a field named so. */
        private boolean isSourceQualifier(String qualifier) {
            return SOURCE.equalsIgnoreCase(qualifier) && dataset.findField(SOURCE) == null;
        }
    }

    // --- model-scoped metrics -----------------------------------------------------------------

    /** Identifiers are {@code dataset.field}; {@code AGG(dataset.metric)} inlines a dataset metric. */
    private final class ModelMetricShuttle extends ResolvingShuttle {
        private final Set<String> datasets = new LinkedHashSet<>();
        private final Set<String> aggDatasets = new LinkedHashSet<>();

        ModelMetricShuttle(String label) {
            super(label);
        }

        @Override
        protected SqlNode resolveAgg(SqlCall call) {
            List<SqlNode> operands = call.getOperandList();
            if (operands.size() == 1
                    && operands.get(0) instanceof SqlIdentifier id
                    && id.names.size() == 2
                    && !id.isStar()) {
                Dataset ds = requireDataset(id.names.get(0));
                Metric dm = ds.findMetric(id.names.get(1));
                if (dm == null) {
                    throw new IllegalArgumentException("Ossie " + label + " calls AGG(" + id + "), but '"
                            + id.names.get(1) + "' is not a metric of dataset '" + ds.getName() + "'");
                }
                datasets.add(ds.getName());
                aggDatasets.add(ds.getName());
                return datasetMetricNode(ds, dm);
            }
            throw new IllegalArgumentException(
                    "Ossie " + label + " calls " + call + "; a model metric may only call AGG(dataset.metric)");
        }

        @Override
        protected SqlNode resolveIdentifier(SqlIdentifier id) {
            if (id.names.size() != 2) {
                throw new IllegalArgumentException(
                        "Ossie " + label + " refers to '" + id + "'; a model metric must name fields as dataset.field");
            }
            Dataset ds = requireDataset(id.names.get(0));
            String fieldName = id.names.get(1);
            if (ds.findField(fieldName) == null) {
                throw new IllegalArgumentException("Ossie " + label + " refers to '" + id + "', but '" + fieldName
                        + "' is not a field of dataset '" + ds.getName() + "' (fields: " + fieldNames(ds)
                        + "); a model metric names dataset fields, not source columns");
            }
            datasets.add(ds.getName());
            return fieldNode(ds, fieldName);
        }
    }

    /**
     * {@code AGG(a.metric)} is inlined and evaluated over the query's joined rows, not over
     * {@code a}'s own rows. When the same model metric also reads a dataset on the many side of
     * a direct relationship with {@code a}, each {@code a} row would be counted once per joined
     * row, so the metric is rejected. Indirect paths and shelf-only datasets are not checked.
     */
    private void rejectFanOut(String label, Set<String> aggDatasets, Set<String> datasets) {
        for (String agg : aggDatasets) {
            for (String other : datasets) {
                if (other.equals(agg)) continue;
                for (Relationship rel : model.getRelationships()) {
                    if (!isManySide(rel, agg, other)) continue;
                    throw new IllegalArgumentException("Ossie " + label + " evaluates AGG over dataset '" + agg
                            + "' and also reads dataset '" + other + "', which is on the many side of relationship '"
                            + rel.getName() + "'; ossie-sql evaluates AGG over the joined rows, so '" + agg
                            + "' would fan out (repeat once per '" + other + "' row)");
                }
            }
        }
    }

    /** Whether {@code many} is the many side of {@code rel} relative to {@code one}. */
    private static boolean isManySide(Relationship rel, String one, String many) {
        String cardinality = rel.getEffectiveCardinality();
        boolean manyToOne = Relationship.MANY_TO_ONE.equals(cardinality)
                && many.equalsIgnoreCase(rel.getFrom())
                && one.equalsIgnoreCase(rel.getTo());
        boolean oneToMany = Relationship.ONE_TO_MANY.equals(cardinality)
                && one.equalsIgnoreCase(rel.getFrom())
                && many.equalsIgnoreCase(rel.getTo());
        return manyToOne || oneToMany;
    }

    // --- parsing and rendering ----------------------------------------------------------------

    /**
     * The one place an expression's text is chosen and parsed: the portable {@code sql} wins, an
     * {@code ANSI_SQL} non-portable entry is the fallback when {@code sql} is absent.
     */
    private static SqlNode parseExpression(Expression expression, String label) {
        String text = expressionText(expression);
        if (text == null) {
            throw new IllegalArgumentException(
                    "Ossie " + label + " has no portable sql and no " + DialectExpression.ANSI_SQL + " expression");
        }
        try {
            return SqlParser.create(text, PARSER_CONFIG).parseExpression();
        } catch (SqlParseException e) {
            throw new IllegalArgumentException(
                    "Ossie " + label + " has an unparseable expression '" + text + "': " + e.getMessage(), e);
        }
    }

    /** Portable {@code sql} when present, else the first {@code ANSI_SQL} entry, else null. */
    static String expressionText(Expression expression) {
        if (expression == null) return null;
        String sql = expression.getSql();
        if (sql != null && !sql.isBlank()) return sql;
        String ansi = expression.findDialect(DialectExpression.ANSI_SQL);
        return ansi == null || ansi.isBlank() ? null : ansi;
    }

    private static String render(SqlNode node) {
        return node.toSqlString(DIALECT).getSql();
    }

    private static SqlIdentifier column(Dataset ds, String column) {
        return new SqlIdentifier(List.of(ds.getName(), column), SqlParserPos.ZERO);
    }

    // --- lookups ------------------------------------------------------------------------------

    private Dataset findDataset(String name) {
        for (Dataset d : model.getDatasets()) {
            if (d != null && d.getName() != null && d.getName().equalsIgnoreCase(name)) return d;
        }
        return null;
    }

    private Dataset requireDataset(String name) {
        Dataset ds = findDataset(name);
        if (ds != null) return ds;
        List<String> names = new ArrayList<>();
        for (Dataset d : model.getDatasets()) names.add(d.getName());
        throw new IllegalArgumentException("Ossie dataset '" + name + "' is not declared in semantic model '"
                + model.getName() + "' (datasets: " + names + ")");
    }

    private static Field requireField(Dataset ds, String fieldName) {
        Field field = ds.findField(fieldName);
        if (field != null) return field;
        throw new IllegalArgumentException("Ossie field '" + fieldName + "' is not declared in dataset '" + ds.getName()
                + "' (fields: " + fieldNames(ds) + ")");
    }

    private static List<String> fieldNames(Dataset ds) {
        List<String> names = new ArrayList<>();
        for (Field f : ds.getFields()) names.add(f.getName());
        return names;
    }

    private static String fieldLabel(Dataset ds, Field field) {
        return "field '" + ds.getName() + "." + field.getName() + "'";
    }
}
