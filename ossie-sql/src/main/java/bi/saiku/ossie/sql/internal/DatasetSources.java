/*
 *   Copyright 2026 Spicule Ltd
 *   Apache License, Version 2.0.
 */
package bi.saiku.ossie.sql.internal;

import bi.saiku.ossie.model.Dataset;
import bi.saiku.ossie.model.DatasetSource;
import bi.saiku.ossie.model.SemanticModel;
import java.util.List;

/**
 * Map an Ossie dataset {@code source} onto the warehouse table the adapter reads. A text source
 * ({@code schema.table}) and a structured {@code {kind: table, identifier: [...]}} source both
 * name the table by their last part ({@link #tableName}) and its schema by the parts before it
 * ({@link #qualifier}), which {@link ModelTablesJdbcSchema} reads the table from. Any other source
 * kind is rejected up front.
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
     * The name parts before the table name ({@code [schema]} or {@code [catalog, schema]}); empty
     * for an unqualified source.
     */
    public static List<String> qualifier(Dataset dataset) {
        DatasetSource spec = dataset.getSourceSpec();
        if (spec == null) return List.of();
        List<String> parts = spec.getIdentifier();
        if (parts.isEmpty()) {
            String text = spec.toDisplayString();
            if (text == null || text.isBlank()) return List.of();
            parts = List.of(text.split("\\.", -1));
        }
        return parts.size() <= 1 ? List.of() : List.copyOf(parts.subList(0, parts.size() - 1));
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
