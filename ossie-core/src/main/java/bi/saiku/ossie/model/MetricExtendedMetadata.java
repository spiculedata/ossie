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
 * {@code extended_metadata} on a metric: presentation hints that must not change query results.
 * {@link #DESIRED_DIRECTIONS} lists the values upstream defines for {@code desired_direction}.
 */
@JsonInclude(JsonInclude.Include.NON_EMPTY)
public class MetricExtendedMetadata {

    public static final Set<String> DESIRED_DIRECTIONS = Set.of("higher_is_better", "lower_is_better", "neutral");

    @JsonProperty("desired_direction")
    private String desiredDirection;

    private Boolean hidden;

    @JsonProperty("group_labels")
    private List<String> groupLabels = new ArrayList<>();

    public String getDesiredDirection() {
        return desiredDirection;
    }

    public void setDesiredDirection(String v) {
        this.desiredDirection = v;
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
        return desiredDirection == null && hidden == null && (groupLabels == null || groupLabels.isEmpty());
    }
}
