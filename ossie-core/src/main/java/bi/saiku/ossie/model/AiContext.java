/*
 *   Copyright 2026 Spicule Ltd
 *   Apache License, Version 2.0.
 */
package bi.saiku.ossie.model;

import com.fasterxml.jackson.annotation.JsonCreator;
import com.fasterxml.jackson.annotation.JsonValue;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * {@code ai_context}: free-form guidance for AI tools. Upstream allows either a plain string or an
 * object with {@code instructions}, {@code synonyms}, {@code examples} and any further keys.
 *
 * <p>A string is read into {@link #getInstructions()} and written back as a string, so both forms
 * round-trip. Keys other than the three known ones are kept in {@link #getAdditionalProperties()}.
 */
public class AiContext {
    private static final JsonNodeFactory NODES = JsonNodeFactory.instance;

    private String instructions;
    private List<String> synonyms = new ArrayList<>();
    private List<String> examples = new ArrayList<>();
    private Map<String, JsonNode> additionalProperties = new LinkedHashMap<>();
    private boolean stringForm;

    public AiContext() {}

    /** Read either form. */
    @JsonCreator(mode = JsonCreator.Mode.DELEGATING)
    public static AiContext fromJson(JsonNode node) {
        AiContext ctx = new AiContext();
        if (node == null || node.isNull()) return ctx;
        if (node.isTextual()) {
            ctx.instructions = node.asText();
            ctx.stringForm = true;
            return ctx;
        }
        if (!node.isObject()) {
            throw new IllegalArgumentException("ai_context must be a string or an object, got " + node.getNodeType());
        }
        Iterator<Map.Entry<String, JsonNode>> it = node.fields();
        while (it.hasNext()) {
            Map.Entry<String, JsonNode> e = it.next();
            switch (e.getKey()) {
                case "instructions" -> ctx.instructions = text(e.getValue(), "ai_context.instructions");
                case "synonyms" -> ctx.synonyms = strings(e.getValue(), "ai_context.synonyms");
                case "examples" -> ctx.examples = strings(e.getValue(), "ai_context.examples");
                default -> ctx.additionalProperties.put(e.getKey(), e.getValue());
            }
        }
        return ctx;
    }

    /** Write the form it was read in: a string when it was one and still only holds instructions. */
    @JsonValue
    public JsonNode toJson() {
        if (stringForm && synonyms.isEmpty() && examples.isEmpty() && additionalProperties.isEmpty()) {
            return instructions == null ? NODES.nullNode() : NODES.textNode(instructions);
        }
        ObjectNode out = NODES.objectNode();
        if (instructions != null) out.put("instructions", instructions);
        if (!synonyms.isEmpty()) synonyms.forEach(out.putArray("synonyms")::add);
        if (!examples.isEmpty()) examples.forEach(out.putArray("examples")::add);
        additionalProperties.forEach(out::set);
        return out;
    }

    private static String text(JsonNode node, String what) {
        if (node == null || node.isNull()) return null;
        if (!node.isValueNode()) {
            throw new IllegalArgumentException(what + " must be a string, got " + node.getNodeType());
        }
        return node.asText();
    }

    /** A list of strings; anything else fails the read rather than losing data. */
    private static List<String> strings(JsonNode node, String what) {
        List<String> out = new ArrayList<>();
        if (node == null || node.isNull()) return out;
        if (node.isTextual() && node.textValue().isEmpty()) return out; // a key with nothing after it
        if (!node.isArray()) {
            throw new IllegalArgumentException(what + " must be a list of strings, got " + node.getNodeType());
        }
        for (JsonNode n : node) out.add(text(n, what + "[]"));
        return out;
    }

    public String getInstructions() {
        return instructions;
    }

    public void setInstructions(String v) {
        this.instructions = v;
    }

    public List<String> getSynonyms() {
        return synonyms;
    }

    public void setSynonyms(List<String> v) {
        this.synonyms = v == null ? new ArrayList<>() : v;
    }

    public List<String> getExamples() {
        return examples;
    }

    public void setExamples(List<String> v) {
        this.examples = v == null ? new ArrayList<>() : v;
    }

    /** Keys other than {@code instructions}, {@code synonyms} and {@code examples}, kept verbatim. */
    public Map<String, JsonNode> getAdditionalProperties() {
        return additionalProperties;
    }

    public void setAdditionalProperties(Map<String, JsonNode> v) {
        this.additionalProperties = v == null ? new LinkedHashMap<>() : v;
    }

    /** True when this context was read from (and will be written as) a plain string. */
    public boolean isStringForm() {
        return stringForm;
    }

    public void setStringForm(boolean v) {
        this.stringForm = v;
    }

    public boolean isEmpty() {
        return (instructions == null || instructions.isBlank())
                && (synonyms == null || synonyms.isEmpty())
                && (examples == null || examples.isEmpty())
                && (additionalProperties == null || additionalProperties.isEmpty());
    }
}
