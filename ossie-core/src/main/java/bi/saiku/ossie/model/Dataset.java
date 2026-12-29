/*
 *   Copyright 2026 Spicule Ltd
 *   Apache License, Version 2.0.
 */
package bi.saiku.ossie.model;

import com.fasterxml.jackson.annotation.JsonIgnore;
import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;
import com.fasterxml.jackson.annotation.JsonPropertyOrder;
import java.util.ArrayList;
import java.util.List;

/**
 * A logical dataset. Its {@link #getFields()} are its public interface: keys, relationships and
 * model-scoped metrics refer to them. Dataset-scoped {@link #getMetrics()} (since {@code
 * 0.3.0.dev0}) aggregate this dataset alone.
 */
@JsonInclude(JsonInclude.Include.NON_EMPTY)
@JsonPropertyOrder({
    "name",
    "source",
    "primary_key",
    "unique_keys",
    "description",
    "ai_context",
    "fields",
    "metrics",
    "nonportable_extensions"
})
public class Dataset {
    private String name;

    @JsonProperty("source")
    private DatasetSource source;

    /** Field names that uniquely identify a row. */
    @JsonProperty("primary_key")
    private List<String> primaryKey = new ArrayList<>();

    /** Array of arrays: each inner array is one unique-key definition, by field name. */
    @JsonProperty("unique_keys")
    private List<List<String>> uniqueKeys = new ArrayList<>();

    private String description;

    @JsonProperty("ai_context")
    private AiContext aiContext;

    private List<Field> fields = new ArrayList<>();

    /** Dataset-scoped metrics. */
    private List<Metric> metrics = new ArrayList<>();

    @JsonProperty("nonportable_extensions")
    private List<CustomExtension> customExtensions = new ArrayList<>();

    public String getName() {
        return name;
    }

    public void setName(String v) {
        this.name = v;
    }

    /**
     * The source as a single string: a string source verbatim, or a {@code kind: table} identifier
     * joined with {@code .} (lossy when a part contains a dot). Use {@link #getSourceSpec()} for the
     * structured form.
     */
    @JsonIgnore
    public String getSource() {
        return source == null ? null : source.toDisplayString();
    }

    /** Set a string source. */
    @JsonIgnore
    public void setSource(String v) {
        this.source = v == null ? null : DatasetSource.of(v);
    }

    /** The source in either form, or null. */
    @JsonIgnore
    public DatasetSource getSourceSpec() {
        return source;
    }

    @JsonIgnore
    public void setSourceSpec(DatasetSource v) {
        this.source = v;
    }

    public List<String> getPrimaryKey() {
        return primaryKey;
    }

    public void setPrimaryKey(List<String> v) {
        this.primaryKey = v == null ? new ArrayList<>() : v;
    }

    public List<List<String>> getUniqueKeys() {
        return uniqueKeys;
    }

    public void setUniqueKeys(List<List<String>> v) {
        this.uniqueKeys = v == null ? new ArrayList<>() : v;
    }

    public String getDescription() {
        return description;
    }

    public void setDescription(String v) {
        this.description = v;
    }

    public AiContext getAiContext() {
        return aiContext == null || aiContext.isEmpty() ? null : aiContext;
    }

    public void setAiContext(AiContext v) {
        this.aiContext = v;
    }

    public List<Field> getFields() {
        return fields;
    }

    public void setFields(List<Field> v) {
        this.fields = v == null ? new ArrayList<>() : v;
    }

    /** Dataset-scoped metrics, referenced from outside as {@code dataset.metric}. */
    public List<Metric> getMetrics() {
        return metrics;
    }

    public void setMetrics(List<Metric> v) {
        this.metrics = v == null ? new ArrayList<>() : v;
    }

    /** The declared field named {@code fieldName}, compared case-insensitively, or null. */
    public Field findField(String fieldName) {
        if (fieldName == null) return null;
        for (Field f : fields) {
            if (f != null && fieldName.equalsIgnoreCase(f.getName())) return f;
        }
        return null;
    }

    /** The dataset-scoped metric named {@code metricName}, compared case-insensitively, or null. */
    public Metric findMetric(String metricName) {
        if (metricName == null) return null;
        for (Metric m : metrics) {
            if (m != null && metricName.equalsIgnoreCase(m.getName())) return m;
        }
        return null;
    }

    /** Vendor payloads ({@code nonportable_extensions}; {@code custom_extensions} in legacy documents). */
    public List<CustomExtension> getCustomExtensions() {
        return customExtensions;
    }

    public void setCustomExtensions(List<CustomExtension> v) {
        this.customExtensions = v == null ? new ArrayList<>() : v;
    }

    /** Same list as {@link #getCustomExtensions()}, under the current spec's name. */
    @JsonIgnore
    public List<CustomExtension> getNonportableExtensions() {
        return customExtensions;
    }
}
