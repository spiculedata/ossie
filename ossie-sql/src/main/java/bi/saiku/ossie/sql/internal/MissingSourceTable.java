/*
 *   Copyright 2026 Spicule Ltd
 *   Apache License, Version 2.0.
 */
package bi.saiku.ossie.sql.internal;

import org.apache.calcite.rel.type.RelDataType;
import org.apache.calcite.rel.type.RelDataTypeFactory;
import org.apache.calcite.schema.impl.AbstractTable;

/**
 * Stands in for a dataset whose source table the warehouse doesn't have. Any query that reads
 * the dataset fails with a message naming the dataset and the table, instead of reading an empty
 * placeholder and returning NULLs and zeros; datasets whose sources exist stay queryable.
 */
final class MissingSourceTable extends AbstractTable {

    private final String datasetName;
    private final String sourceTable;

    MissingSourceTable(String datasetName, String sourceTable) {
        this.datasetName = datasetName;
        this.sourceTable = sourceTable;
    }

    @Override
    public RelDataType getRowType(RelDataTypeFactory typeFactory) {
        throw new IllegalStateException(message());
    }

    String message() {
        return "Ossie dataset '" + datasetName + "' reads source table '" + sourceTable
                + "', which was not found in the warehouse (matched ignoring case in the connection's"
                + " default catalog and schema); check the dataset's source";
    }

    @Override
    public String toString() {
        return "MissingSourceTable{dataset=" + datasetName + ", source=" + sourceTable + "}";
    }
}
