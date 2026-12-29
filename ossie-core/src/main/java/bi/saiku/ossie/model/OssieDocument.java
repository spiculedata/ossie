/*
 *   Copyright 2026 Spicule Ltd
 *   Apache License, Version 2.0.
 */
package bi.saiku.ossie.model;

import bi.saiku.ossie.model.ontology.OntologyEntry;
import com.fasterxml.jackson.annotation.JsonIgnore;
import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;
import com.fasterxml.jackson.annotation.JsonPropertyOrder;
import java.util.ArrayList;
import java.util.List;

/**
 * Top-level Ossie document: the spec version plus its semantic model(s).
 *
 * <p>The in-memory shape is the same whatever was read. A {@code 0.3.0.dev0} document holds
 * exactly one model at its root; it is exposed as the single entry of {@link #getSemanticModel()}
 * (and as {@link #getModel()}). Legacy documents ({@code 0.1.0}, {@code 0.1.1}, {@code
 * 0.2.0.dev0}) may hold several models and the embedded ontology blocks. {@link
 * bi.saiku.ossie.OssieYamlWriter} writes the shape that matches {@link #getVersion()}, so a
 * document read and written again keeps its shape.
 *
 * <p>Whatever the reader changed while mapping a legacy shape is listed in {@link
 * #getReadWarnings()}.
 */
@JsonInclude(JsonInclude.Include.NON_EMPTY)
@JsonPropertyOrder({"version", "ontology", "semantic_model"})
public class OssieDocument {
    /**
     * Version a newly constructed document declares, and so the shape {@link
     * bi.saiku.ossie.OssieYamlWriter} writes for it by default. Still the legacy {@code 0.2.0.dev0}
     * so existing producers keep emitting what their consumers read; set {@link
     * bi.saiku.ossie.OssieVersions#CURRENT} on a document to write the {@code 0.3.0.dev0} shape.
     *
     * @deprecated upstream abandoned {@code 0.2.0.dev0}; see {@link bi.saiku.ossie.OssieVersions}.
     *     The default will move to {@code 0.3.0.dev0} in a later minor release.
     */
    @Deprecated
    public static final String OSSIE_SPEC_VERSION = "0.2.0.dev0";

    /** Changes the reader made, or data it could not map, while reading this document. */
    @JsonIgnore
    private List<bi.saiku.ossie.OssieWarning> readWarnings = new ArrayList<>();

    private Boolean readInLegacyShape;

    private String version = OSSIE_SPEC_VERSION;

    /**
     * The legacy schema declares {@code semantic_model} as required, so we override the
     * class-level {@code NON_EMPTY} — even a converter run that skipped every cube must emit
     * {@code semantic_model: []} in a legacy document rather than dropping the field. (For a
     * {@code 0.3.0.dev0} write the writer unwraps the single model to the root.)
     */
    @JsonProperty("semantic_model")
    @JsonInclude(JsonInclude.Include.ALWAYS)
    private List<SemanticModel> semanticModel = new ArrayList<>();

    /**
     * Ontology-mapping envelopes as defined by Apache Ossie's flights example. Each mapping
     * carries a nested {@code semantic_model:} — a common shape when the document originates
     * from an ontology-first modelling tool. Saiku doesn't process the ontology block itself
     * (concepts / relationships / verbalizes are out of scope for the SQL surface), but the
     * nested semantic_model is a valid Ossie model and we surface it via
     * {@link #getEffectiveSemanticModels()}.
     */
    @JsonProperty("ontology_mappings")
    private List<OntologyMapping> ontologyMappings = new ArrayList<>();

    /**
     * Top-level {@code ontology:} block from OSI v0.2.x. Each entry pairs a concept (named entity)
     * with its out-bound relationships — attributes to primitive types, associations to other
     * concepts, and derived relationships. Unlike {@code semantic_model:} (SQL-adjacent) and
     * {@code ontology_mappings:} (bridging), this block is the pure knowledge-graph shape and
     * can appear standalone in documents produced by ontology-first modelling tools.
     *
     * <p>Empty for documents that don't declare an ontology — Jackson's {@code NON_EMPTY}
     * inclusion drops the field on serialisation in that case.
     */
    @JsonProperty("ontology")
    private List<OntologyEntry> ontology = new ArrayList<>();

    public String getVersion() {
        return version;
    }

    public void setVersion(String v) {
        this.version = v;
    }

    public List<SemanticModel> getSemanticModel() {
        return semanticModel;
    }

    public void setSemanticModel(List<SemanticModel> v) {
        this.semanticModel = v == null ? new ArrayList<>() : v;
    }

    /**
     * The document's single model: the root model of a {@code 0.3.0.dev0} document, or the only
     * entry of a legacy {@code semantic_model} array. Null when there is none.
     *
     * @throws IllegalStateException when a legacy document holds more than one model
     */
    @JsonIgnore
    public SemanticModel getModel() {
        if (semanticModel.isEmpty()) return null;
        if (semanticModel.size() > 1) {
            throw new IllegalStateException("document holds " + semanticModel.size()
                    + " semantic models; use getSemanticModel() or split it into one document per model");
        }
        return semanticModel.get(0);
    }

    /** Replace the document's models with {@code model}. */
    @JsonIgnore
    public void setModel(SemanticModel model) {
        this.semanticModel = new ArrayList<>();
        if (model != null) this.semanticModel.add(model);
    }

    /**
     * The shape the document was read in: true for the legacy {@code semantic_model} wrapper,
     * false for a single model at the root, null when it was built in code. The writer uses it
     * only for a version this library does not list, so such a document keeps its shape.
     */
    @JsonIgnore
    public Boolean getReadInLegacyShape() {
        return readInLegacyShape;
    }

    @JsonIgnore
    public void setReadInLegacyShape(Boolean v) {
        this.readInLegacyShape = v;
    }

    /** What the reader changed, dropped or could not map while reading this document. */
    @JsonIgnore
    public List<bi.saiku.ossie.OssieWarning> getReadWarnings() {
        return readWarnings;
    }

    @JsonIgnore
    public void setReadWarnings(List<bi.saiku.ossie.OssieWarning> v) {
        this.readWarnings = v == null ? new ArrayList<>() : v;
    }

    public List<OntologyMapping> getOntologyMappings() {
        return ontologyMappings;
    }

    public void setOntologyMappings(List<OntologyMapping> v) {
        this.ontologyMappings = v == null ? new ArrayList<>() : v;
    }

    public List<OntologyEntry> getOntology() {
        return ontology;
    }

    public void setOntology(List<OntologyEntry> v) {
        this.ontology = v == null ? new ArrayList<>() : v;
    }

    /**
     * Return every semantic model the document publishes — the top-level {@code semantic_model:}
     * entries plus any nested inside {@code ontology_mappings[*].semantic_model:}. Consumers
     * (discover service, YAML reader) should use this rather than {@link #getSemanticModel()}
     * so ontology-nested Ossie docs round-trip cleanly.
     */
    @JsonIgnore
    public List<SemanticModel> getEffectiveSemanticModels() {
        List<SemanticModel> out = new ArrayList<>(semanticModel);
        for (OntologyMapping m : ontologyMappings) {
            if (m.getSemanticModel() != null) out.add(m.getSemanticModel());
        }
        return out;
    }

    /** Envelope for one entry under {@code ontology_mappings:}. */
    @JsonInclude(JsonInclude.Include.NON_EMPTY)
    public static class OntologyMapping {
        private String name;
        private String description;

        @JsonProperty("semantic_model")
        private SemanticModel semanticModel;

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

        public SemanticModel getSemanticModel() {
            return semanticModel;
        }

        public void setSemanticModel(SemanticModel v) {
            this.semanticModel = v;
        }
    }
}
