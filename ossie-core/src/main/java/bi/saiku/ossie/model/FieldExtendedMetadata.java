/*
 *   Copyright 2026 Spicule Ltd
 *   Apache License, Version 2.0.
 */
package bi.saiku.ossie.model;

import com.fasterxml.jackson.annotation.JsonIgnore;
import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;

/**
 * {@code extended_metadata} on a field: presentation hints that must not change query results.
 * Enumerated values are kept as strings so unknown values survive a round trip; {@link
 * #DEFAULT_AGGREGATIONS} and {@link #DEFAULT_TIME_GRANULARITIES} list the values upstream defines.
 */
@JsonInclude(JsonInclude.Include.NON_EMPTY)
public class FieldExtendedMetadata {

    public static final Set<String> DEFAULT_AGGREGATIONS =
            Set.of("sum", "avg", "min", "max", "count", "count_distinct", "median", "stddev", "variance", "none");
    public static final Set<String> DEFAULT_TIME_GRANULARITIES =
            Set.of("day", "week", "month", "quarter", "year", "auto");

    @JsonProperty("default_aggregation")
    private String defaultAggregation;

    @JsonProperty("default_time_granularity")
    private String defaultTimeGranularity;

    private Boolean hidden;

    @JsonProperty("group_labels")
    private List<String> groupLabels = new ArrayList<>();

    public String getDefaultAggregation() {
        return defaultAggregation;
    }

    public void setDefaultAggregation(String v) {
        this.defaultAggregation = v;
    }

    public String getDefaultTimeGranularity() {
        return defaultTimeGranularity;
    }

    public void setDefaultTimeGranularity(String v) {
        this.defaultTimeGranularity = v;
    }

    public Boolean getHidden() {
        return hidden;
    }

    public void setHidden(Boolean v) {
        this.hidden = v;
    }

    public List<String> getGroupLabels() {
        return groupLabels;
    }

    public void setGroupLabels(List<String> v) {
        this.groupLabels = v == null ? new ArrayList<>() : v;
    }

    @JsonIgnore
    public boolean isEmpty() {
        return defaultAggregation == null
                && defaultTimeGranularity == null
                && hidden == null
                && (groupLabels == null || groupLabels.isEmpty());
    }
}
