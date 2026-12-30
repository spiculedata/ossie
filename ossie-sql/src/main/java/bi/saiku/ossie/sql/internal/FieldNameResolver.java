/*
 *   Copyright 2026 Spicule Ltd
 *   Apache License, Version 2.0.
 */
package bi.saiku.ossie.sql.internal;

import bi.saiku.ossie.model.Dataset;
import bi.saiku.ossie.model.Expression;
import bi.saiku.ossie.model.Field;
import bi.saiku.ossie.model.Metric;
import bi.saiku.ossie.model.SemanticModel;
import bi.saiku.ossie.sql.OssieSql2026Rewriter.TargetEngine;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Set;
import java.util.regex.Pattern;
import org.apache.calcite.avatica.util.Casing;
import org.apache.calcite.avatica.util.Quoting;
import org.apache.calcite.sql.SqlCall;
import org.apache.calcite.sql.SqlIdentifier;
import org.apache.calcite.sql.SqlNode;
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
 *
 * <p>Every {@code 0.3.0.dev0} expression is OSSIE_SQL_2026, so each resolved tree is rewritten for
 * the target engine ({@link Sql2026Shuttle}: true division, half-away ROUND, NULL-propagating
 * GREATEST/LEAST, ISO day of week, DATEDIFF boundaries) just before it is unparsed.
 */
final class FieldNameResolver implements ShelfExpressions {

    private static final String SOURCE = "source";
    private static final SqlParser.Config PARSER_CONFIG = SqlParser.config()
            .withQuoting(Quoting.DOUBLE_QUOTE)
            .withUnquotedCasing(Casing.UNCHANGED)
            .withQuotedCasing(Casing.UNCHANGED)
            .withConformance(SqlConformanceEnum.LENIENT);

    private final SemanticModel model;
    private final JoinGraph joinGraph;
    private final DirectedPaths directedPaths;
    private final TargetEngine engine;

    /** Resolver for an unknown warehouse; expressions get engine-neutral OSSIE_SQL_2026 rewrites. */
    FieldNameResolver(SemanticModel model) {
        this(model, TargetEngine.OTHER);
    }

    /** @param engine warehouse the resolved OSSIE_SQL_2026 expressions are rewritten for */
    FieldNameResolver(SemanticModel model, TargetEngine engine) {
        this.model = Objects.requireNonNull(model, "model");
        this.joinGraph = new JoinGraph(model);
        this.directedPaths = new DirectedPaths(model);
        this.engine = engine == null ? TargetEngine.OTHER : engine;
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
        Metric modelMetric = findModelMetric(metricName);
        if (modelMetric != null) return modelMetric(modelMetric);
        Dataset ds = datasetOfMetric(metricName);
        Metric dm = ds.findMetric(metricName.substring(metricName.indexOf('.') + 1));
        List<String> home = List.of(ds.getName());
        return new ResolvedSql(render(datasetMetricNode(ds, dm)), home, home);
    }

    /**
     * Split a metric selected by name into its wide-table components ({@code
     * wide_table_semantics.md}, Section 5.2): a dataset metric is one component of its dataset; in a
     * model metric each aggregate call and each {@code AGG(dataset.metric)} is one, whose home is the
     * one dataset its arguments read.
     *
     * @throws bi.saiku.ossie.sql.OssieQueryException with {@code E_UNAGGREGATED_FINER_GRAIN_REFERENCE},
     *     {@code E_DEFERRED_WINDOWED_METRIC} or {@code E_AMBIGUOUS_MEASURE_GRAIN} for a model metric
     *     the specification rejects
     * @throws IllegalArgumentException when the metric is not found or does not resolve
     */
    MetricComponents components(String metricName) {
        Metric modelMetric = findModelMetric(metricName);
        if (modelMetric != null) return MetricSplitter.split(this, modelMetric);
        Dataset ds = datasetOfMetric(metricName);
        Metric dm = ds.findMetric(metricName.substring(metricName.indexOf('.') + 1));
        MetricComponents.Component only = new MetricComponents.Component(ds.getName(), datasetMetricNode(ds, dm));
        return new MetricComponents(metricName, MetricComponents.placeholder(0), List.of(only));
    }

    private Metric findModelMetric(String metricName) {
        for (Metric m : model.getMetrics()) {
            if (m != null && metricName.equals(m.getName())) return m;
        }
        return null;
    }

    /** The dataset of a {@code dataset.metric} reference that names a declared dataset metric. */
    private Dataset datasetOfMetric(String metricName) {
        int dot = metricName.indexOf('.');
        if (dot > 0) {
            Dataset ds = findDataset(metricName.substring(0, dot));
            if (ds != null && ds.findMetric(metricName.substring(dot + 1)) != null) return ds;
        }
        throw new IllegalArgumentException("Ossie metric '" + metricName + "' not found in semantic model '"
                + model.getName() + "' (select a model metric by name, a dataset metric as dataset.metric)");
    }

    /**
     * Resolve part of a model metric's expression ({@code dataset.field} references, {@code
     * AGG(dataset.metric)} calls), reporting the datasets it reads.
     */
    ResolvedNode resolveInModelMetric(SqlNode node, String label) {
        ModelMetricShuttle shuttle = new ModelMetricShuttle(label);
        SqlNode resolved = node.accept(shuttle);
        return new ResolvedNode(resolved, List.copyOf(shuttle.datasets));
    }

    /** A resolved expression and the datasets it reads (model spelling). */
    record ResolvedNode(SqlNode node, List<String> datasets) {}

    /** Parse a model metric's portable expression. */
    SqlNode parseModelMetric(Metric metric, String label) {
        return parseExpression(metric.getExpression(), label);
    }

    /** Render a resolved expression for the target engine (OSSIE_SQL_2026 rewrites applied). */
    String renderNode(SqlNode node) {
        return render(node);
    }

    /** The model's relationship graph with directed steps, for the wide-table lowering. */
    DirectedPaths directedPaths() {
        return directedPaths;
    }

    /**
     * Resolve a model-scoped metric. Its datasets are returned as a join plan (see {@link
     * JoinGraph#joinPlan}), intermediate datasets included.
     *
     * @throws bi.saiku.ossie.sql.OssieJoinPathException when its datasets are not connected
     * @throws IllegalArgumentException when it doesn't resolve or an {@code AGG} would fan out
     */
    ResolvedSql modelMetric(Metric metric) {
        String label = "model metric '" + metric.getName() + "'";
        ModelMetricShuttle shuttle = new ModelMetricShuttle(label);
        SqlNode resolved = parseExpression(metric.getExpression(), label).accept(shuttle);
        List<String> plan = joinGraph.joinPlan(label, shuttle.datasets);
        joinGraph.rejectFanOut(label, shuttle.aggDatasets, plan);
        return new ResolvedSql(render(resolved), plan, List.copyOf(shuttle.aggDatasets));
    }

    /**
     * The source columns of {@code datasetName}'s primary key, or an empty list when it declares
     * none or a key field is not a bare source column.
     */
    List<String> primaryKeyColumns(String datasetName) {
        Dataset ds = requireDataset(datasetName);
        List<String> key = ds.getPrimaryKey();
        if (key == null || key.isEmpty()) return List.of();
        List<String> columns = new ArrayList<>();
        for (String name : key) {
            Field field = ds.findField(name);
            if (field == null) return List.of();
            if (isAbsent(field.getExpression())) {
                columns.add(field.getName());
                continue;
            }
            SqlNode node = parseExpression(field.getExpression(), fieldLabel(ds, field));
            if (!(node instanceof SqlIdentifier id) || id.names.size() != 1 || id.isStar()) return List.of();
            columns.add(id.names.get(0));
        }
        return List.copyOf(columns);
    }

    /** Whether the model declares a dataset named {@code name} (case-insensitive). */
    boolean hasDataset(String name) {
        return name != null && findDataset(name) != null;
    }

    /** Whether dataset {@code datasetName} declares field {@code fieldName}. */
    boolean hasField(String datasetName, String fieldName) {
        Dataset ds = datasetName == null ? null : findDataset(datasetName);
        return ds != null && fieldName != null && ds.findField(fieldName) != null;
    }

    /** Whether dataset {@code datasetName} declares metric {@code metricName}. */
    boolean hasDatasetMetric(String datasetName, String metricName) {
        Dataset ds = datasetName == null ? null : findDataset(datasetName);
        return ds != null && metricName != null && ds.findMetric(metricName) != null;
    }

    /** Whether {@code metricName} selects a metric: a model metric, or a dataset one as {@code dataset.metric}. */
    boolean hasMetric(String metricName) {
        if (metricName == null) return false;
        if (findModelMetric(metricName) != null) return true;
        int dot = metricName.indexOf('.');
        return dot > 0 && hasDatasetMetric(metricName.substring(0, dot), metricName.substring(dot + 1));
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
        if (isAbsent(field.getExpression())) return field.getName();
        SqlNode node = parseExpression(field.getExpression(), fieldLabel(ds, field));
        if (node instanceof SqlIdentifier id && id.names.size() == 1 && !id.isStar()) {
            return id.names.get(0);
        }
        throw new IllegalArgumentException("Ossie key field '" + ds.getName() + "." + field.getName()
                + "' is a computed expression (" + field.getExpression().getSql()
                + "); relationship keys must be fields whose expression is a single source column");
    }

    // --- fields -------------------------------------------------------------------------------

    private SqlNode fieldNode(Dataset ds, String fieldName) {
        Field field = requireField(ds, fieldName);
        if (isAbsent(field.getExpression())) return column(ds, field.getName());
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

    // --- parsing and rendering ----------------------------------------------------------------

    /**
     * The one place an expression's text is chosen and parsed. Only the portable {@code sql} is
     * resolved: upstream treats {@code nonportable_dialects} entries as opaque, so an expression
     * without {@code sql} is an error. Every resolved expression passes through here and {@link
     * #render}.
     */
    private static SqlNode parseExpression(Expression expression, String label) {
        String text = expression == null ? null : expression.getSql();
        if (text == null || text.isBlank()) {
            throw new IllegalArgumentException("Ossie " + label
                    + " has no portable sql; nonportable dialect entries are opaque, so ossie-sql cannot resolve it");
        }
        return parse(text, label);
    }

    /**
     * Parse OSSIE_SQL_2026 text with the resolver's lexical rules (identifier case kept). The bare
     * {@code DATEDIFF} part word is quoted first, as Calcite's parser rejects keywords there.
     */
    static SqlNode parse(String text, String label) {
        String name = text.strip();
        if (NAME.matcher(name).matches() && !VALUE_WORDS.contains(name.toUpperCase(Locale.ROOT))) {
            return new SqlIdentifier(name, SqlParserPos.ZERO);
        }
        String sql = Sql2026Text.quoteDateDiffPart(text);
        try {
            return SqlParser.create(sql, PARSER_CONFIG).parseExpression();
        } catch (SqlParseException e) {
            String message = String.valueOf(e.getMessage()).split("\\R")[0].replaceAll("\\s*Was expecting.*", "");
            throw new IllegalArgumentException(
                    "Ossie " + label + " has an unparseable expression '" + text + "': " + message
                            + " A column whose name is a SQL keyword, such as date or order, must be in double quotes"
                            + " here.",
                    e);
        }
    }

    /** One unquoted name. */
    private static final Pattern NAME = Pattern.compile("[A-Za-z_][A-Za-z0-9_$]*");

    /** Words that are a value on their own; any other single word is a column, a SQL keyword or not. */
    private static final Set<String> VALUE_WORDS = Set.of(
            "NULL",
            "TRUE",
            "FALSE",
            "UNKNOWN",
            "CURRENT_DATE",
            "CURRENT_TIME",
            "CURRENT_TIMESTAMP",
            "LOCALTIME",
            "LOCALTIMESTAMP",
            "CURRENT_USER",
            "SESSION_USER",
            "SYSTEM_USER",
            "CURRENT_CATALOG",
            "CURRENT_SCHEMA",
            "CURRENT_ROLE",
            "CURRENT_PATH",
            "PI");

    /**
     * Whether a field declares no expression at all (no {@code sql}, no non-portable entries); such
     * a field reads the source column its name names.
     */
    private static boolean isAbsent(Expression expression) {
        if (expression == null) return true;
        String sql = expression.getSql();
        return (sql == null || sql.isBlank())
                && expression.getNonportableDialects().isEmpty();
    }

    private String render(SqlNode node) {
        return renderPortable(node, engine);
    }

    /** A resolved OSSIE_SQL_2026 tree rewritten for {@code engine} and unparsed on one line. */
    static String renderPortable(SqlNode node, TargetEngine engine) {
        return Sql2026Text.unparse(node.accept(new Sql2026Shuttle(engine)));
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
