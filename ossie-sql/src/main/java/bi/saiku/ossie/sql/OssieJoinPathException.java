/*
 *   Copyright 2026 Spicule Ltd
 *   Apache License, Version 2.0.
 */
package bi.saiku.ossie.sql;

import java.util.List;

/**
 * Raised when an Ossie query or metric reads datasets that the model's {@code relationships} do
 * not connect. ossie-sql refuses to run such a query rather than fall back to a cross join, which
 * would multiply every row of one dataset by every row of the other and return wrong totals.
 *
 * <p>Thrown for {@code 0.3.0.dev0} and later documents. Legacy documents keep their previous
 * behaviour and only log a warning.
 */
public class OssieJoinPathException extends IllegalArgumentException {

    private static final long serialVersionUID = 1L;

    private final List<String> datasets;
    private final String unreachable;

    /**
     * @param subject what reads the datasets, e.g. {@code model metric 'revenue'} or {@code query}
     * @param datasets the datasets it reads
     * @param unreachable the dataset no relationship path reaches from the others
     */
    public OssieJoinPathException(String subject, List<String> datasets, String unreachable) {
        super("Ossie " + subject + " reads datasets " + datasets + ", but no chain of relationships connects '"
                + unreachable + "' to the others; add a relationship to the model (ossie-sql will not run a"
                + " cross join)");
        this.datasets = List.copyOf(datasets);
        this.unreachable = unreachable;
    }

    /** The datasets the query or metric reads. */
    public List<String> getDatasets() {
        return datasets;
    }

    /** The dataset that no relationship path reaches. */
    public String getUnreachable() {
        return unreachable;
    }
}
