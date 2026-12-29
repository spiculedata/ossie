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
 * One semantic model. In {@code 0.3.0.dev0} documents its properties sit at the document root;
 * legacy documents wrap one or more models in a {@code semantic_model} array.
 */
@JsonInclude(JsonInclude.Include.NON_EMPTY)
@JsonPropertyOrder({
    "name",
    "description",
    "ai_context",
    "datasets",
    "relationships",
    "metrics",
    "nonportable_extensions"
})
public class SemanticModel {
    private String name;
    private String description;

    @JsonProperty("ai_context")
    private AiContext aiContext;

    /**
     * Always emitted, even when empty: upstream requires {@code datasets} on every model, so an
     * empty list is still written rather than omitted.
     */
    @JsonInclude(JsonInclude.Include.ALWAYS)
    private List<Dataset> datasets = new ArrayList<>();

    private List<Relationship> relationships = new ArrayList<>();

    /** Model-scoped metrics. */
    private List<Metric> metrics = new ArrayList<>();

    @JsonProperty("nonportable_extensions")
    private List<CustomExtension> customExtensions = new ArrayList<>();

    public String getName() {
        return name;
    }

    public void setName(String v) {
        this.name = v;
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

    public List<Dataset> getDatasets() {
        return datasets;
    }

    public void setDatasets(List<Dataset> v) {
        this.datasets = v == null ? new ArrayList<>() : v;
    }

    public List<Relationship> getRelationships() {
        return relationships;
    }

    public void setRelationships(List<Relationship> v) {
        this.relationships = v == null ? new ArrayList<>() : v;
    }

    /** Model-scoped metrics. Dataset-scoped metrics live on {@link Dataset#getMetrics()}. */
    public List<Metric> getMetrics() {
        return metrics;
    }

    public void setMetrics(List<Metric> v) {
        this.metrics = v == null ? new ArrayList<>() : v;
    }

    /** The dataset named {@code datasetName}, compared case-insensitively, or null. */
    public Dataset findDataset(String datasetName) {
        if (datasetName == null) return null;
        for (Dataset d : datasets) {
            if (d != null && datasetName.equalsIgnoreCase(d.getName())) return d;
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
