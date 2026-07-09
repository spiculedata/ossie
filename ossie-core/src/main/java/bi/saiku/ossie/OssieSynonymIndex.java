/*
 *   Copyright 2026 Spicule Ltd
 *   Apache License, Version 2.0.
 */
package bi.saiku.ossie;

import bi.saiku.ossie.model.AiContext;
import bi.saiku.ossie.model.Dataset;
import bi.saiku.ossie.model.Field;
import bi.saiku.ossie.model.Metric;
import bi.saiku.ossie.model.SemanticModel;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;

/**
 * Canonicalises AI-context synonyms to their entity names.
 *
 * <p>The Ossie / OSI spec attaches {@code AIContext.synonyms} to fields, metrics, and datasets so
 * LLM agents can refer to them by natural aliases: "revenue" resolves to the canonical
 * {@code net_revenue} metric; "sales transactions" resolves to the {@code store_sales} dataset.
 * The synonyms are declared once in the YAML but the lookup logic ("case-insensitive walk of every
 * dataset's fields, collect their AI-context synonyms") is otherwise identical across consumers.
 *
 * <p>Each index maps <em>lowercased synonym</em> to the corresponding entity's canonical name.
 * Lookups against the returned map should also lowercase the key ({@link Locale#ROOT}). Callers
 * are typically:
 *
 * <ul>
 *   <li>Query validators that accept either canonical names or synonyms
 *   <li>Natural-language layers ({@code /ask}) that need to resolve the LLM's word choice
 *   <li>MCP tool implementations exposing the same canonicalisation to agent clients
 * </ul>
 *
 * <p>Insertion order in the returned map is preserved (dataset → field → metric traversal order in
 * the source model), which helps a UI display "revenue → net_revenue (from Sales.net_revenue)"
 * predictably.
 *
 * <p>Ambiguous synonyms are resolved with a <em>first-declared-wins</em> policy — if two fields
 * declare {@code "id"} as a synonym, the first one encountered stays in the map and later
 * declarations are silently dropped. That matches the pragmatic behaviour most consumers want:
 * make the synonym resolvable to <em>something</em> rather than throw at build time. Consumers
 * that need strict ambiguity detection should walk the source model themselves.
 */
public final class OssieSynonymIndex {

    private OssieSynonymIndex() {}

    /**
     * Field-name synonym index. Keys are lowercased synonyms; values are the canonical
     * {@code "<datasetName>.<fieldName>"} handle. Returns an empty map if the model declares no
     * synonyms on any field.
     */
    public static Map<String, String> buildFieldIndex(SemanticModel model) {
        Map<String, String> out = new LinkedHashMap<>();
        if (model == null) return out;
        for (Dataset ds : model.getDatasets()) {
            for (Field f : ds.getFields()) {
                for (String syn : synonymsOf(f.getAiContext())) {
                    out.putIfAbsent(syn.toLowerCase(Locale.ROOT), ds.getName() + "." + f.getName());
                }
            }
        }
        return out;
    }

    /**
     * Metric-name synonym index. Keys are lowercased synonyms; values are the canonical metric
     * name. Metrics are model-scoped in the OSI spec so no dataset qualifier is needed.
     */
    public static Map<String, String> buildMetricIndex(SemanticModel model) {
        Map<String, String> out = new LinkedHashMap<>();
        if (model == null) return out;
        for (Metric m : model.getMetrics()) {
            for (String syn : synonymsOf(m.getAiContext())) {
                out.putIfAbsent(syn.toLowerCase(Locale.ROOT), m.getName());
            }
        }
        return out;
    }

    /** Dataset-name synonym index. Keys are lowercased synonyms; values are the canonical dataset name. */
    public static Map<String, String> buildDatasetIndex(SemanticModel model) {
        Map<String, String> out = new LinkedHashMap<>();
        if (model == null) return out;
        for (Dataset ds : model.getDatasets()) {
            for (String syn : synonymsOf(ds.getAiContext())) {
                out.putIfAbsent(syn.toLowerCase(Locale.ROOT), ds.getName());
            }
        }
        return out;
    }

    /**
     * Resolves a caller-supplied name against a synonym index. Returns the canonical name (from
     * the map) or the input unchanged if no synonym matches. Case-insensitive.
     *
     * <p>Reads best as a validator escape hatch:
     *
     * <pre>{@code
     * Map<String, String> aliases = OssieSynonymIndex.buildMetricIndex(model);
     * String resolved = OssieSynonymIndex.resolve(request.getMetric(), aliases);
     * // proceed with `resolved` — validation now sees the canonical name
     * }</pre>
     */
    public static String resolve(String maybeSynonym, Map<String, String> index) {
        if (maybeSynonym == null || index == null || index.isEmpty()) return maybeSynonym;
        String canonical = index.get(maybeSynonym.toLowerCase(Locale.ROOT));
        return canonical == null ? maybeSynonym : canonical;
    }

    private static Iterable<String> synonymsOf(AiContext ctx) {
        if (ctx == null || ctx.getSynonyms() == null || ctx.getSynonyms().isEmpty()) {
            return java.util.List.of();
        }
        return ctx.getSynonyms();
    }
}
