/*
 *   Copyright 2026 Spicule Ltd
 *   Apache License, Version 2.0.
 */
package bi.saiku.ossie;

import bi.saiku.ossie.model.Dataset;
import bi.saiku.ossie.model.Field;
import bi.saiku.ossie.model.Metric;
import bi.saiku.ossie.model.Relationship;
import bi.saiku.ossie.model.SemanticModel;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Name and reference rules for one semantic model: those of the core spec, plus one restriction of
 * this engine.
 *
 * <p>From the spec:
 *
 * <ul>
 *   <li>A dataset's fields and dataset-scoped metrics share one namespace, so no field and metric
 *       of one dataset have the same name (spec.md "Fields"; "Metric Scoping" rule 4). Field,
 *       dataset-metric, model-metric and relationship names are unique identifiers.
 *   <li>A relationship's {@code from} and {@code to} name declared datasets.
 *   <li>A key ({@code primary_key}, each {@code unique_keys} entry) names each field once, entries
 *       compared ignoring case (spec.md "Unique Keys Examples").
 *   <li>With field-name resolution ({@code 0.3.0.dev0}, spec.md "Name Resolution"), keys and
 *       relationship columns name fields of their dataset. Legacy versions left this unspecified
 *       and commonly name source columns there, so it is not checked for them.
 * </ul>
 *
 * <p>This engine's restriction: it resolves field, metric and dataset names ignoring case ({@link
 * Dataset#findField}, {@link Dataset#findMetric}, {@link SemanticModel#findDataset} use {@link
 * String#equalsIgnoreCase}), so two names that differ only in case would make one of them
 * unreachable and silently resolve to the other. Such names are rejected too, although the spec
 * itself only requires unique names. Relationship names are labels the engine never resolves, so
 * they are compared as written. Names are folded with {@link #fold}, which agrees with {@link
 * String#equalsIgnoreCase}.
 *
 * <p>Model objects are only read.
 */
final class OssieNameChecks {

    /** One broken rule: where it is (a JSON pointer) and what is wrong. */
    record Problem(String path, String message) {}

    private final SemanticModel model;
    private final String pointer;
    private final boolean fieldReferences;
    private final List<Problem> problems = new ArrayList<>();

    private OssieNameChecks(SemanticModel model, String pointer, boolean fieldReferences) {
        this.model = model;
        this.pointer = pointer;
        this.fieldReferences = fieldReferences;
    }

    /**
     * @param pointer JSON pointer of the model in the document ({@code ""} for a root model)
     * @param fieldReferences whether keys and relationship columns must name fields
     */
    static List<Problem> find(SemanticModel model, String pointer, boolean fieldReferences) {
        OssieNameChecks checks = new OssieNameChecks(model, pointer, fieldReferences);
        checks.checkDatasets();
        checks.checkRelationships();
        checks.checkModelMetrics();
        return List.copyOf(checks.problems);
    }

    // --- datasets -----------------------------------------------------------------------------

    private void checkDatasets() {
        List<Dataset> datasets = model.getDatasets();
        for (int i = 0; i < datasets.size(); i++) {
            Dataset ds = datasets.get(i);
            if (ds == null) continue;
            String at = pointer + "/datasets/" + i;
            checkDatasetNamespace(ds, at);
            checkKey(ds, ds.getPrimaryKey(), "primary_key", at + "/primary_key");
            List<List<String>> uniqueKeys = ds.getUniqueKeys();
            for (int k = 0; k < uniqueKeys.size(); k++) {
                checkKey(ds, uniqueKeys.get(k), "unique_keys", at + "/unique_keys/" + k);
            }
        }
    }

    /** Fields and dataset metrics: one namespace; names compared as the engine resolves them. */
    private void checkDatasetNamespace(Dataset ds, String at) {
        String where = "dataset " + quote(ds.getName());
        Map<String, String> fields = new HashMap<>();
        for (Field f : ds.getFields()) {
            String name = f == null ? null : f.getName();
            if (name == null) continue;
            String previous = fields.putIfAbsent(fold(name), name);
            if (previous != null) add(at, where + " declares fields " + duplicate(previous, name, "field"));
        }
        Map<String, String> metrics = new HashMap<>();
        for (Metric m : ds.getMetrics()) {
            String name = m == null ? null : m.getName();
            if (name == null) continue;
            String previous = metrics.putIfAbsent(fold(name), name);
            String field = fields.get(fold(name));
            if (previous != null) {
                add(at, where + " declares metrics " + duplicate(previous, name, "metric"));
            } else if (field != null) {
                add(
                        at,
                        where + " declares field '" + field + "' and metric '" + name + "'; a dataset's fields and"
                                + " metrics share one namespace (spec: Metric Scoping rule 4)"
                                + (field.equals(name) ? "" : ", and this engine resolves names ignoring case"));
            }
        }
    }

    /**
     * {@code 'a' and 'b'} plus why they clash: equal names break the spec's uniqueness, names that
     * differ only in case break this engine's restriction.
     */
    private static String duplicate(String previous, String name, String kind) {
        String names = "'" + previous + "' and '" + name + "'";
        if (previous.equals(name)) return names + "; " + kind + " names must be unique";
        return names + "; this engine resolves names ignoring case, so " + kind
                + " names must differ by more than case";
    }

    /** A key names each field once, and (with field resolution) only declared fields. */
    private void checkKey(Dataset ds, List<String> key, String kind, String at) {
        if (key == null || key.isEmpty()) return;
        String where = kind + " of dataset " + quote(ds.getName());
        Set<String> seen = new HashSet<>();
        for (String name : key) {
            if (name == null) continue;
            if (!seen.add(fold(name))) {
                add(
                        at,
                        where + " " + key + " names field '" + name + "' more than once (names compare ignoring"
                                + " case); a key names each field once");
            }
            if (fieldReferences && ds.findField(name) == null) {
                add(
                        at,
                        where + " names '" + name + "', which is not a field of the dataset (fields: " + fieldNames(ds)
                                + "); keys name dataset fields, not source columns");
            }
        }
    }

    // --- relationships ------------------------------------------------------------------------

    private void checkRelationships() {
        List<Relationship> relationships = model.getRelationships();
        Set<String> names = new HashSet<>();
        for (int i = 0; i < relationships.size(); i++) {
            Relationship rel = relationships.get(i);
            if (rel == null) continue;
            String at = pointer + "/relationships/" + i;
            if (rel.getName() != null && !names.add(rel.getName())) {
                add(
                        at,
                        "semantic model " + quote(model.getName()) + " declares two relationships named '"
                                + rel.getName() + "'; relationship names must be unique");
            }
            checkRelationshipSide(rel, "from", rel.getFrom(), rel.getFromColumns(), at);
            checkRelationshipSide(rel, "to", rel.getTo(), rel.getToColumns(), at);
        }
    }

    private void checkRelationshipSide(
            Relationship rel, String side, String datasetName, List<String> columns, String at) {
        if (datasetName == null) return;
        String where = "relationship " + quote(rel.getName());
        Dataset ds = model.findDataset(datasetName);
        if (ds == null) {
            add(
                    at,
                    where + " has " + side + " dataset '" + datasetName + "', which is not declared in semantic model "
                            + quote(model.getName()) + " (datasets: " + datasetNames() + ")");
            return;
        }
        if (!fieldReferences || columns == null) return;
        for (String column : columns) {
            if (column != null && ds.findField(column) == null) {
                add(
                        at,
                        where + " " + side + "_columns names '" + column + "', which is not a field of dataset "
                                + quote(ds.getName()) + " (fields: " + fieldNames(ds)
                                + "); relationship columns name dataset fields, not source columns");
            }
        }
    }

    // --- model metrics ------------------------------------------------------------------------

    private void checkModelMetrics() {
        List<Metric> metrics = model.getMetrics();
        Map<String, String> seen = new HashMap<>();
        for (int i = 0; i < metrics.size(); i++) {
            String name = metrics.get(i) == null ? null : metrics.get(i).getName();
            if (name == null) continue;
            String previous = seen.putIfAbsent(fold(name), name);
            if (previous != null) {
                add(
                        pointer + "/metrics/" + i,
                        "semantic model " + quote(model.getName()) + " declares model metrics "
                                + duplicate(previous, name, "metric"));
            }
        }
    }

    // --- helpers ------------------------------------------------------------------------------

    private void add(String path, String message) {
        problems.add(new Problem(path, message));
    }

    private List<String> datasetNames() {
        List<String> names = new ArrayList<>();
        for (Dataset d : model.getDatasets()) if (d != null) names.add(d.getName());
        return names;
    }

    private static List<String> fieldNames(Dataset ds) {
        List<String> names = new ArrayList<>();
        for (Field f : ds.getFields()) if (f != null) names.add(f.getName());
        return names;
    }

    /**
     * {@code name} folded so that two names fold equal exactly when {@link String#equalsIgnoreCase}
     * matches them, as the engine's lookups do (it compares each char upper- then lower-cased).
     */
    static String fold(String name) {
        StringBuilder folded = new StringBuilder(name.length());
        for (int i = 0; i < name.length(); i++) {
            folded.append(Character.toLowerCase(Character.toUpperCase(name.charAt(i))));
        }
        return folded.toString();
    }

    private static String quote(String name) {
        return name == null ? "(unnamed)" : "'" + name + "'";
    }
}
