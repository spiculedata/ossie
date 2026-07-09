/*
 *   Copyright 2026 Spicule Ltd
 *   Apache License, Version 2.0.
 */
package bi.saiku.ossie.model.ontology;

import com.fasterxml.jackson.annotation.JsonInclude;

/**
 * The target of an {@link OntologyRelationship}. Almost always contains a single {@code concept}
 * field naming either a primitive type ({@code String}, {@code Float}, ...) or another
 * {@link OntologyConcept#getName() named concept} in the same ontology.
 */
@JsonInclude(JsonInclude.Include.NON_EMPTY)
public class OntologyRole {
    private String concept;

    public String getConcept() {
        return concept;
    }

    public void setConcept(String v) {
        this.concept = v;
    }
}
