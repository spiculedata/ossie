/*
 *   Copyright 2026 Spicule Ltd
 *   Apache License, Version 2.0.
 */
package bi.saiku.ossie.sql.internal;

import bi.saiku.ossie.model.Relationship;
import bi.saiku.ossie.model.SemanticModel;
import java.util.ArrayList;
import java.util.List;
import org.apache.calcite.rel.type.RelDataType;

/** How {@link OssieAutoJoinRule} finds the relationship between two datasets and its key columns. */
final class RelationshipLinks {

    private RelationshipLinks() {}

    /** The dataset at the other end of {@code r} from {@code dataset}, or null when {@code r} does not join it. */
    static String otherEnd(Relationship r, String dataset) {
        if (r.getFrom() == null || r.getTo() == null || r.getFrom().equalsIgnoreCase(r.getTo())) return null;
        if (r.getFrom().equalsIgnoreCase(dataset)) return r.getTo();
        if (r.getTo().equalsIgnoreCase(dataset)) return r.getFrom();
        return null;
    }

    /**
     * Return the single Ossie relationship linking two datasets, or null when none exists.
     * Directional-agnostic: matches (from=A, to=B) OR (from=B, to=A), names case-insensitively
     * (the same matching {@link JoinGraph} plans with). With none the join stays Cartesian: the
     * shelf translator rejects unconnected datasets before planning, while hand-written SQL may
     * mean a cross join.
     *
     * @param hasUserJoin whether the query also has joins the user wrote, which the error message
     *     then mentions
     * @throws AmbiguousJoinException when more than one matches — better than silent wrong results
     */
    static Relationship pickRelationship(SemanticModel model, String left, String right, boolean hasUserJoin) {
        List<Relationship> matches = new ArrayList<>();
        for (Relationship r : model.getRelationships()) {
            if (r.getFrom() == null || r.getTo() == null) continue;
            if ((r.getFrom().equalsIgnoreCase(left) && r.getTo().equalsIgnoreCase(right))
                    || (r.getFrom().equalsIgnoreCase(right) && r.getTo().equalsIgnoreCase(left))) {
                matches.add(r);
            }
        }
        if (matches.isEmpty()) return null;
        if (matches.size() > 1) {
            List<String> names = new ArrayList<>();
            for (Relationship r : matches) names.add(r.getName());
            throw new OssieAutoJoinRule.AmbiguousJoinException(left, right, names, hasUserJoin);
        }
        return matches.get(0);
    }

    /**
     * The warehouse columns {@code datasetName}'s side of {@code relationship} joins on: the
     * relationship's from or to keys, which name fields in {@code 0.3.0.dev0} documents and are
     * mapped to source columns by {@link OssieSchema#joinKeyColumns}.
     */
    static List<String> keyColumns(OssieSchema schema, Relationship relationship, String datasetName) {
        boolean isFrom = relationship.getFrom().equalsIgnoreCase(datasetName);
        List<String> keys = isFrom ? relationship.getFromColumns() : relationship.getToColumns();
        return schema.joinKeyColumns(relationship, datasetName, keys);
    }

    /**
     * Never leave a relationship's datasets as a cross join because its keys can't be paired: the
     * schema rejects such a model up front, this re-checks the keys a condition is built from.
     */
    static void requirePairedKeys(Relationship relationship, List<String> oneSide, List<String> otherSide) {
        if (oneSide.size() == otherSide.size() && !oneSide.isEmpty()) return;
        RelationshipKeys.requirePaired(
                relationship,
                relationship.getFromColumns().size(),
                relationship.getToColumns().size());
        RelationshipKeys.requirePaired(relationship, oneSide.size(), otherSide.size());
    }

    /**
     * The ordinal of key column {@code columnName} in dataset {@code datasetName}'s row.
     *
     * @throws IllegalArgumentException when the dataset's source table has no such column: without
     *     the key the datasets would stay cross joined, which multiplies every value
     */
    static int keyOrdinal(Relationship relationship, String datasetName, RelDataType row, String columnName) {
        for (int i = 0; i < row.getFieldCount(); i++) {
            if (row.getFieldList().get(i).getName().equalsIgnoreCase(columnName)) return i;
        }
        throw new IllegalArgumentException("Ossie relationship '" + relationship.getName()
                + "' cannot be auto-joined: the source table of dataset '" + datasetName + "' has no column '"
                + columnName + "' (columns: " + row.getFieldNames() + ")");
    }
}
