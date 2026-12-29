/*
 *   Copyright 2026 Spicule Ltd
 *   Apache License, Version 2.0.
 */
package bi.saiku.ossie.model;

import com.fasterxml.jackson.annotation.JsonCreator;
import com.fasterxml.jackson.annotation.JsonValue;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

/**
 * A dataset's {@code source}: either a string (a table reference or a query, consumer-defined) or,
 * since {@code 0.3.0.dev0}, an object with a {@code kind}. The only kind upstream defines is {@code
 * table}, whose {@code identifier} lists the name parts outermost first; a {@code .} inside a part
 * is literal.
 *
 * <p>Objects of any other kind are kept verbatim ({@link #getRaw()}); consumers must reject a kind
 * they don't support (see {@link #isSupportedKind()}).
 */
public final class DatasetSource {

    public static final String KIND_TABLE = "table";

    private final String text;
    private final ObjectNode raw;

    private DatasetSource(String text, ObjectNode raw) {
        this.text = text;
        this.raw = raw;
    }

    /** A string source. */
    public static DatasetSource of(String text) {
        return new DatasetSource(Objects.requireNonNull(text, "text"), null);
    }

    /** A {@code kind: table} source naming the given parts, outermost first. */
    public static DatasetSource table(List<String> identifier) {
        if (identifier == null || identifier.isEmpty()) {
            throw new IllegalArgumentException("a table source needs at least one identifier part");
        }
        ObjectNode node = com.fasterxml.jackson.databind.node.JsonNodeFactory.instance.objectNode();
        node.put("kind", KIND_TABLE);
        identifier.forEach(node.putArray("identifier")::add);
        return new DatasetSource(null, node);
    }

    @JsonCreator(mode = JsonCreator.Mode.DELEGATING)
    public static DatasetSource fromJson(JsonNode node) {
        if (node == null || node.isNull()) return null;
        if (node.isTextual()) return of(node.asText());
        if (node.isObject()) return new DatasetSource(null, ((ObjectNode) node).deepCopy());
        throw new IllegalArgumentException("source must be a string or an object, got " + node.getNodeType());
    }

    @JsonValue
    public JsonNode toJson() {
        return raw != null ? raw : com.fasterxml.jackson.databind.node.TextNode.valueOf(text);
    }

    /** True for a string source. */
    public boolean isText() {
        return text != null;
    }

    /** The string form, or null for an object source. */
    public String getText() {
        return text;
    }

    /** The {@code kind} of an object source, or null for a string source. */
    public String getKind() {
        if (raw == null) return null;
        JsonNode kind = raw.get("kind");
        return kind == null || kind.isNull() ? null : kind.asText();
    }

    /** True for a string source or a {@code kind: table} source. */
    public boolean isSupportedKind() {
        return text != null || KIND_TABLE.equals(getKind());
    }

    /** The identifier parts of a {@code kind: table} source; empty otherwise. */
    public List<String> getIdentifier() {
        List<String> parts = new ArrayList<>();
        if (raw == null || !KIND_TABLE.equals(getKind())) return parts;
        JsonNode id = raw.get("identifier");
        if (id != null && id.isArray()) id.forEach(p -> parts.add(p.asText()));
        return parts;
    }

    /** The object form verbatim, or null for a string source. */
    public ObjectNode getRaw() {
        return raw == null ? null : raw.deepCopy();
    }

    /**
     * A single-string rendering: the string itself, or a table identifier joined with {@code .}.
     * Lossy when an identifier part contains a {@code .}; returns null for unsupported kinds.
     */
    public String toDisplayString() {
        if (text != null) return text;
        if (!KIND_TABLE.equals(getKind())) return null;
        return String.join(".", getIdentifier());
    }

    /** The last name part: the table name for a table source or a dotted string; null otherwise. */
    public String getTableName() {
        if (text != null) {
            int idx = text.lastIndexOf('.');
            return idx < 0 ? text : text.substring(idx + 1);
        }
        List<String> parts = getIdentifier();
        return parts.isEmpty() ? null : parts.get(parts.size() - 1);
    }

    @Override
    public boolean equals(Object o) {
        if (!(o instanceof DatasetSource other)) return false;
        return Objects.equals(text, other.text) && Objects.equals(raw, other.raw);
    }

    @Override
    public int hashCode() {
        return Objects.hash(text, raw);
    }

    @Override
    public String toString() {
        return toJson().toString();
    }
}
