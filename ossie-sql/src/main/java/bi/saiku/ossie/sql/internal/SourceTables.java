/*
 *   Copyright 2026 Spicule Ltd
 *   Apache License, Version 2.0.
 */
package bi.saiku.ossie.sql.internal;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import org.apache.calcite.adapter.jdbc.JdbcSchema;
import org.apache.calcite.schema.Table;
import org.apache.calcite.schema.lookup.LikePattern;
import org.apache.calcite.schema.lookup.Lookup;

/**
 * Resolves warehouse source tables against one {@link JdbcSchema}, once per name. Every catalog
 * lookup is a round trip to the warehouse ({@code getTables}, and {@code getColumns} when a new
 * table's row type is read), so one {@link OssieSchema} resolves each source table a single time
 * and shares the resulting table between its dataset, metric and relationship tables. Only the
 * model's own source tables are ever asked for, so the cache is bounded by the model.
 */
final class SourceTables {

    private final JdbcSchema jdbcSchema;
    private final ConcurrentMap<String, Optional<Table>> resolved = new ConcurrentHashMap<>();

    SourceTables(JdbcSchema jdbcSchema) {
        this.jdbcSchema = jdbcSchema;
    }

    /**
     * The warehouse table named {@code sourceTable}: an exact match, else the one whose name
     * matches ignoring case (warehouses differ in how they fold unquoted names). Null when there
     * is none.
     *
     * @throws IllegalStateException when there is no exact match and several tables match ignoring
     *     case (tables {@code tq} and {@code "TQ"} for {@code Tq}): reading either would be a guess
     */
    Table find(String sourceTable) {
        if (sourceTable == null) return null;
        return resolved.computeIfAbsent(sourceTable, this::lookUp).orElse(null);
    }

    private Optional<Table> lookUp(String sourceTable) {
        Lookup<Table> tables = jdbcSchema.tables();
        Table exact = tables.get(sourceTable);
        if (exact != null) return Optional.of(exact);
        List<String> ignoringCase = new ArrayList<>();
        for (String name : tables.getNames(LikePattern.any())) {
            if (name.equalsIgnoreCase(sourceTable) && !ignoringCase.contains(name)) ignoringCase.add(name);
        }
        if (ignoringCase.size() > 1) {
            throw new IllegalStateException("Ossie source table '" + sourceTable + "' matches the warehouse tables "
                    + ignoringCase + " ignoring case and none exactly; write the table name with its exact case");
        }
        return ignoringCase.isEmpty() ? Optional.empty() : Optional.ofNullable(tables.get(ignoringCase.get(0)));
    }
}
