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
import org.apache.calcite.rel.type.RelDataType;
import org.apache.calcite.sql.SqlBasicTypeNameSpec;
import org.apache.calcite.sql.SqlCall;
import org.apache.calcite.sql.SqlDataTypeSpec;
import org.apache.calcite.sql.SqlDialect;
import org.apache.calcite.sql.SqlDialects;
import org.apache.calcite.sql.SqlKind;
import org.apache.calcite.sql.SqlNode;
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
 * <p>{@code a IS NOT DISTINCT FROM b}, which MySQL and MariaDB do not have, is written {@code (a <=>
 * b)}, their NULL-safe equality, and {@code IS DISTINCT FROM} as {@code NOT (a <=> b)}.
 *
 * <p>For the same reason a {@code LIKE} without {@code ESCAPE} is written with {@code ESCAPE ''}
 * ({@link LikeEscapeUnparse}): MySQL's default {@code LIKE} escape is a backslash. With {@code
 * NO_BACKSLASH_ESCAPES} it has none (and rejects {@code ESCAPE ''}), so the {@code LIKE} is left as
 * is.
 */
public final class OssieMysqlSqlDialect extends MysqlSqlDialect {

    private static final Logger log = LoggerFactory.getLogger(OssieMysqlSqlDialect.class);

    private static final String NO_BACKSLASH_ESCAPES = "NO_BACKSLASH_ESCAPES";

    /** Ossie's widest DECIMAL precision ({@link OssieTypeSystem#MAX_DECIMAL_PRECISION}). */
    private static final int CALCITE_WIDEST = OssieTypeSystem.MAX_DECIMAL_PRECISION;

    /** MySQL's and MariaDB's widest DECIMAL precision. */
    private static final int MYSQL_WIDEST = 65;

    /** MySQL's and MariaDB's largest DECIMAL scale. */
    private static final int MYSQL_MAX_SCALE = 30;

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
     * A cast to a DECIMAL of Ossie's widest precision, {@value #CALCITE_WIDEST} digits, is written
     * with MySQL's widest, {@value #MYSQL_WIDEST}, and the same scale. Such a type is one Calcite
     * derived (a mean keeps its six places in {@code DECIMAL(38, 6)}), and MySQL's CAST does not fail
     * on a value that does not fit: it clamps it to the type's largest value, with only a warning.
     * The wider type holds it, so the value comes back exact.
     */
    @Override
    public SqlNode getCastSpec(RelDataType type) {
        if (type.getSqlTypeName() == SqlTypeName.DECIMAL
                && type.getPrecision() >= CALCITE_WIDEST
                && type.getScale() <= MYSQL_MAX_SCALE) {
            return new SqlDataTypeSpec(
                    new SqlBasicTypeNameSpec(SqlTypeName.DECIMAL, MYSQL_WIDEST, type.getScale(), SqlParserPos.ZERO),
                    SqlParserPos.ZERO);
        }
        return super.getCastSpec(type);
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
            // MySQL and MariaDB have no IS [NOT] DISTINCT FROM; <=> is their NULL-safe equality
            if (call.getKind() == SqlKind.IS_DISTINCT_FROM) writer.keyword("NOT");
            SqlWriter.Frame frame = writer.startList("(", ")");
            call.operand(0).unparse(writer, 0, 0);
            writer.keyword("<=>");
            call.operand(1).unparse(writer, 0, 0);
            writer.endList(frame);
            return;
        }
        if (backslashEscapes && LikeEscapeUnparse.withNoEscape(writer, call, leftPrec, rightPrec)) return;
        super.unparseCall(writer, call, leftPrec, rightPrec);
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
