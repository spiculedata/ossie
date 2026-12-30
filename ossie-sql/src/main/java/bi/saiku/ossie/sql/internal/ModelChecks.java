/*
 *   Copyright 2026 Spicule Ltd
 *   Apache License, Version 2.0.
 */
package bi.saiku.ossie.sql.internal;

import bi.saiku.ossie.OssieVersions;
import bi.saiku.ossie.model.Dataset;
import bi.saiku.ossie.model.Expression;
import bi.saiku.ossie.model.Field;
import bi.saiku.ossie.model.Metric;
import bi.saiku.ossie.model.SemanticModel;
import java.util.ArrayList;
import java.util.List;
import java.util.TreeSet;

/** What a model must have before a schema is built from it, with an error that says what is missing. */
public final class ModelChecks {

    private ModelChecks() {}

    /**
     * @param documentVersion the Ossie document's {@code version}
     * @throws IllegalArgumentException when the model or one of its datasets has no name, or the
     *     document's version is unknown and none of its expressions has the portable {@code sql} it is
     *     then read for (it is a legacy document with a version Ossie does not know)
     */
    public static void requireUsable(SemanticModel model, String documentVersion) {
        if (isBlank(model.getName())) throw new IllegalArgumentException("The Ossie semantic model has no name");
        List<Expression> expressions = new ArrayList<>();
        List<Dataset> datasets = model.getDatasets();
        for (int i = 0; i < datasets.size(); i++) {
            Dataset dataset = datasets.get(i);
            if (dataset == null) continue;
            if (isBlank(dataset.getName())) {
                throw new IllegalArgumentException(
                        "Dataset " + (i + 1) + " of the Ossie semantic model '" + model.getName() + "' has no name");
            }
            for (Field f : dataset.getFields()) if (f != null) expressions.add(f.getExpression());
            for (Metric m : dataset.getMetrics()) if (m != null) expressions.add(m.getExpression());
        }
        for (Metric m : model.getMetrics()) if (m != null) expressions.add(m.getExpression());
        if (documentVersion == null || OssieVersions.SUPPORTED.contains(documentVersion)) return;
        boolean hasPortable = expressions.stream().anyMatch(e -> e != null && !isBlank(e.getSql()));
        boolean hasDialects = expressions.stream()
                .anyMatch(e -> e != null && !e.getNonportableDialects().isEmpty());
        if (hasDialects && !hasPortable) {
            throw new IllegalArgumentException("The Ossie document's version is '" + documentVersion
                    + "', which Ossie does not know, so it was read as " + OssieVersions.CURRENT
                    + ", where its expressions, which only have dialect entries, have no portable sql. The versions"
                    + " are " + String.join(", ", new TreeSet<>(OssieVersions.SUPPORTED)) + ".");
        }
    }

    private static boolean isBlank(String text) {
        return text == null || text.isBlank();
    }
}
