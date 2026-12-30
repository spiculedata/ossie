/*
 *   Copyright 2026 Spicule Ltd
 *   Apache License, Version 2.0.
 */
package bi.saiku.ossie.sql.internal;

import bi.saiku.ossie.sql.OssieSql2026Rewriter.TargetEngine;
import bi.saiku.ossie.sql.internal.ArithmeticUnparse.Style;
import java.sql.DatabaseMetaData;
import java.util.ArrayList;
import java.util.List;
import java.util.function.UnaryOperator;
import org.apache.calcite.config.NullCollation;
import org.apache.calcite.rel.type.RelDataType;
import org.apache.calcite.rel.type.RelDataTypeSystem;
import org.apache.calcite.rex.RexCall;
import org.apache.calcite.rex.RexNode;
import org.apache.calcite.sql.SqlBasicTypeNameSpec;
import org.apache.calcite.sql.SqlCall;
import org.apache.calcite.sql.SqlDataTypeSpec;
import org.apache.calcite.sql.SqlDialect;
import org.apache.calcite.sql.SqlDialectFactory;
import org.apache.calcite.sql.SqlDialectFactoryImpl;
import org.apache.calcite.sql.SqlDialects;
import org.apache.calcite.sql.SqlDynamicParam;
import org.apache.calcite.sql.SqlKind;
import org.apache.calcite.sql.SqlNode;
import org.apache.calcite.sql.SqlWriter;
import org.apache.calcite.sql.dialect.H2SqlDialect;
import org.apache.calcite.sql.dialect.PostgresqlSqlDialect;
import org.apache.calcite.sql.fun.SqlStdOperatorTable;
import org.apache.calcite.sql.parser.SqlParserPos;
import org.apache.calcite.sql.type.SqlTypeName;
import org.apache.calcite.sql.type.SqlTypeUtil;
import org.checkerframework.checker.nullness.qual.Nullable;

/**
 * Pushdown dialects that tell Calcite each warehouse's real native NULL ordering, so that Calcite
 * emits {@code NULLS FIRST}/{@code NULLS LAST} (or MySQL's leading {@code IS NULL} key) wherever
 * the native placement differs from Ossie's default: NULLS LAST for ASC and NULLS FIRST for DESC
 * (core-spec/expression_language.md, "Window ORDER BY NULL Placement"). That default is also
 * Calcite's own ({@code defaultNullCollation=HIGH}), so sorts written without a clause carry the
 * Ossie placement into planning.
 *
 * <ul>
 *   <li>DuckDB sorts NULLs last in both directions (function_mappings.md, "NULL Ordering Defaults
 *       by Engine"). It is otherwise reached through Calcite's Postgres dialect, which assumes
 *       Postgres's NULLS FIRST for DESC and so omits the clause.
 *   <li>H2 sorts NULLs low (first for ASC, last for DESC) unless DEFAULT_NULL_ORDERING is changed;
 *       Calcite's stock H2 dialect assumes high.
 *   <li>Postgres and MySQL: Calcite's stock dialects already describe them correctly.
 * </ul>
 *
 * <p>MySQL and MariaDB ({@code jdbc:mysql:}, {@code jdbc:mariadb:}) use {@link
 * OssieMysqlSqlDialect} for documents of every version: Calcite's MySQL dialect with string
 * literals escaped the way MySQL reads them (backslashes included) and {@code ||} written as
 * {@code CONCAT}, with MySQL's type system.
 *
 * <p>The dialects built here also allow 38-digit DECIMAL casts ({@link OssieTypeSystem}): Calcite
 * caps every DECIMAL cast it unparses at the dialect's limit, 19 digits by default, so the widened
 * dividend of an OSSIE_SQL_2026 true division of a BIGINT would otherwise overflow on the
 * warehouse. MySQL's stock dialect already allows 65 digits.
 *
 * <p>An unrecognised warehouse ({@link TargetEngine#OTHER}: Snowflake, Redshift, SQL Server,
 * Oracle…) keeps the dialect Calcite's auto-detection picks, with string literals that no engine
 * can misread ({@link UnrecognisedWarehouse}), rebuilt with a type system that allows
 * 38-digit DECIMALs ({@link #widened}), so the casts of a rewritten {@code ROUND(a / b, 2)} or
 * {@code bigint / b} are not capped at 19 digits and overflow on the warehouse.
 *
 * <p>The other dialects are used for {@code 0.3.0.dev0} documents only ({@link
 * PortableExpressions#usesOssieSemantics}), where every expression is OSSIE_SQL_2026. A legacy
 * document of any version keeps the dialects it had before (Calcite's Postgres dialect for DuckDB,
 * Calcite's auto-detection otherwise) and its SQL pushes down unchanged, MySQL's string literals,
 * {@code LIKE}, the string operations of {@link WarehouseStrings} and the numeric forms of {@link
 * NumericUnparse} apart, except that their
 * DECIMAL casts allow 38 digits, as the {@link OssieTypeSystem} every connection uses derives them
 * (an AVG is cast to a 38-digit DECIMAL), so a warehouse DECIMAL column wider than 19 digits is
 * never cast narrower than its type ({@link WarehouseDecimals}).
 *
 * <p>On Postgres, H2 and MySQL, for documents of every version, a {@code LIKE} without {@code
 * ESCAPE} is written with {@code ESCAPE ''} ({@link LikeEscapeUnparse}): those warehouses read a
 * backslash in the pattern as an escape by default, where Calcite's {@code LIKE} has no escape
 * character. DuckDB has none by default either.
 *
 * <p>For documents of every version, the DuckDB, H2, Postgres and MySQL dialects write the date
 * parts whose numbering the warehouse reads differently ({@code EXTRACT(DOW)}, and {@code
 * EXTRACT(WEEK)} on H2 and MySQL) so they return Calcite's value ({@link DatePartUnparse}).
 *
 * <p>On DuckDB, H2, Postgres and MySQL, for documents of every version, {@code ^} (bitwise XOR),
 * integer division and division by zero are written so the warehouse gives Calcite's value or an
 * error ({@link ArithmeticUnparse}), {@link #LEGACY_DUCKDB} included.
 *
 * <p>On every warehouse, for documents of every version, string operations whose native result
 * differs from Calcite's are written so that the warehouse returns Calcite's value or fails ({@link
 * WarehouseStrings}); on MySQL and H2 a character column compared with a number or a date keeps its
 * cast ({@link StringCastGuard#allowsImplicitCoercion}).
 */
public final class OssieSqlDialects {

    /** Calcite's Postgres type system with 38-digit DECIMALs. */
    private static final RelDataTypeSystem POSTGRES_TYPES =
            OssieTypeSystem.wideDecimals(PostgresqlSqlDialect.POSTGRESQL_TYPE_SYSTEM);

    /** Calcite's default type system with 38-digit DECIMALs, for the legacy H2 dialect. */
    private static final RelDataTypeSystem LEGACY_H2_TYPES = OssieTypeSystem.wideDecimals(RelDataTypeSystem.DEFAULT);

    /**
     * Legacy documents on DuckDB: Calcite's Postgres dialect, with 38-digit DECIMAL casts, so the
     * DECIMAL the Ossie type system derives (an AVG's) is never cast narrower (#35), and told that
     * DuckDB sorts NULLs last in both directions so that a {@code DESC} sort keeps Calcite's NULLS
     * FIRST (#53); {@code EXTRACT(DOW)} written as Calcite's Sunday-first day number ({@link
     * DatePartUnparse}, #36); {@code FLOOR(d TO WEEK)} starting weeks on Sunday as Calcite does
     * ({@link WeekStart}, #49); {@code ^}, integer division and division by zero as {@link
     * ArithmeticUnparse} writes them, and DuckDB's unsigned types in casts (#44); the string
     * semantics of {@link WarehouseStrings} (#38); {@code SIMILAR TO} as a regular expression with
     * Calcite's meaning ({@link SimilarToUnparse}, #52).
     */
    public static final SqlDialect LEGACY_DUCKDB =
            new PostgresqlSqlDialect(PostgresqlSqlDialect.DEFAULT_CONTEXT
                    .withNullCollation(NullCollation.LAST)
                    .withDataTypeSystem(POSTGRES_TYPES)) {
                @Override
                public RexNode prepareUnparse(RexNode rex) {
                    return duckDbNumeric(super.prepareUnparse(rex), other -> {
                        RexNode prepared = DatetimeFloorUnparse.duckDbWeekPrepare(WeekStart.prepare(
                                TargetEngine.DUCKDB, MillisecondTruncation.prepare(TargetEngine.DUCKDB, other)));
                        return ArithmeticUnparse.prepare(
                                WarehouseStrings.prepare(prepared, TargetEngine.DUCKDB), Style.DUCKDB);
                    });
                }

                @Override
                public @Nullable SqlNode getCastSpec(RelDataType type) {
                    SqlNode unsigned = DuckDbUnsignedColumns.castSpec(type);
                    return unsigned != null ? unsigned : duckDbCastSpec(type, super.getCastSpec(type));
                }

                @Override
                public void unparseCall(SqlWriter writer, SqlCall call, int leftPrec, int rightPrec) {
                    if (WarehouseStrings.unparse(writer, call, leftPrec, rightPrec, TargetEngine.DUCKDB)) return;
                    if (ArithmeticUnparse.unparse(writer, call, leftPrec, rightPrec, Style.DUCKDB)) return;
                    if (DatePartUnparse.postgresOrDuckDb(writer, call)) return;
                    if (SimilarToUnparse.unparse(writer, call, leftPrec, rightPrec, SimilarToUnparse.Flavor.RE2))
                        return;
                    super.unparseCall(writer, call, leftPrec, rightPrec);
                }
            };

    /**
     * DuckDB: Postgres syntax (no CHARACTER SET on casts), NULLs last in both directions; {@code
     * FLOOR(d TO unit)} of a DATE or TIMESTAMP as {@code time_bucket}, which keeps the operand's type
     * ({@link DatetimeFloorUnparse}).
     */
    public static final SqlDialect DUCKDB =
            new PostgresqlSqlDialect(PostgresqlSqlDialect.DEFAULT_CONTEXT
                    .withNullCollation(NullCollation.LAST)
                    .withDataTypeSystem(POSTGRES_TYPES)) {
                @Override
                public RexNode prepareUnparse(RexNode rex) {
                    return duckDbNumeric(super.prepareUnparse(rex), other -> {
                        RexNode prepared = DatetimeFloorUnparse.duckDbPrepare(WeekStart.prepare(
                                TargetEngine.DUCKDB, MillisecondTruncation.prepare(TargetEngine.DUCKDB, other)));
                        return ArithmeticUnparse.prepare(
                                WarehouseStrings.prepare(prepared, TargetEngine.DUCKDB), Style.DUCKDB);
                    });
                }

                @Override
                public @Nullable SqlNode getCastSpec(RelDataType type) {
                    SqlNode unsigned = DuckDbUnsignedColumns.castSpec(type);
                    return unsigned != null ? unsigned : duckDbCastSpec(type, super.getCastSpec(type));
                }

                @Override
                public void unparseCall(SqlWriter writer, SqlCall call, int leftPrec, int rightPrec) {
                    if (WarehouseStrings.unparse(writer, call, leftPrec, rightPrec, TargetEngine.DUCKDB)) return;
                    if (ArithmeticUnparse.unparse(writer, call, leftPrec, rightPrec, Style.DUCKDB)) return;
                    if (DatePartUnparse.postgresOrDuckDb(writer, call)) return;
                    if (SimilarToUnparse.unparse(writer, call, leftPrec, rightPrec, SimilarToUnparse.Flavor.RE2))
                        return;
                    super.unparseCall(writer, call, leftPrec, rightPrec);
                }
            };

    /**
     * DuckDB's {@code TIME} takes no precision ({@code CAST(t AS TIME(0))} is a syntax error), so a
     * cast to TIME is written without one; a narrowing cast is truncated before it ({@link
     * MillisecondTruncation}).
     */
    private static SqlNode duckDbCastSpec(RelDataType type, SqlNode stock) {
        if (type.getSqlTypeName() != SqlTypeName.TIME) return stock;
        return new SqlDataTypeSpec(new SqlBasicTypeNameSpec(SqlTypeName.TIME, SqlParserPos.ZERO), SqlParserPos.ZERO);
    }

    /**
     * H2 with its default DEFAULT_NULL_ORDERING=LOW; {@code FLOOR(d TO unit)} as H2's DATE_TRUNC; a
     * bind parameter in a select list cast to VARCHAR ({@link #castSelectedParameter}); window
     * functions run on H2 (Calcite's stock H2 dialect evaluates them itself, and its casts of the
     * DECIMAL rows H2 returns drop places: a windowed {@code SUM(d / 3)} of 0.02 was 0.0066666666666).
     */
    public static final SqlDialect H2 =
            new H2SqlDialect(H2SqlDialect.DEFAULT_CONTEXT
                    .withNullCollation(NullCollation.LOW)
                    .withDataTypeSystem(OssieTypeSystem.INSTANCE)) {
                @Override
                public RexNode prepareUnparse(RexNode rex) {
                    return ArithmeticUnparse.prepare(
                            WarehouseStrings.prepare(
                                    WeekStart.prepare(
                                            TargetEngine.H2,
                                            MillisecondTruncation.prepare(
                                                    TargetEngine.H2,
                                                    NumericUnparse.h2Prepare(super.prepareUnparse(rex)))),
                                    TargetEngine.H2),
                            Style.H2);
                }

                @Override
                public boolean supportsImplicitTypeCoercion(RexCall call) {
                    return !keepsCast(call) && WarehouseStrings.allowsImplicitCoercion(call);
                }

                @Override
                public boolean supportsWindowFunctions() {
                    return true;
                }

                @Override
                public void unparseCall(SqlWriter writer, SqlCall call, int leftPrec, int rightPrec) {
                    if (DatetimeFloorUnparse.h2(writer, call)) return;
                    if (DatePartUnparse.h2(writer, call)) return;
                    if (WarehouseStrings.unparse(writer, call, leftPrec, rightPrec, TargetEngine.H2)) return;
                    if (LikeEscapeUnparse.withNoEscape(writer, call, leftPrec, rightPrec)) return;
                    if (ArithmeticUnparse.unparse(writer, call, leftPrec, rightPrec, Style.H2)) return;
                    super.unparseCall(writer, castSelectedParameter(call), leftPrec, rightPrec);
                }
            };

    private OssieSqlDialects() {}

    /**
     * Whether a {@code CAST} of text must stay in pushed-down SQL even where the warehouse would
     * coerce the text itself: a cast to DATE, TIME or TIMESTAMP. Calcite otherwise drops the
     * {@code CAST} from a comparison, and H2 and MySQL then compare the text with the datetime value
     * as text, so {@code CAST(s AS TIMESTAMP) = TIMESTAMP '2024-01-01 10:00:00'} missed {@code
     * '2024-01-01 10:00:00.123'} and MySQL matched no {@code TIME} at all.
     */
    static boolean keepsCast(RexCall call) {
        return SqlTypeUtil.isDatetime(call.getType());
    }

    /**
     * {@code rest} with DuckDB's numeric forms ({@link NumericUnparse}) before it. A DECIMAL quotient is
     * computed exactly, NULL for a zero divisor, and is guarded against division by zero ({@link
     * DivisionGuard#guardQuotient}); a call that has no numeric form goes on to {@code rest}.
     */
    private static RexNode duckDbNumeric(RexNode original, UnaryOperator<RexNode> rest) {
        RexNode rex = DuckDbWorkingScale.widen(WindowAverage.unrounded(original));
        RexNode numeric = NumericUnparse.duckDbPrepare(rex);
        if (numeric == rex) return rest.apply(rex);
        return rex.getKind() == SqlKind.DIVIDE ? DivisionGuard.guardQuotient((RexCall) rex, numeric) : numeric;
    }

    /**
     * Dialect factory for a warehouse JDBC URL (engine detected by {@link TargetEngine#fromJdbcUrl})
     * and the Ossie document version it serves.
     */
    public static SqlDialectFactory forJdbcUrl(String jdbcUrl, String documentVersion) {
        TargetEngine engine = TargetEngine.fromJdbcUrl(jdbcUrl);
        if (!PortableExpressions.usesOssieSemantics(documentVersion)) {
            return switch (engine) {
                case DUCKDB -> metaData -> LEGACY_DUCKDB;
                case MYSQL -> OssieMysqlSqlDialect::create;
                case POSTGRES -> OssieSqlDialects::legacyPostgres;
                case H2 -> OssieSqlDialects::legacyH2;
                case OTHER -> metaData -> widened(UnrecognisedWarehouse.dialect(metaData), metaData);
            };
        }
        return switch (engine) {
            case DUCKDB -> metaData -> DUCKDB;
            case H2 -> metaData -> H2;
            case POSTGRES -> OssieSqlDialects::postgres;
            case MYSQL -> OssieMysqlSqlDialect::create;
            case OTHER -> metaData -> widened(UnrecognisedWarehouse.dialect(metaData), metaData);
        };
    }

    /**
     * {@code dialect} rebuilt through its {@code (Context)} constructor with DECIMAL precision of at
     * least 38 digits, keeping its syntax. A dialect that already allows 38 digits is returned as is.
     *
     * @throws IllegalStateException when the dialect class cannot be rebuilt; pushing down with its
     *     19-digit cap would make OSSIE_SQL_2026 division overflow on the warehouse
     */
    static SqlDialect widened(SqlDialect dialect, DatabaseMetaData metaData) {
        RelDataTypeSystem types = dialect.getTypeSystem();
        if (types.getMaxPrecision(SqlTypeName.DECIMAL) >= OssieTypeSystem.MAX_DECIMAL_PRECISION) return dialect;
        SqlDialect.Context context = SqlDialects.createContext(metaData)
                .withNullCollation(dialect.getNullCollation())
                .withDataTypeSystem(OssieTypeSystem.wideDecimals(types));
        try {
            return dialect.getClass().getConstructor(SqlDialect.Context.class).newInstance(context);
        } catch (ReflectiveOperationException e) {
            throw new IllegalStateException(
                    "Cannot allow 38-digit DECIMALs in pushdown dialect "
                            + dialect.getClass().getName()
                            + "; OSSIE_SQL_2026 division would overflow on this warehouse",
                    e);
        }
    }

    /**
     * {@code call} with its value written as {@code CAST(? AS VARCHAR)} when it is {@code ? AS alias},
     * a bind parameter in a select list; otherwise {@code call} itself.
     *
     * <p>When a filter keeps a single value of a dimension, Calcite projects the filter's bind
     * parameter in place of the dimension's column. H2 cannot infer a type for a bare parameter in a
     * select list that is combined with another (the branches of a wide-table UNION ALL) and rejects
     * the statement. Every parameter a shelf query binds is a character value ({@link
     * FilterParameters}), so VARCHAR, without a length that could reject a long value, is its type.
     */
    static SqlCall castSelectedParameter(SqlCall call) {
        if (call.getKind() != SqlKind.AS || !(call.operand(0) instanceof SqlDynamicParam parameter)) return call;
        SqlParserPos pos = parameter.getParserPosition();
        SqlDataTypeSpec varchar = new SqlDataTypeSpec(new SqlBasicTypeNameSpec(SqlTypeName.VARCHAR, pos), pos);
        List<SqlNode> operands = new ArrayList<>(call.getOperandList());
        operands.set(0, SqlStdOperatorTable.CAST.createCall(pos, parameter, varchar));
        return call.getOperator().createCall(call.getFunctionQuantifier(), call.getParserPosition(), operands);
    }

    /**
     * What Calcite's auto-detection builds for Postgres, with 38-digit DECIMAL casts, {@code LIKE}
     * written without a default escape ({@link LikeEscapeUnparse}) and the numeric forms of {@link
     * NumericUnparse}.
     */
    public static SqlDialect postgres(DatabaseMetaData metaData) {
        return postgresNoLikeEscape(SqlDialects.createContext(metaData).withDataTypeSystem(POSTGRES_TYPES));
    }

    /**
     * Legacy documents on Postgres: what Calcite's auto-detection builds ({@link
     * SqlDialectFactoryImpl}), with 38-digit DECIMAL casts and {@code LIKE} written without a default
     * escape.
     */
    static SqlDialect legacyPostgres(DatabaseMetaData metaData) {
        return postgresNoLikeEscape(SqlDialects.createContext(metaData).withDataTypeSystem(POSTGRES_TYPES));
    }

    /**
     * Legacy documents on H2: what Calcite's auto-detection builds ({@link SqlDialectFactoryImpl}),
     * with 38-digit DECIMAL casts and {@code LIKE} written without a default escape.
     */
    static SqlDialect legacyH2(DatabaseMetaData metaData) {
        return new H2SqlDialect(SqlDialects.createContext(metaData).withDataTypeSystem(LEGACY_H2_TYPES)) {
            @Override
            public RexNode prepareUnparse(RexNode rex) {
                return ArithmeticUnparse.prepare(
                        WarehouseStrings.prepare(
                                MillisecondTruncation.prepare(
                                        TargetEngine.H2, NumericUnparse.h2Prepare(super.prepareUnparse(rex))),
                                TargetEngine.H2),
                        Style.H2);
            }

            @Override
            public boolean supportsImplicitTypeCoercion(RexCall call) {
                return !keepsCast(call) && WarehouseStrings.allowsImplicitCoercion(call);
            }

            @Override
            public boolean supportsWindowFunctions() {
                return true;
            }

            @Override
            public void unparseCall(SqlWriter writer, SqlCall call, int leftPrec, int rightPrec) {
                if (DatePartUnparse.h2(writer, call)) return;
                if (WarehouseStrings.unparse(writer, call, leftPrec, rightPrec, TargetEngine.H2)) return;
                if (LikeEscapeUnparse.withNoEscape(writer, call, leftPrec, rightPrec)) return;
                if (ArithmeticUnparse.unparse(writer, call, leftPrec, rightPrec, Style.H2)) return;
                super.unparseCall(writer, call, leftPrec, rightPrec);
            }
        };
    }

    static SqlDialect postgresNoLikeEscape(SqlDialect.Context context) {
        return new PostgresqlSqlDialect(context) {
            @Override
            public RexNode prepareUnparse(RexNode rex) {
                return WarehouseStrings.prepare(
                        WeekStart.prepare(
                                TargetEngine.POSTGRES,
                                MillisecondTruncation.prepare(
                                        TargetEngine.POSTGRES,
                                        NumericUnparse.postgresPrepare(super.prepareUnparse(rex)))),
                        TargetEngine.POSTGRES);
            }

            @Override
            public void unparseCall(SqlWriter writer, SqlCall call, int leftPrec, int rightPrec) {
                if (DatePartUnparse.postgresOrDuckDb(writer, call)) return;
                if (LikeEscapeUnparse.withNoEscape(writer, call, leftPrec, rightPrec)) return;
                if (ArithmeticUnparse.unparse(writer, call, leftPrec, rightPrec, Style.POSTGRES)) return;
                if (SimilarToUnparse.unparse(writer, call, leftPrec, rightPrec, SimilarToUnparse.Flavor.POSTGRES))
                    return;
                super.unparseCall(writer, call, leftPrec, rightPrec);
            }
        };
    }
}
