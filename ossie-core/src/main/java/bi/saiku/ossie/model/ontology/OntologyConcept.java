/*
 *   Copyright 2026 Spicule Ltd
 *   Apache License, Version 2.0.
 */
package bi.saiku.ossie.model.ontology;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;
import java.util.ArrayList;
import java.util.List;

/**
 * A named entity in the OSI ontology.
 *
 * <p>{@code type} is a string in the wire format (typically {@code EntityType}, but the OSI draft
 * leaves room for other kinds — {@code AttributeType} etc. — so the model round-trips whatever
 * value is present rather than pinning an enum).
 *
 * <p>{@code identify_by} lists the relationship names on this concept that together identify a
 * unique instance (analogous to a primary key on a table). Empty when the concept is a value type
 * without an intrinsic identifier.
 */
@JsonInclude(JsonInclude.Include.NON_EMPTY)
public class OntologyConcept {
    private String name;
    private String type;

    @JsonProperty("identify_by")
    private List<String> identifyBy = new ArrayList<>();

    public String getName() {
        return name;
    }

    public void setName(String v) {
        this.name = v;
    }

    public String getType() {
        return type;
    }

    public void setType(String v) {
        this.type = v;
    }

    public List<String> getIdentifyBy() {
        return identifyBy;
    }

    public void setIdentifyBy(List<String> v) {
        this.identifyBy = v == null ? new ArrayList<>() : v;
    }
}
