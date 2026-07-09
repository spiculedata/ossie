/*
 *   Copyright 2026 Spicule Ltd
 *   Apache License, Version 2.0.
 */
package bi.saiku.ossie.model.ontology;

import com.fasterxml.jackson.annotation.JsonInclude;
import java.util.ArrayList;
import java.util.List;

/**
 * One entry in the top-level {@code ontology:} list. Each entry pairs a {@link OntologyConcept}
 * with the relationships out-bound from it — attributes to primitive concepts (String, Float),
 * associations to other named entities, or derived relationships. Both members are optional so
 * partial documents round-trip; a well-formed OSI ontology entry declares both.
 *
 * <p>The nested shape follows the apache/ossie flights example verbatim:
 *
 * <pre>{@code
 * ontology:
 *   - concept: { name: Example_Runway, type: EntityType, identify_by: [id] }
 *     relationships:
 *       - name: id
 *         roles: [ { concept: String } ]
 *         verbalizes: [ '{Example_Runway} id {String}' ]
 *         multiplicity: ManyToOne
 * }</pre>
 */
@JsonInclude(JsonInclude.Include.NON_EMPTY)
public class OntologyEntry {
    private OntologyConcept concept;
    private List<OntologyRelationship> relationships = new ArrayList<>();

    public OntologyConcept getConcept() {
        return concept;
    }

    public void setConcept(OntologyConcept v) {
        this.concept = v;
    }

    public List<OntologyRelationship> getRelationships() {
        return relationships;
    }

    public void setRelationships(List<OntologyRelationship> v) {
        this.relationships = v == null ? new ArrayList<>() : v;
    }
}
