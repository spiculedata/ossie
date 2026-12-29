/*
 *   Copyright 2026 Spicule Ltd
 *   Apache License, Version 2.0.
 */
package bi.saiku.ossie.model;

import com.fasterxml.jackson.annotation.JsonIgnore;
import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.fasterxml.jackson.databind.node.TextNode;

/**
 * One vendor payload: a {@code nonportable_extensions[]} entry (Ossie {@code 0.3.0.dev0}), or a
 * {@code custom_extensions[]} entry in legacy documents.
 *
 * <p>The two forms differ in {@code data}: the current spec makes it an object, the legacy spec a
 * JSON-encoded string. This class holds both views so existing callers keep working:
 *
 * <ul>
 *   <li>{@link #getDataNode()} is the structured payload. It is an {@link ObjectNode} whenever the
 *       payload is a JSON object, whichever form it was read from. A legacy string that is not a
 *       JSON object is kept as a {@link TextNode} so nothing is lost.
 *   <li>{@link #getData()} is the legacy string view: the original string when the entry was read
 *       from {@code custom_extensions}, otherwise the payload serialised as compact JSON.
 * </ul>
 *
 * <p>The class keeps its historical name because downstream code (Saiku) depends on it.
 */
@JsonInclude(JsonInclude.Include.NON_NULL)
public class CustomExtension {
    /** Well-known label the Saiku exporter uses for its extension payloads. */
    public static final String VENDOR_SAIKU = "SAIKU";

    /**
     * Internal property that carries a legacy string payload verbatim between the shape migrator
     * and the model. Never appears in written documents.
     */
    public static final String LEGACY_DATA_STRING_PROPERTY = "x-ossie-legacy-data-string";

    private static final ObjectMapper JSON =
            new ObjectMapper().enable(com.fasterxml.jackson.databind.DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS);

    private String vendorName;
    private JsonNode data;
    private String legacyDataString;

    public CustomExtension() {}

    /** Legacy constructor: {@code data} is a JSON string, parsed into an object when it is one. */
    public CustomExtension(String vendorName, String data) {
        this.vendorName = vendorName;
        setData(data);
    }

    /** An extension whose payload is the given object (the current, {@code 0.3.0.dev0} form). */
    public static CustomExtension ofObject(String vendorName, ObjectNode data) {
        CustomExtension ext = new CustomExtension();
        ext.vendorName = vendorName;
        ext.data = data == null ? JsonNodeFactory.instance.objectNode() : data;
        return ext;
    }

    @JsonProperty("vendor_name")
    public String getVendorName() {
        return vendorName;
    }

    @JsonProperty("vendor_name")
    public void setVendorName(String v) {
        this.vendorName = v;
    }

    /**
     * Legacy string view of the payload. Returns the string exactly as read from a legacy {@code
     * custom_extensions} entry, or the structured payload as compact JSON.
     */
    @JsonIgnore
    public String getData() {
        if (legacyDataString != null) return legacyDataString;
        if (data == null || data.isNull()) return null;
        if (data.isTextual()) return data.asText();
        try {
            return JSON.writeValueAsString(data);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("extension data is not serialisable as JSON", e);
        }
    }

    /**
     * Set the payload from a JSON string (legacy form). A string holding a JSON object becomes the
     * structured payload; anything else is kept as text. The string itself is remembered so a
     * legacy write reproduces it verbatim.
     */
    @JsonIgnore
    public void setData(String v) {
        this.legacyDataString = v;
        this.data = v == null ? null : parseOrText(v);
    }

    /** The structured payload: an object, or a text node for a legacy non-object string. */
    @JsonProperty("data")
    public JsonNode getDataNode() {
        return data;
    }

    /** Set the structured payload (the current form). Clears any remembered legacy string. */
    @JsonProperty("data")
    public void setDataNode(JsonNode v) {
        this.data = v;
        this.legacyDataString = null;
    }

    /** True when the payload is a JSON object, as the current spec requires. */
    @JsonIgnore
    public boolean isObjectData() {
        return data != null && data.isObject();
    }

    @JsonProperty(LEGACY_DATA_STRING_PROPERTY)
    String getLegacyDataString() {
        return legacyDataString;
    }

    @JsonProperty(LEGACY_DATA_STRING_PROPERTY)
    void setLegacyDataString(String v) {
        this.legacyDataString = v;
    }

    private static JsonNode parseOrText(String v) {
        try {
            JsonNode parsed = JSON.readTree(v);
            if (parsed != null && parsed.isObject()) return parsed;
        } catch (JsonProcessingException ignored) {
            // Not JSON: fall through and keep the text.
        }
        return TextNode.valueOf(v);
    }
}
