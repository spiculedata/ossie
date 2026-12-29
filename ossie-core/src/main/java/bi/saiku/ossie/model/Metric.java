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
 * A metric. The same class serves both scopes: model-scoped metrics ({@link
 * SemanticModel#getMetrics()}) refer to fields as {@code dataset.field} and may evaluate a
 * dataset-scoped metric with {@code AGG(dataset.metric)}; dataset-scoped metrics ({@link
 * Dataset#getMetrics()}) refer to their own dataset's fields unqualified and to its source columns
 * as {@code source.column}.
 */
@JsonInclude(JsonInclude.Include.NON_EMPTY)
@JsonPropertyOrder({
    "name",
    "expression",
    "display_name",
    "description",
    "datatype",
    "ai_context",
    "extended_metadata",
    "nonportable_extensions"
})
public class Metric {
    private String name;
    private Expression expression;

    @JsonProperty("display_name")
    private String displayName;

    private String description;

    /** Logical data type, one of {@link DataTypes#ALL} (kept as a string for forward compatibility). */
    private String datatype;

    @JsonProperty("ai_context")
    private AiContext aiContext;

    @JsonProperty("extended_metadata")
    private MetricExtendedMetadata extendedMetadata;

    @JsonProperty("nonportable_extensions")
    private List<CustomExtension> customExtensions = new ArrayList<>();

    public String getName() {
        return name;
    }

    public void setName(String v) {
        this.name = v;
    }

    public Expression getExpression() {
        return expression;
    }

    public void setExpression(Expression v) {
        this.expression = v;
    }

    public String getDisplayName() {
        return displayName;
    }

    public void setDisplayName(String v) {
        this.displayName = v;
    }

    public String getDescription() {
        return description;
    }

    public void setDescription(String v) {
        this.description = v;
    }

    public String getDatatype() {
        return datatype;
    }

    public void setDatatype(String v) {
        this.datatype = v;
    }

    public AiContext getAiContext() {
        return aiContext == null || aiContext.isEmpty() ? null : aiContext;
    }

    public void setAiContext(AiContext v) {
        this.aiContext = v;
    }

    public MetricExtendedMetadata getExtendedMetadata() {
        return extendedMetadata == null || extendedMetadata.isEmpty() ? null : extendedMetadata;
    }

    public void setExtendedMetadata(MetricExtendedMetadata v) {
        this.extendedMetadata = v;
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
