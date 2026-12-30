/*
 *   Copyright 2026 Spicule Ltd
 *   Apache License, Version 2.0.
 */
package bi.saiku.ossie.sql.internal;

import bi.saiku.ossie.sql.OssieSql2026Rewriter.TargetEngine;
import java.sql.Connection;
import java.sql.DatabaseMetaData;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import org.apache.calcite.rel.type.RelDataType;
import org.apache.calcite.rex.RexCall;
import org.apache.calcite.rex.RexNode;
import org.apache.calcite.sql.SqlAbstractDateTimeLiteral;
import org.apache.calcite.sql.SqlAlienSystemTypeNameSpec;
import org.apache.calcite.sql.SqlBasicTypeNameSpec;
import org.apache.calcite.sql.SqlCall;
import org.apache.calcite.sql.SqlDataTypeSpec;
import org.apache.calcite.sql.SqlDialect;
import org.apache.calcite.sql.SqlDialects;
import org.apache.calcite.sql.SqlIdentifier;
import org.apache.calcite.sql.SqlKind;
import org.apache.calcite.sql.SqlNode;
import org.apache.calcite.sql.SqlNodeList;
import org.apache.calcite.sql.SqlSelect;
import org.apache.calcite.sql.SqlTimeLiteral;
import org.apache.calcite.sql.SqlWriter;
import org.apache.calcite.sql.dialect.MysqlSqlDialect;
import org.apache.calcite.sql.fun.SqlLibraryOperators;
import org.apache.calcite.sql.fun.SqlStdOperatorTable;
import org.apache.calcite.sql.parser.SqlParserPos;
import org.apache.calcite.sql.type.SqlTypeName;
import org.checkerframework.checker.nullness.qual.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Calcite's MySQL dialect with string literals and string concatenation written the way MySQL reads
 * them.
 *
 * <p>Calcite's dialect only doubles single quotes. Unless the server runs with the {@code
 * NO_BACKSLASH_ESCAPES} sql_mode, MySQL and MariaDB also read a backslash inside a string literal
 * as an escape character, so a value containing a backslash would reach the warehouse changed.
 * This dialect therefore also writes a backslash as {@code \\} and U+0000 as {@code \0}.
 *
 * <p>The sql_mode is read once, when Calcite builds the dialect for a schema ({@link
 * #create(DatabaseMetaData)}). When it includes {@code NO_BACKSLASH_ESCAPES}, only quotes are
 * doubled. When it cannot be read, backslash escaping (MySQL's default) is assumed. Connections are
 * expected to share the server's sql_mode; a session that changes it afterwards is not detected.
 *
 * <p>Escaping also assumes the JDBC connection's {@code characterEncoding} matches the server's
 * {@code character_set_client} (Connector/J keeps them in step by default), so the server reads
 * each escaped character as the one written.
 *
 * <p>String concatenation {@code a || b || c} is written as {@code CONCAT(a, b, c)}. Under MySQL's
 * default sql_mode {@code ||} is logical OR (it concatenates only with {@code PIPES_AS_CONCAT} or
 * {@code ANSI}), so the query would return 0 or 1; {@code CONCAT} concatenates in every sql_mode
 * and, like standard {@code ||}, returns NULL when any operand is NULL.
 *
 * <p>For the same reason a {@code LIKE} without {@code ESCAPE} is written with {@code ESCAPE ''}
 * ({@link LikeEscapeUnparse}): MySQL's default {@code LIKE} escape is a backslash. With {@code
 * NO_BACKSLASH_ESCAPES} it has none (and rejects {@code ESCAPE ''}), so the {@code LIKE} is left as
 * is.
 *
 * <p>In a grouped query, a {@code NULLS} placement emulated as {@code ORDER BY expr IS NULL} over a
 * GROUP BY expression is written {@code MIN(expr) IS NULL} ({@link MysqlGroupedNullOrdering}):
 * with {@code only_full_group_by} MySQL rejects the expression itself.
 *
 * <p>A time literal is written as {@code CAST('hh:mm:ss.fff' AS TIME(6))}. MySQL (checked with
 * 8.4) matches no row for an {@code IN} list of two or more {@code TIME} literals whose fractional
 * precision differs from the column's ({@code t IN (TIME '00:00:00.000', TIME '23:59:59.000')} on a
 * {@code TIME} or {@code TIME(6)} column), and {@code NOT IN} then matches every row. A {@code
 * TIME(6)} value matches on every column precision, and compares the same as the literal
 * elsewhere.
 */
public final class OssieMysqlSqlDialect extends MysqlSqlDialect {

    private static final Logger log = LoggerFactory.getLogger(OssieMysqlSqlDialect.class);

    private static final String NO_BACKSLASH_ESCAPES = "NO_BACKSLASH_ESCAPES";

    private final boolean backslashEscapes;

    private OssieMysqlSqlDialect(SqlDialect.Context context, boolean backslashEscapes) {
        super(context);
        this.backslashEscapes = backslashEscapes;
    }

    /** The dialect for a MySQL or MariaDB server, reading its sql_mode through {@code metaData}. */
    public static OssieMysqlSqlDialect create(DatabaseMetaData metaData) {
        return create(metaData, backslashEscapes(metaData));
    }

    /**
     * The dialect for a MySQL or MariaDB server.
     *
     * @param backslashEscapes whether the server reads backslashes in string literals as escapes
     *     (true unless its sql_mode includes {@code NO_BACKSLASH_ESCAPES})
     */
    static OssieMysqlSqlDialect create(DatabaseMetaData metaData, boolean backslashEscapes) {
        SqlDialect.Context context =
                SqlDialects.createContext(metaData).withDataTypeSystem(MysqlSqlDialect.MYSQL_TYPE_SYSTEM);
        return new OssieMysqlSqlDialect(context, backslashEscapes);
    }

    /** Whether a server with this sql_mode reads backslashes in string literals as escapes. */
    static boolean backslashEscapes(String sqlMode) {
        return sqlMode == null || !sqlMode.toUpperCase(Locale.ROOT).contains(NO_BACKSLASH_ESCAPES);
    }

    private static boolean backslashEscapes(DatabaseMetaData metaData) {
        try {
            Connection connection = metaData.getConnection();
            if (connection == null) return true;
            try (Statement st = connection.createStatement();
                    ResultSet rs = st.executeQuery("SELECT @@SESSION.sql_mode")) {
                return !rs.next() || backslashEscapes(rs.getString(1));
            }
        } catch (SQLException e) {
            log.warn(
                    "Could not read the MySQL sql_mode ({}); assuming backslashes in string literals are escapes",
                    e.getMessage());
            return true;
        }
    }

    @Override
    public void unparseCall(SqlWriter writer, SqlCall call, int leftPrec, int rightPrec) {
        if (call instanceof SqlSelect select) {
            SqlSelect aliased = MysqlGroupedNullOrdering.rewrite(select);
            if (aliased != select) {
                super.unparseCall(writer, aliased, leftPrec, rightPrec);
                return;
            }
        }
        if (call.getOperator() == SqlStdOperatorTable.CONCAT) {
            SqlLibraryOperators.CONCAT_FUNCTION
                    .createCall(call.getParserPosition(), concatOperands(call))
                    .unparse(writer, leftPrec, rightPrec);
            return;
        }
        if (backslashEscapes && LikeEscapeUnparse.withNoEscape(writer, call, leftPrec, rightPrec)) return;
        super.unparseCall(writer, timeInListAtMicroseconds(call), leftPrec, rightPrec);
    }

    /**
     * {@code x IN (TIME '…', …)} with {@code x} written as {@code CAST(x AS TIME(6))} when {@code x}
     * is an expression rather than a column. MySQL 8.4 matches no row for an {@code IN} list of
     * {@code TIME(6)} values (how time literals are written here) whose left side is a {@code TIME}
     * expression of another precision ({@code CAST(s AS TIME(1)) IN (…)}), though {@code =} matches.
     * Widening a {@code TIME} to six digits does not change its value.
     */
    private static SqlCall timeInListAtMicroseconds(SqlCall call) {
        if (call.getKind() != SqlKind.IN && call.getKind() != SqlKind.NOT_IN) return call;
        if (call.operand(0) instanceof SqlIdentifier || !(call.operand(1) instanceof SqlNodeList list)) return call;
        if (list.stream().noneMatch(SqlTimeLiteral.class::isInstance)) return call;
        SqlParserPos pos = call.getParserPosition();
        SqlDataTypeSpec time6 = new SqlDataTypeSpec(new SqlBasicTypeNameSpec(SqlTypeName.TIME, 6, pos), pos);
        SqlNode widened = SqlStdOperatorTable.CAST.createCall(pos, call.operand(0), time6);
        return call.getOperator().createCall(call.getFunctionQuantifier(), pos, widened, list);
    }

    @Override
    public void unparseDateTimeLiteral(
            SqlWriter writer, SqlAbstractDateTimeLiteral literal, int leftPrec, int rightPrec) {
        if (!(literal instanceof SqlTimeLiteral)) {
            super.unparseDateTimeLiteral(writer, literal, leftPrec, rightPrec);
            return;
        }
        StringBuilder value = new StringBuilder();
        quoteStringLiteral(value, null, literal.toFormattedString());
        writer.literal("CAST(" + value + " AS TIME(6))");
    }

    /** Keeps a text-to-datetime {@code CAST} in comparisons ({@link OssieSqlDialects#keepsCast}). */
    @Override
    public boolean supportsImplicitTypeCoercion(RexCall call) {
        return !OssieSqlDialects.keepsCast(call) && super.supportsImplicitTypeCoercion(call);
    }

    /**
     * {@code TIMESTAMP(p)} with fractional digits as {@code DATETIME(p)}. Calcite's MySQL dialect
     * writes every {@code TIMESTAMP} cast as {@code DATETIME}, which MySQL reads as whole seconds,
     * so {@code CAST('… 10:00:00.123' AS TIMESTAMP(3))} returned {@code 10:00:00}.
     */
    @Override
    public @Nullable SqlNode getCastSpec(RelDataType type) {
        if (type.getSqlTypeName() == SqlTypeName.TIMESTAMP && type.getPrecision() > 0) {
            return new SqlDataTypeSpec(
                    new SqlAlienSystemTypeNameSpec(
                            "DATETIME(" + type.getPrecision() + ")", SqlTypeName.TIMESTAMP, SqlParserPos.ZERO),
                    SqlParserPos.ZERO);
        }
        return super.getCastSpec(type);
    }

    @Override
    public RexNode prepareUnparse(RexNode rex) {
        return MillisecondTruncation.prepare(TargetEngine.MYSQL, super.prepareUnparse(rex));
    }

    /** The operands of a {@code ||} chain, nested {@code ||} calls flattened in order. */
    private static List<SqlNode> concatOperands(SqlCall call) {
        List<SqlNode> operands = new ArrayList<>();
        for (SqlNode operand : call.getOperandList()) {
            if (operand instanceof SqlCall nested && nested.getOperator() == SqlStdOperatorTable.CONCAT) {
                operands.addAll(concatOperands(nested));
            } else {
                operands.add(operand);
            }
        }
        return List.copyOf(operands);
    }

    @Override
    public void quoteStringLiteral(StringBuilder buf, @Nullable String charsetName, String val) {
        if (charsetName != null) buf.append('_').append(charsetName);
        buf.append('\'');
        for (int i = 0; i < val.length(); i++) appendEscaped(buf, val.charAt(i));
        buf.append('\'');
    }

    private void appendEscaped(StringBuilder buf, char c) {
        if (c == '\'') {
            buf.append("''");
        } else if (backslashEscapes && c == '\\') {
            buf.append("\\\\");
        } else if (backslashEscapes && c == '\u0000') {
            buf.append("\\0");
        } else {
            buf.append(c);
        }
    }
}
