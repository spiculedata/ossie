/*
 *   Copyright 2026 Spicule Ltd
 *   Apache License, Version 2.0.
 */
package bi.saiku.ossie.sql.internal;

import bi.saiku.ossie.model.Dataset;
import bi.saiku.ossie.model.DatasetSource;
import bi.saiku.ossie.model.SemanticModel;

/**
 * Map an Ossie dataset {@code source} onto the warehouse table the adapter reads. A text source
 * ({@code schema.table}) and a structured {@code {kind: table, identifier: [...]}} source both
 * resolve to the last name part; the schema qualifier is ignored, as it always has been. Any
 * other source kind is rejected up front.
 */
public final class DatasetSources {

    private DatasetSources() {}

    /** The warehouse table behind a dataset; the dataset name when no source is declared. */
    public static String tableName(Dataset dataset) {
        DatasetSource spec = dataset.getSourceSpec();
        String table = spec == null ? null : spec.getTableName();
        return table == null || table.isBlank() ? dataset.getName() : table;
    }

    /**
     * Fail fast when a dataset's source is a kind this adapter can't read (anything other than a
     * table name).
     *
     * @throws IllegalArgumentException naming the dataset and the unsupported kind
     */
    public static void requireSupported(SemanticModel model) {
        for (Dataset dataset : model.getDatasets()) {
            DatasetSource spec = dataset.getSourceSpec();
            if (spec == null || spec.isSupportedKind()) continue;
            throw new IllegalArgumentException("Ossie dataset '" + dataset.getName() + "' has a source of kind '"
                    + spec.getKind() + "'; ossie-sql only reads sources of kind '" + DatasetSource.KIND_TABLE
                    + "' (or a table name)");
        }
    }
}
