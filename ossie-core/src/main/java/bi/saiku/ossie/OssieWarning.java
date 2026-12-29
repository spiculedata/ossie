/*
 *   Copyright 2026 Spicule Ltd
 *   Apache License, Version 2.0.
 */
package bi.saiku.ossie;

import java.util.Objects;

/**
 * Something the reader or writer changed, dropped or could not represent while mapping a document
 * between shapes. Warnings never stop a read or write; callers decide whether to surface, log or
 * fail on them.
 *
 * @param code stable machine-readable code, e.g. {@code LEGACY_WRAPPER}
 * @param path JSON-pointer-like location in the input (read) or output (write) document
 * @param message human-readable explanation
 */
public record OssieWarning(String code, String path, String message) {

    public OssieWarning {
        Objects.requireNonNull(code, "code");
        path = path == null ? "" : path;
        message = message == null ? "" : message;
    }

    @Override
    public String toString() {
        return code + " at " + (path.isEmpty() ? "/" : path) + ": " + message;
    }
}
