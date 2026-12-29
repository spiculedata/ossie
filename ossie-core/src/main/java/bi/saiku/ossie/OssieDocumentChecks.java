/*
 *   Copyright 2026 Spicule Ltd
 *   Apache License, Version 2.0.
 */
package bi.saiku.ossie;

import bi.saiku.ossie.model.Dataset;
import bi.saiku.ossie.model.OssieDocument;
import bi.saiku.ossie.model.Relationship;
import bi.saiku.ossie.model.SemanticModel;
import java.io.IOException;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Structural rules a document must meet to be read at all, checked on every model the document
 * publishes ({@link OssieDocument#getEffectiveSemanticModels()}), whatever its shape or version.
 * Unlike {@link OssieWarning}s, these are not about mapping between shapes: a document that breaks
 * one has no single meaning, so reading it would let consumers compute wrong results.
 */
final class OssieDocumentChecks {

    private OssieDocumentChecks() {}

    static void check(OssieDocument doc) throws IOException {
        for (SemanticModel model : doc.getEffectiveSemanticModels()) {
            if (model == null) continue;
            checkDatasetNames(model);
            checkRelationshipColumns(model);
        }
    }

    /**
     * Dataset names must be unique ignoring case: consumers (the SQL engine among them) resolve them
     * case-insensitively, so two names that differ only in case pick an arbitrary one.
     */
    private static void checkDatasetNames(SemanticModel model) throws IOException {
        Map<String, String> seen = new HashMap<>();
        for (Dataset dataset : model.getDatasets()) {
            String name = dataset == null ? null : dataset.getName();
            if (name == null) continue;
            String previous = seen.putIfAbsent(name.toLowerCase(Locale.ROOT), name);
            if (previous != null) {
                throw new IOException("semantic model " + quote(model.getName()) + " declares datasets '" + previous
                        + "' and '" + name + "'; dataset names must be unique ignoring case");
            }
        }
    }

    /**
     * Each from column pairs with the to column at the same position, so both lists must be present,
     * non-empty (the schema's {@code minItems: 1}) and of the same length; otherwise the join has
     * no complete condition.
     */
    private static void checkRelationshipColumns(SemanticModel model) throws IOException {
        for (Relationship rel : model.getRelationships()) {
            if (rel == null) continue;
            List<String> from = rel.getFromColumns() == null ? List.of() : rel.getFromColumns();
            List<String> to = rel.getToColumns() == null ? List.of() : rel.getToColumns();
            String where = "relationship " + quote(rel.getName()) + " in semantic model " + quote(model.getName());
            if (from.isEmpty() || to.isEmpty()) {
                throw new IOException(where + " needs at least one column in both from_columns and to_columns (has "
                        + from.size() + " and " + to.size() + ")");
            }
            if (from.size() != to.size()) {
                throw new IOException(where + " has " + from.size() + " from_columns " + from + " but " + to.size()
                        + " to_columns " + to + "; each from column must pair with one to column");
            }
        }
    }

    private static String quote(String name) {
        return name == null ? "(unnamed)" : "'" + name + "'";
    }
}
