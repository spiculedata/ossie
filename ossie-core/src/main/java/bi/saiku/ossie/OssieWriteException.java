/*
 *   Copyright 2026 Spicule Ltd
 *   Apache License, Version 2.0.
 */
package bi.saiku.ossie;

/** Thrown when a document cannot be written in the requested version's shape. */
public class OssieWriteException extends IllegalStateException {
    private static final long serialVersionUID = 1L;

    public OssieWriteException(String message) {
        super(message);
    }
}
