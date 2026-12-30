/*
 *   Copyright 2026 Spicule Ltd
 *   Apache License, Version 2.0.
 */
package bi.saiku.ossie.sql;

import bi.saiku.ossie.sql.internal.Sql2026Shuttle;
import bi.saiku.ossie.sql.internal.Sql2026Text;
import java.util.Locale;
import org.apache.calcite.sql.SqlNode;

/**
 * Rewrites a portable {@code OSSIE_SQL_2026} expression (the top-level {@code sql} of a {@code
 * 0.3.0.dev0} document, after name resolution, or an {@code OSSIE_SQL_2026} dialect entry of a
 * {@code 0.2.0.dev0} document; see {@code PortableExpressions}) into
 * SQL that Calcite parses with its standard operator table and that keeps the Ossie meaning once
 * Calcite pushes it down to the target warehouse.
 *
 * <p>The rules come from Apache Ossie core-spec/expression_language.md and the non-normative
 * extensions/function_mappings.md:
 *
 * <ul>
 *   <li>{@code x / y} is true division: the dividend is multiplied by {@code 1.0}, which turns
 *       integer division into DECIMAL division, keeps DECIMAL division in DECIMAL and leaves DOUBLE
 *       as DOUBLE. The quotient's scale is whatever the warehouse's DECIMAL division gives (and,
 *       for values Calcite computes itself, Calcite's DECIMAL rules), so it is not exact for
 *       non-terminating quotients such as {@code 1 / 3}. On MySQL, whose DECIMAL quotient has only
 *       {@code div_precision_increment} (default 4) more places than the dividend, the factor is
 *       {@code 1.000000}, so quotients keep at least ten places. An {@code OssieEngine} connection allows
 *       38-digit DECIMALs ({@code OssieTypeSystem}) so the widened dividend of a BIGINT or wide
 *       DECIMAL does not overflow.
 *   <li>{@code ROUND(x[, d])} breaks ties half away from zero. On unknown engines it becomes the
 *       spec's equivalent {@code SIGN(x) * (FLOOR(y) + CASE WHEN y - FLOOR(y) >= 0.5 THEN 1 ELSE 0
 *       END) / f}. The pushdown dialects of Postgres, MySQL and DuckDB write a {@code ROUND} of a
 *       DOUBLE that way themselves, with its argument written once ({@code NumericUnparse}), and H2
 *       already rounds half away from zero, so on those engines {@code ROUND} is kept.
 *   <li>{@code GREATEST}/{@code LEAST} return NULL if any argument is NULL (SQL:2023 T054), as a
 *       {@code CASE} on every engine.
 *   <li>{@code DAYOFWEEK(d)}, {@code EXTRACT(DAYOFWEEK FROM d)} and {@code DATE_PART('dayofweek', d)} are the ISO day
 *       number (Monday 1 .. Sunday 7): {@code EXTRACT(ISODOW ...)}, or on MySQL a shift of its
 *       Sunday-first {@code DAYOFWEEK}. On {@link TargetEngine#OTHER} it is rejected, because no
 *       form is portable across unknown engines. Other {@code DATE_PART} parts become
 *       {@code EXTRACT}.
 *   <li>{@code DATE_TRUNC(part, d)} becomes Calcite's {@code FLOOR(d TO unit)}, which each pushdown
 *       dialect prints as the warehouse's truncation, with weeks starting on Monday; MySQL's
 *       quarter is built from the year's start, and {@code week} is rejected on {@link
 *       TargetEngine#OTHER}. Parts other than year, quarter, month, week, day, hour, minute and
 *       second are rejected.
 *   <li>{@code DATEDIFF(part, start, end)} counts {@code part} boundaries crossed, computed from
 *       calendar components (years, quarters, months) or a Julian day number (weeks, days and
 *       smaller parts), so no engine-specific date difference function is needed.
 * </ul>
 *
 * <p>Arguments of the expanded forms ({@code ROUND}, {@code GREATEST}, {@code LEAST},
 * {@code DATEDIFF}) are evaluated more than once; that matters only for a non-deterministic
 * argument such as {@code RANDOM()}. Default NULL placement in {@code ORDER BY} is not an
 * expression rewrite: it is honoured by the pushdown dialect (see {@code OssieSqlDialects}) for
 * {@code 0.3.0.dev0} documents.
 *
 * <p>Legacy {@code dialects: [{dialect: ANSI_SQL}]} expressions are not portable Ossie SQL and must
 * not be passed here; callers keep sending them to Calcite verbatim.
 */
public final class OssieSql2026Rewriter {

    /** Warehouse the rewritten expression will be pushed down to. */
    public enum TargetEngine {
        POSTGRES,
        DUCKDB,
        MYSQL,
        H2,
        OTHER;

        /** Best-effort detection from a JDBC URL; {@link #OTHER} when unknown or null. */
        public static TargetEngine fromJdbcUrl(String jdbcUrl) {
            if (jdbcUrl == null) return OTHER;
            String u = jdbcUrl.toLowerCase(Locale.ROOT);
            if (u.startsWith("jdbc:postgresql:")) return POSTGRES;
            if (u.startsWith("jdbc:duckdb:") || u.startsWith("jdbc:quack")) return DUCKDB;
            if (u.startsWith("jdbc:mysql:") || u.startsWith("jdbc:mariadb:")) return MYSQL;
            if (u.startsWith("jdbc:h2:")) return H2;
            return OTHER;
        }
    }

    private OssieSql2026Rewriter() {}

    /**
     * Rewrite one portable expression for {@code engine}.
     *
     * @throws IllegalArgumentException when the expression does not parse, or uses a construct
     *     with fixed Ossie semantics in an unsupported form (for example an unknown DATEDIFF part,
     *     or DAYOFWEEK on {@link TargetEngine#OTHER})
     */
    public static String rewrite(String expression, TargetEngine engine) {
        if (expression == null || expression.isBlank()) {
            throw new IllegalArgumentException("OSSIE_SQL_2026 expression is empty");
        }
        TargetEngine target = engine == null ? TargetEngine.OTHER : engine;
        SqlNode parsed = Sql2026Text.parse(Sql2026Text.quoteDateDiffPart(expression));
        SqlNode rewritten = parsed.accept(new Sql2026Shuttle(target));
        return Sql2026Text.unparse(rewritten);
    }
}
