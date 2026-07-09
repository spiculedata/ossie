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
 * An out-bound relationship from one {@link OntologyConcept} to one or more targets.
 *
 * <p>Covers three shapes that all sit under the same wire structure in OSI:
 *
 * <ul>
 *   <li><em>Attributes</em> — relationships whose {@link OntologyRole#getConcept() role concept}
 *       is a primitive type ({@code String}, {@code Float}, ...). One role, one verbalize line,
 *       usually {@code ManyToOne} multiplicity.
 *   <li><em>Associations</em> — relationships whose role concept is another named entity. Same
 *       shape, but the role concept is the target's {@code name}.
 *   <li><em>Derived</em> — relationships that declare a {@code derived_by} expression pointing at
 *       already-existing attribute values. The expression is a plain string (typically an equality
 *       like {@code Runway.airportid == Airport.airportid}); OSI leaves parsing to the consumer.
 * </ul>
 *
 * <p>{@code multiplicity} is a string — the spec allows {@code ManyToOne}, {@code OneToMany},
 * {@code ManyToMany}, {@code OneToOne}, but future values would silently round-trip if we pinned
 * an enum, so a string is safer.
 */
@JsonInclude(JsonInclude.Include.NON_EMPTY)
public class OntologyRelationship {
    private String name;
    private List<OntologyRole> roles = new ArrayList<>();
    private List<String> verbalizes = new ArrayList<>();
    private String multiplicity;

    @JsonProperty("derived_by")
    private List<String> derivedBy = new ArrayList<>();

    public String getName() {
        return name;
    }

    public void setName(String v) {
        this.name = v;
    }

    public List<OntologyRole> getRoles() {
        return roles;
    }

    public void setRoles(List<OntologyRole> v) {
        this.roles = v == null ? new ArrayList<>() : v;
    }

    public List<String> getVerbalizes() {
        return verbalizes;
    }

    public void setVerbalizes(List<String> v) {
        this.verbalizes = v == null ? new ArrayList<>() : v;
    }

    public String getMultiplicity() {
        return multiplicity;
    }

    public void setMultiplicity(String v) {
        this.multiplicity = v;
    }

    public List<String> getDerivedBy() {
        return derivedBy;
    }

    public void setDerivedBy(List<String> v) {
        this.derivedBy = v == null ? new ArrayList<>() : v;
    }
}
