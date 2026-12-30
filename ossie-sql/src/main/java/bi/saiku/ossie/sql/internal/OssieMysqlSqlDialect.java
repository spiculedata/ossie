/*
 *   Copyright 2026 Spicule Ltd
 *   Apache License, Version 2.0.
 */
package bi.saiku.ossie.sql.internal;

import java.sql.Connection;
import java.sql.DatabaseMetaData;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import org.apache.calcite.rex.RexCall;
import org.apache.calcite.rex.RexNode;
import org.apache.calcite.rex.RexShuttle;
import org.apache.calcite.sql.SqlCall;
import org.apache.calcite.sql.SqlDialect;
import org.apache.calcite.sql.SqlDialects;
import org.apache.calcite.sql.SqlKind;
import org.apache.calcite.sql.SqlNode;
import org.apache.calcite.sql.SqlWriter;
import org.apache.calcite.sql.dialect.MysqlSqlDialect;
import org.apache.calcite.sql.fun.SqlLibraryOperators;
import org.apache.calcite.sql.fun.SqlStdOperatorTable;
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

    /**
     * A cast of a BOOLEAN to BOOLEAN (Calcite writes one when it simplifies a boolean expression that
     * only changes nullability) as its operand: MySQL and MariaDB do not parse {@code CAST(x AS
     * BOOLEAN)}.
     */
    @Override
    public RexNode prepareUnparse(RexNode rex) {
        return super.prepareUnparse(rex).accept(new RexShuttle() {
            @Override
            public RexNode visitCall(RexCall call) {
                RexNode visited = super.visitCall(call);
                if (visited instanceof RexCall cast
                        && cast.getKind() == SqlKind.CAST
                        && cast.getType().getSqlTypeName() == SqlTypeName.BOOLEAN
                        && cast.getOperands().get(0).getType().getSqlTypeName() == SqlTypeName.BOOLEAN) {
                    return cast.getOperands().get(0);
                }
                return visited;
            }
        });
    }

    @Override
    public void unparseCall(SqlWriter writer, SqlCall call, int leftPrec, int rightPrec) {
        if (call.getOperator() == SqlStdOperatorTable.CONCAT) {
            SqlLibraryOperators.CONCAT_FUNCTION
                    .createCall(call.getParserPosition(), concatOperands(call))
                    .unparse(writer, leftPrec, rightPrec);
            return;
        }
        if (call.getKind() == SqlKind.IS_NOT_DISTINCT_FROM || call.getKind() == SqlKind.IS_DISTINCT_FROM) {
            nullSafeEquals(writer, call);
            return;
        }
        if (backslashEscapes && LikeEscapeUnparse.withNoEscape(writer, call, leftPrec, rightPrec)) return;
        super.unparseCall(writer, call, leftPrec, rightPrec);
    }

    /**
     * {@code a IS [NOT] DISTINCT FROM b} as MySQL's null-safe {@code ([NOT] (a <=> b))}: MySQL does
     * not parse {@code IS DISTINCT FROM}, which Calcite's decorrelator writes when it joins a
     * correlated subquery back on a nullable column.
     */
    private static void nullSafeEquals(SqlWriter writer, SqlCall call) {
        SqlWriter.Frame outer = writer.startList("(", ")");
        if (call.getKind() == SqlKind.IS_DISTINCT_FROM) writer.keyword("NOT");
        SqlWriter.Frame inner = writer.startList("(", ")");
        call.operand(0).unparse(writer, 0, 0);
        writer.sep("<=>");
        call.operand(1).unparse(writer, 0, 0);
        writer.endList(inner);
        writer.endList(outer);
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
