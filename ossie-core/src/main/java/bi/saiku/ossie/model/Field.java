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
 * A dataset field: a row-level attribute defined by an expression over the dataset's source
 * columns. Keys, relationships and metrics refer to fields by {@link #getName()}; {@link
 * #getDisplayName()} is presentation only.
 */
@JsonInclude(JsonInclude.Include.NON_EMPTY)
@JsonPropertyOrder({
    "name",
    "expression",
    "dimension",
    "label",
    "display_name",
    "description",
    "datatype",
    "ai_context",
    "extended_metadata",
    "nonportable_extensions"
})
public class Field {
    private String name;
    private Expression expression;
    private DimensionMeta dimension;
    private String label;

    @JsonProperty("display_name")
    private String displayName;

    private String description;

    /** Logical data type, one of {@link DataTypes#ALL} (kept as a string for forward compatibility). */
    private String datatype;

    @JsonProperty("ai_context")
    private AiContext aiContext;

    @JsonProperty("extended_metadata")
    private FieldExtendedMetadata extendedMetadata;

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

    public DimensionMeta getDimension() {
        return dimension;
    }

    public void setDimension(DimensionMeta v) {
        this.dimension = v;
    }

    public String getLabel() {
        return label;
    }

    public void setLabel(String v) {
        this.label = v;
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

    public FieldExtendedMetadata getExtendedMetadata() {
        return extendedMetadata == null || extendedMetadata.isEmpty() ? null : extendedMetadata;
    }

    public void setExtendedMetadata(FieldExtendedMetadata v) {
        this.extendedMetadata = v;
    }

    /**
     * Effective time-dimension role: an explicit {@code dimension.is_time} wins, otherwise true for
     * the temporal data types {@code Date}, {@code Time}, {@code DateTime} and {@code DateTimeTz}.
     */
    @JsonIgnore
    public boolean isTimeDimension() {
        if (dimension != null && dimension.getIsTime() != null) return dimension.getIsTime();
        return DataTypes.isTemporal(datatype);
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
