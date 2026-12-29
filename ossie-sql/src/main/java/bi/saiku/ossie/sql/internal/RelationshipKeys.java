/*
 *   Copyright 2026 Spicule Ltd
 *   Apache License, Version 2.0.
 */
package bi.saiku.ossie.sql.internal;

import bi.saiku.ossie.model.Relationship;
import bi.saiku.ossie.model.SemanticModel;

/**
 * A relationship joins its {@code from_columns} pairwise to its {@code to_columns}, so the two
 * lists must be the same length and not empty. Anything else has no join condition to build;
 * ossie-sql rejects it instead of letting the datasets meet as a cross join.
 */
public final class RelationshipKeys {

    private RelationshipKeys() {}

    /**
     * Fail fast on any relationship of {@code model} whose key lists can't be paired.
     *
     * @throws IllegalArgumentException naming the relationship and both key counts
     */
    public static void requirePaired(SemanticModel model) {
        for (Relationship rel : model.getRelationships()) {
            requirePaired(rel, rel.getFromColumns().size(), rel.getToColumns().size());
        }
    }

    /**
     * Fail when {@code fromCount} keys can't be paired with {@code toCount} keys; used again
     * wherever a join condition is built from {@code rel}'s (possibly resolved) keys.
     *
     * @throws IllegalArgumentException naming the relationship and both key counts
     */
    static void requirePaired(Relationship rel, int fromCount, int toCount) {
        if (fromCount == toCount && fromCount > 0) return;
        throw new IllegalArgumentException("Ossie relationship '" + rel.getName() + "' joins " + fromCount
                + " from_columns to " + toCount + " to_columns; a relationship needs the same number of"
                + " from_columns and to_columns, at least one of each");
    }
}
