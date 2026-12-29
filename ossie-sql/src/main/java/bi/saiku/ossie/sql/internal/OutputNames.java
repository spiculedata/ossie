/*
 *   Copyright 2026 Spicule Ltd
 *   Apache License, Version 2.0.
 */
package bi.saiku.ossie.sql.internal;

import bi.saiku.ossie.sql.OssieQuery;
import bi.saiku.ossie.sql.OssieQueryException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * The output column names of a shelf query: each dimension is named {@code dataset.field} as the
 * query spells it, each metric by its name in the query. Rows are keyed by name, so two columns of
 * one name would silently lose one of them. {@code wide_table_semantics.md} Section 3.8.2: names MUST
 * be unique as strings and after identifier normalization, otherwise {@code E_NAME_COLLISION}, raised
 * only for a query that raises no other error.
 */
final class OutputNames {

    static final String E_NAME_COLLISION = "E_NAME_COLLISION";

    private OutputNames() {}

    /** The output column name of a dimension. */
    static String of(OssieQuery.FieldRef dimension) {
        return dimension.getDataset() + "." + dimension.getField();
    }

    /**
     * @throws OssieQueryException with {@link #E_NAME_COLLISION} naming every pair of output
     *     columns whose names are equal ignoring case
     */
    static void requireUnique(OssieQuery query) {
        List<String> names = new ArrayList<>();
        for (OssieQuery.FieldRef f : query.getRows()) names.add(of(f));
        for (OssieQuery.FieldRef f : query.getColumns()) names.add(of(f));
        for (OssieQuery.MetricRef m : query.getValues()) names.add(m.getMetric());
        Map<String, String> seen = new LinkedHashMap<>();
        List<String> collisions = new ArrayList<>();
        for (String name : names) {
            String previous = seen.putIfAbsent(name.toLowerCase(Locale.ROOT), name);
            if (previous != null) collisions.add("'" + previous + "' and '" + name + "'");
        }
        if (collisions.isEmpty()) return;
        throw new OssieQueryException(
                E_NAME_COLLISION,
                "Ossie query would return two output columns of one name: " + String.join(", ", collisions)
                        + "; output column names must be unique ignoring case, so select each dimension and"
                        + " metric once, and do not select a field and a metric that share a name");
    }
}
