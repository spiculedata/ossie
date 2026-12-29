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
import java.util.Set;

/**
 * An equality join between two datasets. In {@code 0.3.0.dev0} documents, {@code from_columns} and
 * {@code to_columns} name <em>fields</em> of the {@code from} and {@code to} datasets, not source
 * columns (upstream #486). {@link #getCardinality()} says which side is "many"; when absent it is
 * {@link #MANY_TO_ONE}.
 */
@JsonInclude(JsonInclude.Include.NON_EMPTY)
@JsonPropertyOrder({
    "name",
    "from",
    "to",
    "from_columns",
    "to_columns",
    "cardinality",
    "ai_context",
    "nonportable_extensions"
})
public class Relationship {
    public static final String MANY_TO_ONE = "ManyToOne";
    public static final String ONE_TO_MANY = "OneToMany";
    public static final String ONE_TO_ONE = "OneToOne";
    public static final Set<String> CARDINALITIES = Set.of(MANY_TO_ONE, ONE_TO_MANY, ONE_TO_ONE);

    private String name;

    /** The dataset whose fields are listed in {@code from_columns}. */
    private String from;

    /** The dataset whose fields are listed in {@code to_columns}. */
    private String to;

    @JsonProperty("from_columns")
    private List<String> fromColumns = new ArrayList<>();

    @JsonProperty("to_columns")
    private List<String> toColumns = new ArrayList<>();

    /** Declared cardinality, or null when absent (which means {@link #MANY_TO_ONE}). */
    private String cardinality;

    @JsonProperty("ai_context")
    private AiContext aiContext;

    @JsonProperty("nonportable_extensions")
    private List<CustomExtension> customExtensions = new ArrayList<>();

    public String getName() {
        return name;
    }

    public void setName(String v) {
        this.name = v;
    }

    public String getFrom() {
        return from;
    }

    public void setFrom(String v) {
        this.from = v;
    }

    public String getTo() {
        return to;
    }

    public void setTo(String v) {
        this.to = v;
    }

    public List<String> getFromColumns() {
        return fromColumns;
    }

    public void setFromColumns(List<String> v) {
        this.fromColumns = v == null ? new ArrayList<>() : v;
    }

    public List<String> getToColumns() {
        return toColumns;
    }

    public void setToColumns(List<String> v) {
        this.toColumns = v == null ? new ArrayList<>() : v;
    }

    /** The declared cardinality, or null when the document leaves it out. */
    public String getCardinality() {
        return cardinality;
    }

    public void setCardinality(String v) {
        this.cardinality = v;
    }

    /** The cardinality with upstream's default applied: {@link #MANY_TO_ONE} when absent. */
    @JsonIgnore
    public String getEffectiveCardinality() {
        return cardinality == null ? MANY_TO_ONE : cardinality;
    }

    public AiContext getAiContext() {
        return aiContext == null || aiContext.isEmpty() ? null : aiContext;
    }

    public void setAiContext(AiContext v) {
        this.aiContext = v;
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
