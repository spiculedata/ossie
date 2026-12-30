/*
 *   Copyright 2026 Spicule Ltd
 *   Apache License, Version 2.0.
 */
package bi.saiku.ossie.sql.internal;

import bi.saiku.ossie.model.Dataset;
import bi.saiku.ossie.model.DatasetSource;
import java.util.List;
import org.apache.calcite.plan.RelOptTable;
import org.apache.calcite.rel.RelNode;
import org.apache.calcite.rel.type.RelDataType;
import org.apache.calcite.rel.type.RelDataTypeFactory;
import org.apache.calcite.rel.type.RelDataTypeField;
import org.apache.calcite.schema.CustomColumnResolvingTable;
import org.apache.calcite.schema.TranslatableTable;
import org.apache.calcite.schema.impl.AbstractTable;
import org.apache.calcite.util.Pair;

/**
 * Stands in for a dataset whose source table the warehouse doesn't have. Introspection keeps
 * working (the row type lists the dataset's Ossie fields, as in schema-only mode), but any query
 * that reads the dataset fails with a message naming the dataset and its declared source, instead
 * of reading an empty placeholder and returning NULLs and zeros. Datasets whose sources exist stay
 * queryable.
 */
final class MissingSourceTable extends AbstractTable implements TranslatableTable, CustomColumnResolvingTable {

    private final Dataset dataset;
    private final String sourceTable;

    MissingSourceTable(Dataset dataset, String sourceTable) {
        this.dataset = dataset;
        this.sourceTable = sourceTable;
    }

    @Override
    public RelDataType getRowType(RelDataTypeFactory typeFactory) {
        return new OssieDatasetTable(dataset, null).getRowType(typeFactory);
    }

    /** Fails on the first column a query references, before Calcite looks for it by name. */
    @Override
    public List<Pair<RelDataTypeField, List<String>>> resolveColumn(
            RelDataType rowType, RelDataTypeFactory typeFactory, List<String> names) {
        throw new IllegalStateException(message());
    }

    /** Fails a query that reads no column by name ({@code COUNT(*)}, {@code SELECT *}). */
    @Override
    public RelNode toRel(RelOptTable.ToRelContext context, RelOptTable relOptTable) {
        throw new IllegalStateException(message());
    }

    String message() {
        return "Ossie dataset '" + dataset.getName() + "' reads source '" + declaredSource()
                + "', but the warehouse has no table '" + sourceTable + "' in " + schemaNote()
                + " (matched ignoring case); check the dataset's source";
    }

    private String declaredSource() {
        DatasetSource spec = dataset.getSourceSpec();
        String text = spec == null ? null : spec.toDisplayString();
        return text == null || text.isBlank() ? sourceTable : text;
    }

    private String schemaNote() {
        List<String> qualifier = DatasetSources.qualifier(dataset);
        return qualifier.isEmpty()
                ? "the connection's default catalog and schema"
                : "schema '" + String.join(".", qualifier) + "'";
    }

    @Override
    public String toString() {
        return "MissingSourceTable{dataset=" + dataset.getName() + ", source=" + declaredSource() + "}";
    }
}
