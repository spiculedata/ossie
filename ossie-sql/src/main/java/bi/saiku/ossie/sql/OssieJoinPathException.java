/*
 *   Copyright 2026 Spicule Ltd
 *   Apache License, Version 2.0.
 */
package bi.saiku.ossie.sql;

import java.util.List;

/**
 * Raised when an Ossie query or metric reads datasets that the model's {@code relationships} do
 * not connect, or connect in more than one equally good way. ossie-sql refuses to run such a
 * query rather than fall back to a cross join, which would multiply every row of one dataset by
 * every row of the other, or silently pick one of several join paths.
 *
 * <p>Thrown for {@code 0.3.0.dev0} and later documents. Legacy documents keep their previous
 * behaviour and only log a warning. {@link #getCode()} is the wide-table specification's code:
 * {@code E_NO_PATH} or {@code E_AMBIGUOUS_PATH} here, and for shelf queries also {@code
 * E_PARTIAL_DIMENSION_REACHABILITY}, {@code E_UNSUPPORTED_FILTER_PATH} or {@code E_NO_ANCHOR}.
 */
public class OssieJoinPathException extends OssieQueryException {

    /** Code of a dataset no path reaches. */
    public static final String E_NO_PATH = "E_NO_PATH";

    /** Code of two or more paths, or anchors, between datasets. */
    public static final String E_AMBIGUOUS_PATH = "E_AMBIGUOUS_PATH";

    private static final long serialVersionUID = 1L;

    private final List<String> datasets;
    private final String dataset;
    private final boolean ambiguous;

    /**
     * No relationship path connects {@code unreachable} to the other datasets.
     *
     * @param subject what reads the datasets, e.g. {@code model metric 'revenue'} or {@code query}
     * @param datasets the datasets it reads
     * @param unreachable the dataset no relationship path reaches from the others
     */
    public OssieJoinPathException(String subject, List<String> datasets, String unreachable) {
        this(
                "Ossie " + subject + " reads datasets " + datasets + ", but no chain of relationships connects '"
                        + unreachable + "' to the others; add a relationship to the model (ossie-sql will not run"
                        + " a cross join)",
                datasets,
                unreachable,
                E_NO_PATH);
    }

    /**
     * A path error of a shelf query.
     *
     * @param code the specification's error code
     * @param message what was rejected and why, without the code
     * @param datasets the datasets involved
     * @param dataset the dataset that no path, or no single path, reaches
     */
    public OssieJoinPathException(String code, String message, List<String> datasets, String dataset) {
        super(code, message);
        this.datasets = List.copyOf(datasets);
        this.dataset = dataset;
        this.ambiguous = E_AMBIGUOUS_PATH.equals(code);
    }

    private OssieJoinPathException(String message, List<String> datasets, String dataset, String code) {
        this(code, message, datasets, dataset);
    }

    /**
     * More than one join path connects {@code dataset} to the other datasets, so the result would
     * depend on which one ossie-sql picked.
     *
     * @param alternatives a description of the competing paths or relationships
     */
    public static OssieJoinPathException ambiguous(
            String subject, List<String> datasets, String dataset, String alternatives) {
        return new OssieJoinPathException(
                "Ossie " + subject + " reads datasets " + datasets + ", but '" + dataset
                        + "' can be joined to them in more than one way (" + alternatives + "); ossie-sql will not"
                        + " guess a join path, so add the dataset that picks the path to the query or remove a"
                        + " relationship",
                datasets,
                dataset,
                E_AMBIGUOUS_PATH);
    }

    /** The datasets the query or metric reads. */
    public List<String> getDatasets() {
        return datasets;
    }

    /** The dataset that no relationship path, or no single one, reaches. */
    public String getDataset() {
        return dataset;
    }

    /** Whether several join paths competed (rather than none existing). */
    public boolean isAmbiguous() {
        return ambiguous;
    }
}
