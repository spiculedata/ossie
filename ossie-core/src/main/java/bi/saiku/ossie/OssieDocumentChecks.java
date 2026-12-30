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
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Structural rules a document must meet to be read at all, checked on every model the document
 * publishes ({@link OssieDocument#getEffectiveSemanticModels()}), whatever its shape or version.
 * Unlike most {@link OssieWarning}s, these are not about mapping between shapes: a document that
 * breaks one has no single meaning, so reading it would let consumers compute wrong results.
 *
 * <p>The reader applies them to every document it reads ({@link #check}), and {@code OssieEngine}
 * to every document it is given ({@link #checkBuiltDocument}). Two kinds of rule:
 *
 * <ul>
 *   <li>Rejected in every version: dataset names that differ only in case, and relationships whose
 *       column lists are empty or of different lengths. (A legacy document built in code with such
 *       dataset names gets a warning instead, as it was accepted before.)
 *   <li>The name and reference rules of {@link OssieNameChecks}: rejected in a document that
 *       declares a known version with field-name resolution ({@code 0.3.0.dev0}) and is not in the
 *       legacy shape. Any other document (legacy versions, a legacy-shaped document with an
 *       unlisted version) was read by earlier releases, so each problem is returned as an {@link
 *       #INVALID_MODEL} warning instead, and the document is still read.
 * </ul>
 */
public final class OssieDocumentChecks {

    /** Warning code for a legacy document that breaks a name or reference rule. */
    public static final String INVALID_MODEL = "INVALID_MODEL";

    private OssieDocumentChecks() {}

    /**
     * Check a document as the reader does. Does not change it.
     *
     * @return one {@link #INVALID_MODEL} warning per name or reference problem of a legacy
     *     document; empty for a valid document
     * @throws IOException naming every problem, when the document breaks a rule it must meet
     */
    public static List<OssieWarning> check(OssieDocument doc) throws IOException {
        return check(doc, false);
    }

    /**
     * Check a document built in code, as {@code OssieEngine} does. The same as {@link
     * #check(OssieDocument)}, except that dataset names differing only in case in a legacy document
     * are an {@link #INVALID_MODEL} warning: such a document built in code was accepted before
     * these checks were applied to it.
     */
    public static List<OssieWarning> checkBuiltDocument(OssieDocument doc) throws IOException {
        return check(doc, true);
    }

    private static List<OssieWarning> check(OssieDocument doc, boolean builtInCode) throws IOException {
        boolean strict = isStrict(doc);
        List<OssieNameChecks.Problem> problems = new ArrayList<>();
        for (Map.Entry<String, SemanticModel> entry : modelsByPointer(doc).entrySet()) {
            SemanticModel model = entry.getValue();
            String duplicate = duplicateDatasetName(model);
            if (duplicate != null && (strict || !builtInCode)) throw new IOException(duplicate);
            if (duplicate != null) problems.add(new OssieNameChecks.Problem(entry.getKey(), duplicate));
            checkRelationshipColumns(model);
        }
        for (Map.Entry<String, SemanticModel> entry : modelsByPointer(doc).entrySet()) {
            problems.addAll(OssieNameChecks.find(entry.getValue(), entry.getKey(), strict));
        }
        if (problems.isEmpty()) return List.of();
        if (strict) throw new IOException(describe(problems));
        List<OssieWarning> warnings = new ArrayList<>();
        for (OssieNameChecks.Problem p : problems) {
            warnings.add(new OssieWarning(INVALID_MODEL, p.path(), p.message()));
        }
        return List.copyOf(warnings);
    }

    /**
     * Whether the name and reference rules are errors: the document declares a known version with
     * field-name resolution ({@code 0.3.0.dev0}) and is not in the legacy shape. A legacy-shaped
     * document with a version this library does not list (say {@code 0.1.2}) gets the legacy
     * rules, as earlier releases read it.
     */
    private static boolean isStrict(OssieDocument doc) {
        String version = doc.getVersion();
        return OssieVersions.SUPPORTED.contains(version)
                && OssieVersions.usesFieldNameResolution(version)
                && !Boolean.TRUE.equals(doc.getReadInLegacyShape());
    }

    private static boolean isLegacyShape(OssieDocument doc) {
        return Boolean.TRUE.equals(doc.getReadInLegacyShape()) || OssieVersions.isLegacy(doc.getVersion());
    }

    /** Each model with its JSON pointer: the root for a current document, else its array entry. */
    private static Map<String, SemanticModel> modelsByPointer(OssieDocument doc) {
        Map<String, SemanticModel> models = new LinkedHashMap<>();
        List<SemanticModel> roots = doc.getSemanticModel();
        boolean rootModel = roots.size() == 1 && !isLegacyShape(doc);
        for (int i = 0; i < roots.size(); i++) {
            if (roots.get(i) != null) models.put(rootModel ? "" : "/semantic_model/" + i, roots.get(i));
        }
        List<OssieDocument.OntologyMapping> mappings = doc.getOntologyMappings();
        for (int i = 0; i < mappings.size(); i++) {
            SemanticModel nested =
                    mappings.get(i) == null ? null : mappings.get(i).getSemanticModel();
            if (nested != null) models.put("/ontology_mappings/" + i + "/semantic_model", nested);
        }
        return models;
    }

    private static String describe(List<OssieNameChecks.Problem> problems) {
        StringBuilder message = new StringBuilder("invalid Ossie document: ");
        for (int i = 0; i < problems.size(); i++) {
            OssieNameChecks.Problem p = problems.get(i);
            if (i > 0) message.append("; ");
            message.append(p.message())
                    .append(" (at ")
                    .append(p.path().isEmpty() ? "/" : p.path())
                    .append(')');
        }
        return message.toString();
    }

    /**
     * Dataset names must be unique ignoring case: consumers (the SQL engine among them) resolve them
     * case-insensitively, so two names that differ only in case pick an arbitrary one.
     *
     * @return the problem, or null when the names are unique
     */
    private static String duplicateDatasetName(SemanticModel model) {
        Map<String, String> seen = new HashMap<>();
        for (Dataset dataset : model.getDatasets()) {
            String name = dataset == null ? null : dataset.getName();
            if (name == null) continue;
            String previous = seen.putIfAbsent(OssieNameChecks.fold(name), name);
            if (previous != null) {
                return "semantic model " + quote(model.getName()) + " declares datasets '" + previous + "' and '" + name
                        + "'; dataset names must be unique ignoring case";
            }
        }
        return null;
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
