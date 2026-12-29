/*
 *   Copyright 2026 Spicule Ltd
 *   Apache License, Version 2.0.
 */
package bi.saiku.ossie;

import bi.saiku.ossie.model.CustomExtension;
import bi.saiku.ossie.model.DialectExpression;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import java.util.Map;

/**
 * Maps document trees between the shapes of different spec versions.
 *
 * <p>The <em>canonical</em> tree is what the model classes bind to: models in a {@code
 * semantic_model} array (one entry for a {@code 0.3.0.dev0} document), with the current names
 * inside each model ({@code nonportable_extensions} with object {@code data}, {@code expression.sql}
 * and {@code expression.nonportable_dialects}).
 *
 * <p>The migrator only walks the known structure — it never rewrites anything inside an extension
 * {@code data} payload. Everything it changes, drops or cannot represent is reported as an {@link
 * OssieWarning}.
 */
final class OssieShapeMigrator {

    static final String NONPORTABLE_EXTENSIONS = "nonportable_extensions";
    static final String CUSTOM_EXTENSIONS = "custom_extensions";
    static final String NONPORTABLE_DIALECTS = "nonportable_dialects";
    static final String DIALECTS = "dialects";
    static final String SEMANTIC_MODEL = "semantic_model";
    static final String ONTOLOGY = "ontology";
    static final String ONTOLOGY_MAPPINGS = "ontology_mappings";

    /** Model properties that a {@code 0.3.0.dev0} document carries at its root, in schema order. */
    static final List<String> MODEL_KEYS = List.of(
            "name", "description", "ai_context", "datasets", "relationships", "metrics", NONPORTABLE_EXTENSIONS);

    private static final ObjectMapper JSON =
            new ObjectMapper().enable(com.fasterxml.jackson.databind.DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS);
    private static final JsonNodeFactory NODES = JsonNodeFactory.instance;

    /**
     * A migrated tree plus what changed on the way. {@code flatRoot} is true when the input held a
     * single model at its root, so paths into {@code semantic_model/0} of the tree map back to the
     * root of the input.
     */
    record Result(ObjectNode tree, List<OssieWarning> warnings, boolean flatRoot) {}

    private final List<OssieWarning> warnings = new ArrayList<>();
    private final boolean legacyInput;
    /** True when legacy {@code OSSIE_SQL_2026} dialect entries are the portable form (0.2.0.dev0 only). */
    private final boolean promotesOssieSqlEntries;

    private OssieShapeMigrator(boolean legacyInput, boolean promotesOssieSqlEntries) {
        this.legacyInput = legacyInput;
        this.promotesOssieSqlEntries = promotesOssieSqlEntries;
    }

    // ---------------------------------------------------------------- reading: any shape -> canonical

    /** Map a document of any supported shape to the canonical tree. */
    static Result toCanonical(JsonNode input) {
        if (input == null || !input.isObject()) {
            throw new IllegalArgumentException("an Ossie document must be a mapping at its root");
        }
        ObjectNode in = (ObjectNode) input;
        String version = in.hasNonNull("version") ? in.get("version").asText() : null;
        boolean legacyShape = readsAsLegacy(version, in);
        String effective = version != null ? version : assumedVersion(legacyShape);
        OssieShapeMigrator m = new OssieShapeMigrator(legacyShape, OssieVersions.V0_2_0_DEV0.equals(effective));
        ObjectNode tree = m.readRoot(in, version);
        boolean flatRoot =
                !in.hasNonNull(SEMANTIC_MODEL) && tree.path(SEMANTIC_MODEL).size() == 1;
        return new Result(tree, List.copyOf(m.warnings), flatRoot);
    }

    /** Root keys that hold model content; the other model keys only describe a model. */
    private static final List<String> MODEL_CONTENT_KEYS = List.of("datasets", "relationships", "metrics");

    /**
     * The version a document without one is read as: the default legacy version {@code 0.2.0.dev0}
     * (what {@link bi.saiku.ossie.model.OssieDocument} declares by default) for the legacy shape,
     * {@link OssieVersions#CURRENT} otherwise. The migrator and the document use the same one.
     */
    static String assumedVersion(boolean legacyShape) {
        return legacyShape ? OssieVersions.V0_2_0_DEV0 : OssieVersions.CURRENT;
    }

    /**
     * A listed version decides the shape. For a missing version or one this library does not know
     * (read with strict checking off) the document's own content decides, in this order:
     *
     * <ol>
     *   <li>a {@code semantic_model} wrapper: legacy (#11);
     *   <li>root {@code datasets} / {@code relationships} / {@code metrics}: current;
     *   <li>root {@code concepts} (an upstream ontology document): current;
     *   <li>the {@code version} of a model embedded in {@code ontology_mappings}, when it lists one;
     *   <li>an embedded {@code ontology} / {@code ontology_mappings} block: legacy;
     *   <li>otherwise current.
     * </ol>
     *
     * An empty or null legacy block next to a flat model never makes a current-shape document legacy.
     */
    static boolean readsAsLegacy(String version, ObjectNode in) {
        if (version != null && OssieVersions.SUPPORTED.contains(version)) return OssieVersions.isLegacy(version);
        if (in.hasNonNull(SEMANTIC_MODEL)) return true;
        if (MODEL_CONTENT_KEYS.stream().anyMatch(in::has) || in.has("concepts")) return false;
        String embedded = embeddedModelVersion(in);
        if (embedded != null) return OssieVersions.isLegacy(embedded);
        return in.hasNonNull(ONTOLOGY_MAPPINGS) || in.hasNonNull(ONTOLOGY);
    }

    /** The first {@code version} declared by a model inside {@code ontology_mappings}, or null. */
    private static String embeddedModelVersion(ObjectNode in) {
        for (JsonNode mapping : in.path(ONTOLOGY_MAPPINGS)) {
            JsonNode version = mapping.path(SEMANTIC_MODEL).get("version");
            if (version != null && !version.isNull()) return version.asText();
        }
        return null;
    }

    /**
     * True when the document holds its models elsewhere (a {@code semantic_model} wrapper or {@code
     * ontology_mappings}) and the root has no model content (datasets, relationships, metrics). Root
     * {@code name}, {@code description}, {@code ai_context} or extensions then describe the document,
     * not another model: 0.1.0 ignored them, and reading them as an empty first model hides the real
     * one from consumers.
     */
    private static boolean isRootWithoutModelContent(ObjectNode flat, ObjectNode in, ArrayNode models) {
        boolean modelsElsewhere = !models.isEmpty() || in.hasNonNull(ONTOLOGY_MAPPINGS);
        return modelsElsewhere && !flat.isEmpty() && MODEL_CONTENT_KEYS.stream().noneMatch(flat::has);
    }

    private ObjectNode readRoot(ObjectNode in, String version) {
        ObjectNode out = NODES.objectNode();
        if (in.has("version")) out.set("version", in.get("version"));
        ArrayNode models = out.putArray(SEMANTIC_MODEL);

        JsonNode wrapped = in.get(SEMANTIC_MODEL);
        if (wrapped != null && !wrapped.isNull()) {
            if (wrapped.isArray()) {
                if (!legacyInput && version != null) {
                    warn(
                            "LEGACY_WRAPPER",
                            "/" + SEMANTIC_MODEL,
                            "version " + version
                                    + " documents hold one model at the root; read the legacy semantic_model array");
                }
                wrapped.forEach(models::add);
            } else if (wrapped.isObject()) {
                warn("OBJECT_WRAPPER", "/" + SEMANTIC_MODEL, "semantic_model is an object; read it as one model");
                models.add(wrapped);
            } else {
                warn(
                        "INVALID_WRAPPER",
                        "/" + SEMANTIC_MODEL,
                        "semantic_model is neither a list nor a mapping; ignored");
            }
        }

        ObjectNode flat = NODES.objectNode();
        for (String key : List.of(
                "name",
                "description",
                "ai_context",
                "datasets",
                "relationships",
                "metrics",
                NONPORTABLE_EXTENSIONS,
                CUSTOM_EXTENSIONS)) {
            if (in.has(key)) flat.set(key, in.get(key));
        }
        if (isRootWithoutModelContent(flat, in, models)) {
            // Left at the root, where the binder reports each one as an unknown property.
            flat.removeAll();
        }
        if (!flat.isEmpty()) {
            if (!models.isEmpty()) {
                warn(
                        "BOTH_SHAPES",
                        "/",
                        "document has both a semantic_model wrapper and root-level model"
                                + " properties; read the root model as an additional model");
            }
            models.add(flat);
        }

        int flatIndex = flat.isEmpty() ? -1 : models.size() - 1;
        for (int i = 0; i < models.size(); i++) {
            if (!(models.get(i) instanceof ObjectNode model)) {
                warn("INVALID_MODEL", "/" + SEMANTIC_MODEL + "/" + i, "a semantic model is not a mapping; ignored");
                continue;
            }
            readModel(model, i == flatIndex ? "" : "/" + SEMANTIC_MODEL + "/" + i);
        }

        Iterator<Map.Entry<String, JsonNode>> fields = in.fields();
        while (fields.hasNext()) {
            Map.Entry<String, JsonNode> e = fields.next();
            String key = e.getKey();
            if (key.equals("version") || key.equals(SEMANTIC_MODEL) || flat.has(key)) continue;
            if (key.equals(DIALECTS) || key.equals("vendors")) {
                warn(
                        "ROOT_DECLARATION_DROPPED",
                        "/" + key,
                        "root-level " + key + " was never defined by the specification and is dropped (upstream #397)");
                continue;
            }
            if (key.equals(ONTOLOGY_MAPPINGS) && e.getValue().isArray()) {
                ArrayNode mappings = e.getValue().deepCopy();
                for (int i = 0; i < mappings.size(); i++) {
                    JsonNode model = mappings.get(i).get(SEMANTIC_MODEL);
                    if (model instanceof ObjectNode obj) {
                        readModel(obj, "/" + ONTOLOGY_MAPPINGS + "/" + i + "/" + SEMANTIC_MODEL);
                    }
                }
                out.set(key, mappings);
                continue;
            }
            // Unknown keys pass through so the binder reports them as unknown properties.
            out.set(key, e.getValue());
        }
        return out;
    }

    private void readModel(ObjectNode model, String path) {
        readExtensions(model, path);
        forEachObject(model, "datasets", path, (ds, dsPath) -> {
            readExtensions(ds, dsPath);
            checkSourceKind(ds, dsPath);
            forEachObject(ds, "fields", dsPath, (f, fPath) -> {
                readExtensions(f, fPath);
                readExpression(f, fPath);
            });
            forEachObject(ds, "metrics", dsPath, (m, mPath) -> {
                readExtensions(m, mPath);
                readExpression(m, mPath);
            });
        });
        forEachObject(model, "relationships", path, this::readExtensions);
        forEachObject(model, "metrics", path, (m, mPath) -> {
            readExtensions(m, mPath);
            readExpression(m, mPath);
        });
    }

    private void checkSourceKind(ObjectNode ds, String path) {
        if (!(ds.get("source") instanceof ObjectNode source)) return;
        String kind = source.path("kind").asText(null);
        if (!bi.saiku.ossie.model.DatasetSource.KIND_TABLE.equals(kind)) {
            warn(
                    "UNSUPPORTED_SOURCE_KIND",
                    path + "/source",
                    "source kind '" + kind + "' is not supported; consumers must reject this dataset");
        }
    }

    private void readExtensions(ObjectNode owner, String path) {
        JsonNode legacy = owner.remove(CUSTOM_EXTENSIONS);
        JsonNode current = owner.get(NONPORTABLE_EXTENSIONS);
        if (legacy == null && current == null) return;
        warnIfNotList(legacy, path + "/" + CUSTOM_EXTENSIONS);
        warnIfNotList(current, path + "/" + NONPORTABLE_EXTENSIONS);
        ArrayNode merged = NODES.arrayNode();
        if (current != null && current.isArray()) merged.addAll((ArrayNode) current);
        if (legacy != null) {
            if (!legacyInput) {
                warn(
                        "LEGACY_KEY",
                        path + "/" + CUSTOM_EXTENSIONS,
                        "custom_extensions is the legacy name of"
                                + " nonportable_extensions; read as nonportable_extensions");
            }
            if (current != null) {
                warn(
                        "BOTH_EXTENSION_KEYS",
                        path,
                        "both custom_extensions and nonportable_extensions are present;" + " entries of both are kept");
            }
            if (legacy.isArray()) merged.addAll((ArrayNode) legacy);
        }
        for (int i = 0; i < merged.size(); i++) {
            if (!(merged.get(i) instanceof ObjectNode entry)) continue;
            if (entry.remove(CustomExtension.LEGACY_DATA_STRING_PROPERTY) != null) {
                warn(
                        "RESERVED_PROPERTY_DROPPED",
                        path + "/" + NONPORTABLE_EXTENSIONS + "/" + i,
                        CustomExtension.LEGACY_DATA_STRING_PROPERTY + " is internal to this library; dropped");
            }
            JsonNode data = entry.get("data");
            if (data != null && data.isTextual()) {
                readStringData(entry, data.asText(), path + "/" + NONPORTABLE_EXTENSIONS + "/" + i);
            }
        }
        owner.set(NONPORTABLE_EXTENSIONS, merged);
    }

    private void readStringData(ObjectNode entry, String text, String path) {
        entry.put(CustomExtension.LEGACY_DATA_STRING_PROPERTY, text);
        try {
            JsonNode parsed = JSON.readTree(text);
            if (parsed != null && parsed.isObject()) {
                entry.set("data", parsed);
                return;
            }
        } catch (JsonProcessingException ignored) {
            // Kept as text below.
        }
        warn(
                "NON_OBJECT_EXTENSION_DATA",
                path + "/data",
                "extension data is a string that is not a JSON object;" + " kept verbatim as text");
    }

    private void warnIfNotList(JsonNode value, String path) {
        if (value != null && !value.isNull() && !value.isArray()) {
            warn("INVALID_CONTAINER", path, "expected a list, got " + value.getNodeType() + "; dropped");
        }
    }

    private void readExpression(ObjectNode owner, String path) {
        if (!(owner.get("expression") instanceof ObjectNode expr)) return;
        String exprPath = path + "/expression";
        JsonNode legacy = expr.remove(DIALECTS);
        warnIfNotList(legacy, exprPath + "/" + DIALECTS);
        warnIfNotList(expr.get(NONPORTABLE_DIALECTS), exprPath + "/" + NONPORTABLE_DIALECTS);
        boolean fromLegacyKey = legacy != null;
        if (legacy != null) {
            if (!legacyInput) {
                warn(
                        "LEGACY_KEY",
                        exprPath + "/" + DIALECTS,
                        "expression.dialects is the legacy name of"
                                + " nonportable_dialects; read as nonportable_dialects");
            }
            ArrayNode merged = NODES.arrayNode();
            if (expr.get(NONPORTABLE_DIALECTS) instanceof ArrayNode current) {
                merged.addAll(current);
                warn(
                        "BOTH_DIALECT_KEYS",
                        exprPath,
                        "both dialects and nonportable_dialects are present; entries of" + " both are kept");
            }
            if (legacy.isArray()) merged.addAll((ArrayNode) legacy);
            expr.set(NONPORTABLE_DIALECTS, merged);
        }
        boolean promotes = promotesOssieSqlEntries || (!legacyInput && fromLegacyKey);
        if (promotes && expr.get(NONPORTABLE_DIALECTS) instanceof ArrayNode dialects) {
            promoteOssieSqlEntry(expr, dialects, exprPath);
        }
        if (expr.has(NONPORTABLE_DIALECTS) && !(expr.get(NONPORTABLE_DIALECTS) instanceof ArrayNode)) {
            expr.remove(NONPORTABLE_DIALECTS);
        }
        if (expr.get(NONPORTABLE_DIALECTS) instanceof ArrayNode d && d.isEmpty()) expr.remove(NONPORTABLE_DIALECTS);
    }

    /**
     * In a {@code 0.2.0.dev0} document an {@code OSSIE_SQL_2026} dialect entry was the portable
     * form. Copy the first one into {@code sql}, as upstream's migration guidance says (#868). The
     * entry itself stays where it was, so legacy readers of the dialect list see what they saw
     * before and a {@code 0.2.0.dev0} write gives back the same list. When {@code sql} is already
     * there it is authoritative (#617) and a different entry is reported.
     */
    private void promoteOssieSqlEntry(ObjectNode expr, ArrayNode dialects, String path) {
        for (JsonNode entry : dialects) {
            if (!DialectExpression.OSSIE_SQL_2026.equalsIgnoreCase(
                    entry.path("dialect").asText())) continue;
            String text = entry.path("expression").asText(null);
            String sql = expr.hasNonNull("sql") ? expr.get("sql").asText() : null;
            if (sql == null && text != null) {
                expr.put("sql", text);
                warn(
                        "OSSIE_SQL_ENTRY_PROMOTED",
                        path,
                        "legacy OSSIE_SQL_2026 dialect entry copied into sql; the entry is kept");
            } else if (text != null && !text.equals(sql)) {
                warn(
                        "OSSIE_SQL_ENTRY_CONFLICT",
                        path,
                        "OSSIE_SQL_2026 dialect entry differs from sql; sql is the"
                                + " portable form and the entry is kept as an opaque dialect");
            }
        }
        reorderSqlFirst(expr);
    }

    // ---------------------------------------------------------------- writing: canonical -> shape

    /**
     * Map a canonical tree to the shape of {@code targetVersion}. A null target writes the legacy
     * shape without a {@code version} key (what a document with no version always produced).
     *
     * @throws OssieWriteException when the document cannot be represented in the target shape
     */
    static Result fromCanonical(ObjectNode canonical, String targetVersion) {
        return fromCanonical(canonical, targetVersion, targetVersion == null || OssieVersions.isLegacy(targetVersion));
    }

    /** As {@link #fromCanonical(ObjectNode, String)} with the shape chosen by the caller. */
    static Result fromCanonical(ObjectNode canonical, String targetVersion, boolean legacyTarget) {
        OssieShapeMigrator m = new OssieShapeMigrator(legacyTarget, false);
        ObjectNode out =
                legacyTarget ? m.writeLegacy(canonical, targetVersion) : m.writeCurrent(canonical, targetVersion);
        return new Result(out, List.copyOf(m.warnings), !legacyTarget);
    }

    private ObjectNode writeCurrent(ObjectNode canonical, String targetVersion) {
        // Checked first: a document whose only model sits in ontology_mappings would otherwise be
        // reported as having no model.
        if (canonical.path(ONTOLOGY).size() > 0
                || canonical.path(ONTOLOGY_MAPPINGS).size() > 0) {
            throw new OssieWriteException("embedded ontology and ontology_mappings blocks are not part of a "
                    + targetVersion + " core document; upstream moved them to separate ontology and mapping"
                    + " documents, which this library does not write yet");
        }
        JsonNode models = canonical.path(SEMANTIC_MODEL);
        int count = models.isArray() ? models.size() : 0;
        if (count != 1) {
            throw new OssieWriteException("a " + targetVersion + " document holds exactly one semantic model, this one"
                    + " has " + count + "; write one document per model");
        }
        ObjectNode model = (ObjectNode) models.get(0);
        ObjectNode out = NODES.objectNode();
        out.put("version", targetVersion);
        for (String key : MODEL_KEYS) {
            if (model.has(key)) out.set(key, model.get(key));
        }
        writeModel(out, "", false, targetVersion);
        return out;
    }

    private ObjectNode writeLegacy(ObjectNode canonical, String targetVersion) {
        ObjectNode out = canonical.deepCopy();
        if (targetVersion == null) {
            out.remove("version");
        } else {
            out.put("version", targetVersion);
        }
        ObjectNode ordered = NODES.objectNode();
        if (out.has("version")) ordered.set("version", out.get("version"));
        out.fields().forEachRemaining(e -> {
            if (!e.getKey().equals("version")) ordered.set(e.getKey(), e.getValue());
        });
        if (ordered.get(SEMANTIC_MODEL) instanceof ArrayNode models) {
            for (int i = 0; i < models.size(); i++) {
                if (models.get(i) instanceof ObjectNode model) {
                    writeModel(model, "/" + SEMANTIC_MODEL + "/" + i, true, targetVersion);
                }
            }
        }
        if (ordered.get(ONTOLOGY_MAPPINGS) instanceof ArrayNode mappings) {
            for (int i = 0; i < mappings.size(); i++) {
                if (mappings.get(i).get(SEMANTIC_MODEL) instanceof ObjectNode model) {
                    writeModel(model, "/" + ONTOLOGY_MAPPINGS + "/" + i + "/" + SEMANTIC_MODEL, true, targetVersion);
                }
            }
        }
        return ordered;
    }

    private void writeModel(ObjectNode model, String path, boolean legacy, String targetVersion) {
        writeExtensions(model, path, legacy);
        forEachObject(model, "datasets", path, (ds, dsPath) -> {
            writeExtensions(ds, dsPath, legacy);
            if (legacy) writeLegacySource(ds, dsPath);
            forEachObject(ds, "fields", dsPath, (f, fPath) -> {
                writeExtensions(f, fPath, legacy);
                writeExpression(f, fPath, legacy, targetVersion);
                if (legacy) warnNewConstructs(f, fPath, "display_name", "datatype", "extended_metadata");
            });
            if (legacy && ds.path("metrics").size() > 0) {
                warn(
                        "NEW_CONSTRUCT_IN_LEGACY_TARGET",
                        dsPath + "/metrics",
                        "dataset-scoped metrics are a 0.3.0.dev0" + " construct; legacy consumers may ignore them");
            }
            forEachObject(ds, "metrics", dsPath, (m, mPath) -> {
                writeExtensions(m, mPath, legacy);
                writeExpression(m, mPath, legacy, targetVersion);
            });
        });
        forEachObject(model, "relationships", path, (r, rPath) -> {
            writeExtensions(r, rPath, legacy);
            if (legacy) warnNewConstructs(r, rPath, "cardinality");
        });
        forEachObject(model, "metrics", path, (m, mPath) -> {
            writeExtensions(m, mPath, legacy);
            writeExpression(m, mPath, legacy, targetVersion);
            if (legacy) warnNewConstructs(m, mPath, "display_name", "datatype", "extended_metadata");
        });
    }

    private void warnNewConstructs(ObjectNode owner, String path, String... keys) {
        for (String key : keys) {
            if (owner.has(key)) {
                warn(
                        "NEW_CONSTRUCT_IN_LEGACY_TARGET",
                        path + "/" + key,
                        key + " is a 0.3.0.dev0 construct; legacy" + " consumers may ignore it");
            }
        }
    }

    private void writeLegacySource(ObjectNode ds, String path) {
        if (!(ds.get("source") instanceof ObjectNode source)) return;
        JsonNode id = source.get("identifier");
        boolean dotFree = "table".equals(source.path("kind").asText()) && id != null && id.isArray() && !id.isEmpty();
        List<String> parts = new ArrayList<>();
        if (dotFree) {
            for (JsonNode p : id) {
                if (p.asText().contains(".")) dotFree = false;
                parts.add(p.asText());
            }
        }
        if (dotFree) {
            ds.put("source", String.join(".", parts));
        } else {
            warn(
                    "NEW_CONSTRUCT_IN_LEGACY_TARGET",
                    path + "/source",
                    "structured source cannot be written as a"
                            + " dotted string without changing its meaning; kept as an object, which legacy consumers may"
                            + " reject");
        }
    }

    private void writeExtensions(ObjectNode owner, String path, boolean legacy) {
        JsonNode list = owner.remove(NONPORTABLE_EXTENSIONS);
        if (!(list instanceof ArrayNode entries)) return;
        for (int i = 0; i < entries.size(); i++) {
            if (!(entries.get(i) instanceof ObjectNode entry)) continue;
            String entryPath = path + "/" + (legacy ? CUSTOM_EXTENSIONS : NONPORTABLE_EXTENSIONS) + "/" + i;
            JsonNode legacyString = entry.remove(CustomExtension.LEGACY_DATA_STRING_PROPERTY);
            JsonNode data = entry.get("data");
            if (legacy) {
                if (legacyString != null && !legacyString.isNull()) {
                    entry.set("data", legacyString);
                } else if (data != null && !data.isNull() && !data.isTextual()) {
                    entry.put("data", compactJson(data));
                }
            } else if (data != null && !data.isNull() && !data.isObject()) {
                ObjectNode wrapped = NODES.objectNode();
                wrapped.set("legacy_data", data);
                entry.set("data", wrapped);
                warn(
                        "NON_OBJECT_EXTENSION_DATA",
                        entryPath + "/data",
                        "extension data is not a JSON object;"
                                + " written as {legacy_data: <value>} because 0.3.0.dev0 requires an object");
            }
        }
        owner.set(legacy ? CUSTOM_EXTENSIONS : NONPORTABLE_EXTENSIONS, entries);
    }

    private void writeExpression(ObjectNode owner, String path, boolean legacy, String targetVersion) {
        if (!(owner.get("expression") instanceof ObjectNode expr)) return;
        if (!legacy) {
            if (!expr.hasNonNull("sql")) {
                warn(
                        "NO_PORTABLE_SQL",
                        path + "/expression",
                        "expression has no portable sql; consumers that"
                                + " ignore non-portable dialects cannot evaluate it");
            }
            return;
        }
        ArrayNode dialects = expr.get(NONPORTABLE_DIALECTS) instanceof ArrayNode d ? d : NODES.arrayNode();
        expr.remove(NONPORTABLE_DIALECTS);
        JsonNode sql = expr.remove("sql");
        if (sql != null && !sql.isNull()) {
            writeLegacySql(dialects, sql.asText(), path + "/expression", targetVersion);
        }
        if (!dialects.isEmpty()) expr.set(DIALECTS, dialects);
    }

    private void writeLegacySql(ArrayNode dialects, String sql, String path, String targetVersion) {
        if (hasEntry(dialects, DialectExpression.OSSIE_SQL_2026, sql)) return;
        if (OssieVersions.V0_2_0_DEV0.equals(targetVersion)) {
            dialects.insert(0, dialectEntry(DialectExpression.OSSIE_SQL_2026, sql));
            return;
        }
        String version = targetVersion == null ? "(none)" : targetVersion;
        for (JsonNode d : dialects) {
            if (!DialectExpression.ANSI_SQL.equalsIgnoreCase(d.path("dialect").asText())) continue;
            if (sql.equals(d.path("expression").asText())) return;
            dialects.insert(0, dialectEntry(DialectExpression.OSSIE_SQL_2026, sql));
            warn(
                    "PORTABLE_SQL_AS_OSSIE_ENTRY",
                    path,
                    "version " + version + " has no portable sql form and a different ANSI_SQL entry"
                            + " exists; the portable sql is written as an OSSIE_SQL_2026 dialect entry");
            return;
        }
        dialects.insert(0, dialectEntry(DialectExpression.ANSI_SQL, sql));
        warn(
                "PORTABLE_SQL_AS_ANSI",
                path,
                "version " + version + " has no portable sql form; written as an ANSI_SQL dialect entry");
    }

    private static boolean hasEntry(ArrayNode dialects, String dialect, String expression) {
        for (JsonNode d : dialects) {
            if (dialect.equalsIgnoreCase(d.path("dialect").asText())
                    && expression.equals(d.path("expression").asText())) {
                return true;
            }
        }
        return false;
    }

    // ---------------------------------------------------------------- helpers

    private static ObjectNode dialectEntry(String dialect, String expression) {
        ObjectNode e = NODES.objectNode();
        e.put("dialect", dialect);
        e.put("expression", expression);
        return e;
    }

    private static void reorderSqlFirst(ObjectNode expr) {
        if (!expr.has("sql")) return;
        JsonNode sql = expr.remove("sql");
        ObjectNode rest = expr.deepCopy();
        expr.removeAll();
        expr.set("sql", sql);
        expr.setAll(rest);
    }

    private static String compactJson(JsonNode node) {
        try {
            return JSON.writeValueAsString(node);
        } catch (JsonProcessingException e) {
            throw new OssieWriteException("extension data is not serialisable as JSON: " + e.getMessage());
        }
    }

    private interface ObjectVisitor {
        void visit(ObjectNode node, String path);
    }

    private static void forEachObject(ObjectNode owner, String key, String path, ObjectVisitor visitor) {
        if (!(owner.get(key) instanceof ArrayNode items)) return;
        for (int i = 0; i < items.size(); i++) {
            if (items.get(i) instanceof ObjectNode item) visitor.visit(item, path + "/" + key + "/" + i);
        }
    }

    private void warn(String code, String path, String message) {
        warnings.add(new OssieWarning(code, path, message));
    }
}
