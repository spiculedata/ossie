/*
 *   Copyright 2026 Spicule Ltd
 *   Apache License, Version 2.0.
 */
package bi.saiku.ossie.sql;

/**
 * Raised when ossie-sql rejects a shelf query on a {@code 0.3.0.dev0} or later document. {@link
 * #getCode()} is the error code of the Apache Ossie wide-table specification ({@code
 * wide_table_semantics.md}, Section 8), such as {@code E_NO_PATH} or {@code
 * E_AMBIGUOUS_MEASURE_GRAIN}; the message starts with it.
 *
 * <p>It is an {@link IllegalArgumentException}, as the errors it refines were before.
 */
public class OssieQueryException extends IllegalArgumentException {

    private static final long serialVersionUID = 1L;

    private final String code;

    /**
     * @param code the specification's error code
     * @param message what was rejected and why, without the code
     */
    public OssieQueryException(String code, String message) {
        super(code + ": " + message);
        this.code = code;
    }

    /** The specification's error code, e.g. {@code E_UNSUPPORTED_FILTER_PATH}. */
    public String getCode() {
        return code;
    }
}
