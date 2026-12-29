/*
 *   Copyright 2026 Spicule Ltd
 *   Apache License, Version 2.0.
 */
package bi.saiku.ossie.sql.internal;

import java.util.ArrayList;
import java.util.List;
import org.apache.calcite.sql.SqlIdentifier;
import org.apache.calcite.sql.SqlNode;
import org.apache.calcite.sql.util.SqlBasicVisitor;

/** The columns of one dataset that a resolved expression reads, as {@code "dataset"."COLUMN"}. */
final class HomeColumns {

    private HomeColumns() {}

    /**
     * The columns of {@code dataset} that {@code node} reads, first occurrence order; null when it
     * reads any other identifier (a column of another dataset, or an unqualified name).
     */
    static List<String> of(SqlNode node, String dataset) {
        List<String> columns = new ArrayList<>();
        boolean[] readsOther = {false};
        node.accept(new SqlBasicVisitor<Void>() {
            @Override
            public Void visit(SqlIdentifier id) {
                if (id.isStar() || ResolvingShuttle.nullaryCall(id) != null) return null;
                if (id.names.size() == 2 && id.names.get(0).equalsIgnoreCase(dataset)) {
                    if (!columns.contains(id.names.get(1))) columns.add(id.names.get(1));
                } else {
                    readsOther[0] = true;
                }
                return null;
            }
        });
        return readsOther[0] ? null : List.copyOf(columns);
    }
}
