/*
 *   Copyright 2026 Spicule Ltd
 *   Apache License, Version 2.0.
 */
package bi.saiku.ossie.sql.internal;

import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;
import org.apache.calcite.jdbc.CalcitePrepare;
import org.apache.calcite.jdbc.CalciteSchema;
import org.apache.calcite.runtime.Hook;
import org.apache.calcite.sql2rel.SqlToRelConverter;
import org.apache.calcite.util.Holder;

/**
 * Keeps IN lists as predicates on connections that hold an Ossie schema, however long the list.
 *
 * <p>By default Calcite converts an IN list of {@value SqlToRelConverter#DEFAULT_IN_SUB_QUERY_THRESHOLD}
 * or more values into a join with a {@code VALUES} relation, and its JDBC adapter pushes that join
 * to the warehouse. On a {@code CHAR(n)} column the values are padded to the column's width, and
 * Postgres types a {@code VALUES} column of string literals as {@code text}, then compares the
 * {@code CHAR} column with it as text, without its padding: no value matches, and NOT IN matches
 * every row. As a predicate the list becomes one {@code IN (...)} (a search argument) in the pushed
 * SQL, where Postgres reads each literal as the column's type, as every warehouse does.
 *
 * <p>Calcite has no connection property for the threshold, so this sets it through the global
 * {@link Hook#SQL2REL_CONVERTER_CONFIG_BUILDER}, only for statements prepared on a connection whose
 * root schema holds an {@link OssieSchema} or {@link ModelTablesJdbcSchema}; other Calcite
 * connections in the same JVM keep the default.
 */
final class InListConversion {

    private static final AtomicBoolean INSTALLED = new AtomicBoolean();

    private InListConversion() {}

    /** Registers the hook once per JVM. */
    static void install() {
        if (!INSTALLED.compareAndSet(false, true)) return;
        Hook.SQL2REL_CONVERTER_CONFIG_BUILDER.add((Consumer<Holder<SqlToRelConverter.Config>>) config -> {
            if (preparingOnOssieConnection()) {
                config.set(config.get().withInSubQueryThreshold(Integer.MAX_VALUE));
            }
        });
    }

    /** Whether the statement Calcite is preparing on this thread is on a connection with an Ossie schema. */
    private static boolean preparingOnOssieConnection() {
        CalcitePrepare.Context context = CalcitePrepare.Dummy.peek();
        if (context == null) return false;
        return holdsOssieSchema(context.getRootSchema());
    }

    /** Whether {@code schema} holds an Ossie schema, at any depth. */
    static boolean holdsOssieSchema(CalciteSchema schema) {
        return schema.getSubSchemaMap().values().stream()
                .anyMatch(s -> s.schema instanceof OssieSchema
                        || s.schema instanceof ModelTablesJdbcSchema
                        || holdsOssieSchema(s));
    }
}
