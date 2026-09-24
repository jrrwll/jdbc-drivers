package org.dreamcat.elasticsearch.sql;

import com.fasterxml.jackson.databind.ObjectMapper;
import net.sf.jsqlparser.expression.CastExpression;
import net.sf.jsqlparser.expression.DateValue;
import net.sf.jsqlparser.expression.DoubleValue;
import net.sf.jsqlparser.expression.Expression;
import net.sf.jsqlparser.expression.Function;
import net.sf.jsqlparser.expression.JdbcParameter;
import net.sf.jsqlparser.expression.LongValue;
import net.sf.jsqlparser.expression.NullValue;
import net.sf.jsqlparser.expression.SignedExpression;
import net.sf.jsqlparser.expression.StringValue;
import net.sf.jsqlparser.expression.TimeValue;
import net.sf.jsqlparser.expression.TimestampValue;
import net.sf.jsqlparser.parser.CCJSqlParserConstants;
import net.sf.jsqlparser.parser.CCJSqlParserTokenManager;
import net.sf.jsqlparser.parser.CCJSqlParserUtil;
import net.sf.jsqlparser.parser.SimpleCharStream;
import net.sf.jsqlparser.parser.StringProvider;
import net.sf.jsqlparser.parser.Token;
import net.sf.jsqlparser.schema.Column;
import net.sf.jsqlparser.schema.Table;
import net.sf.jsqlparser.statement.Statement;
import org.dreamcat.elasticsearch.exception.EsSqlException;

import java.math.BigDecimal;
import java.sql.SQLException;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** Parsing and value helpers shared by the SQL statement translators. */
public final class SqlSupport {

    private static final ObjectMapper JSON_MAPPER = new ObjectMapper();

    private SqlSupport() {
    }

    static Statement parse(String sql) throws SQLException {
        if (sql == null || sql.trim().isEmpty()) {
            throw new EsSqlException("SQL must not be empty");
        }
        try {
            return CCJSqlParserUtil.parse(normalizeStringEscapes(sql));
        } catch (Exception original) {
            try {
                String normalized = quoteMatchFunction(sql);
                if (!normalized.equals(sql)) {
                    return CCJSqlParserUtil.parse(normalizeStringEscapes(normalized));
                }
            } catch (Exception retry) {
                EsSqlException failure = new EsSqlException("Invalid SQL", retry);
                failure.addSuppressed(original);
                throw failure;
            }
            throw new EsSqlException("Invalid SQL", original);
        }
    }

    private static String normalizeStringEscapes(String sql) {
        StringBuilder normalized = new StringBuilder(sql.length());
        int i = 0;
        while (i < sql.length()) {
            char c = sql.charAt(i);
            if (c == '-' && i + 1 < sql.length() && sql.charAt(i + 1) == '-') {
                int end = i + 2;
                while (end < sql.length() && sql.charAt(end) != '\r' && sql.charAt(end) != '\n') end++;
                normalized.append(sql, i, end);
                i = end;
            } else if (c == '/' && i + 1 < sql.length() && sql.charAt(i + 1) == '*') {
                int close = sql.indexOf("*/", i + 2);
                int end = close < 0 ? sql.length() : close + 2;
                normalized.append(sql, i, end);
                i = end;
            } else if (c == '"' || c == '`') {
                char quote = c;
                normalized.append(c);
                i++;
                while (i < sql.length()) {
                    char current = sql.charAt(i++);
                    normalized.append(current);
                    if (current == quote) {
                        if (i < sql.length() && sql.charAt(i) == quote) normalized.append(sql.charAt(i++));
                        else break;
                    }
                }
            } else if (c == '\'') {
                normalized.append(c);
                i++;
                while (i < sql.length()) {
                    char current = sql.charAt(i++);
                    if (current == '\\' && i < sql.length()) {
                        char escaped = sql.charAt(i++);
                        if (escaped == '\'') normalized.append("''");
                        else if (escaped == '\\') normalized.append('\\');
                        else normalized.append(current).append(escaped);
                    } else if (current == '\'') {
                        normalized.append(current);
                        if (i < sql.length() && sql.charAt(i) == '\'') normalized.append(sql.charAt(i++));
                        else break;
                    } else {
                        normalized.append(current);
                    }
                }
            } else {
                normalized.append(c);
                i++;
            }
        }
        return normalized.toString();
    }

    private static String quoteMatchFunction(String sql) {
        CCJSqlParserTokenManager lexer = new CCJSqlParserTokenManager(new SimpleCharStream(new StringProvider(sql)));
        StringBuilder normalized = new StringBuilder();
        int copied = 0;
        Token token = lexer.getNextToken();
        while (token.kind != CCJSqlParserConstants.EOF) {
            Token next = lexer.getNextToken();
            if (token.kind == CCJSqlParserConstants.K_MATCH && "(".equals(next.image)) {
                int start = token.absoluteBegin - 1;
                int end = token.absoluteEnd - 1;
                normalized.append(sql, copied, start).append('"').append(sql, start, end).append('"');
                copied = end;
            }
            token = next;
        }
        return copied == 0 ? sql : normalized.append(sql, copied, sql.length()).toString();
    }

    static Object literal(Expression expression) throws SQLException {
        if (expression instanceof CastExpression) {
            CastExpression cast = (CastExpression) expression;
            String type = cast.getColDataType() == null ? null : cast.getColDataType().getDataType();
            if (type != null && "JSON".equalsIgnoreCase(type.trim())) {
                Object source = literal(cast.getLeftExpression());
                if (!(source instanceof String)) throw new EsSqlException("CAST AS JSON requires a string literal");
                try {
                    return JSON_MAPPER.readValue((String) source, Object.class);
                } catch (Exception error) {
                    throw new EsSqlException("Invalid JSON literal", error);
                }
            }
            throw new EsSqlException("Only CAST(... AS JSON) is supported for typed literals");
        }
        if (expression instanceof StringValue) {
            return ((StringValue) expression).getNotExcapedValue();
        }
        if (expression instanceof LongValue) {
            return ((LongValue) expression).getValue();
        }
        if (expression instanceof DoubleValue) {
            return ((DoubleValue) expression).getValue();
        }
        if (expression instanceof Column && ((Column) expression).getTable() == null) {
            String name = ((Column) expression).getColumnName();
            if ("true".equalsIgnoreCase(name)) {
                return true;
            }
            if ("false".equalsIgnoreCase(name)) {
                return false;
            }
        }
        if (expression instanceof DateValue) {
            return ((DateValue) expression).getValue().toString();
        }
        if (expression instanceof TimeValue) {
            return ((TimeValue) expression).getValue().toString();
        }
        if (expression instanceof TimestampValue) {
            return ((TimestampValue) expression).getValue().toString();
        }
        if (expression instanceof SignedExpression) {
            Object value = literal(((SignedExpression) expression).getExpression());
            if (((SignedExpression) expression).getSign() == '-') {
                if (value instanceof Long) {
                    return -((Long) value);
                }
                if (value instanceof Double) {
                    return -((Double) value);
                }
                if (value instanceof BigDecimal) {
                    return ((BigDecimal) value).negate();
                }
            }
            return value;
        }
        if (expression instanceof NullValue || expression instanceof JdbcParameter || expression instanceof Function) {
            throw new EsSqlException("Only literal values are supported in conditions");
        }
        throw new EsSqlException("Unsupported SQL literal");
    }

    static String field(Column column, String alias) throws SQLException {
        return requireUsableField(projectionField(column, alias));
    }

    static String requireUsableField(String field) throws SQLException {
        if ("_source".equals(field) || field.startsWith("_source.")) {
            throw new EsSqlException("_source is only supported in the SELECT list");
        }
        return field;
    }

    static String projectionField(Column column, String alias) throws SQLException {
        String name = column.getColumnName() == null ? null : identifier(column.getColumnName());
        if (name == null || name.isEmpty()) {
            throw new EsSqlException("Column name is required");
        }
        Table table = column.getTable();
        if (table == null) {
            return name;
        }
        List<String> qualifiers = table.getNameParts();
        StringBuilder path = new StringBuilder();
        for (int index = qualifiers.size() - 1; index >= 0; index--) {
            String qualifier = identifier(qualifiers.get(index));
            if (qualifier == null || qualifier.isEmpty()) {
                continue;
            }
            if (index == qualifiers.size() - 1 && qualifier.equals(alias)) {
                continue;
            }
            path.append(qualifier).append('.');
        }
        return path.append(name).toString();
    }

    static String identifier(String value) {
        if (value != null && value.length() >= 2) {
            char first = value.charAt(0);
            char last = value.charAt(value.length() - 1);
            if (first == last && (first == '"' || first == '`')) {
                String escape = new String(new char[]{first, first});
                return value.substring(1, value.length() - 1).replace(escape, String.valueOf(first));
            }
        }
        return value;
    }

    static String writeIndex(Table table, String catalog) throws SQLException {
        String index = table == null ? null : identifier(table.getName());
        if (index == null || !index.matches("[A-Za-z0-9._-]+") || ".".equals(index) || "..".equals(index)
                || table.getNameParts().size() > 2 || table.getPivot() != null || table.getUnPivot() != null
                || table.getIndexHint() != null || table.getSqlServerHints() != null
                || table.getSampleClause() != null) {
            throw new EsSqlException("Only a plain single index is supported");
        }
        if (table.getSchemaName() != null && (catalog == null
                || !identifier(table.getSchemaName()).equals(catalog))) {
            throw new EsSqlException("Unknown catalog: " + table.getSchemaName());
        }
        return index;
    }

    static String writeQualifier(Table table, String index) throws SQLException {
        if (table.getAlias() == null) {
            return index;
        }
        String alias = identifier(table.getAlias().getName());
        if (alias == null || !alias.matches("[A-Za-z_][A-Za-z0-9_]*")) {
            throw new EsSqlException("Invalid table alias");
        }
        return alias;
    }

    static String documentId(Expression expression) throws SQLException {
        Object value = literal(expression);
        if (!(value instanceof String) && !(value instanceof Number) || value.toString().isEmpty()) {
            throw new EsSqlException("_id must be a non-empty string or number");
        }
        return value.toString();
    }

    static int nonNegativeInt(Expression expression, String name) throws SQLException {
        Object value = literal(expression);
        if (!(value instanceof Long)) {
            throw new EsSqlException(name + " must be an integer");
        }
        long number = (Long) value;
        if (number < 0 || number > Integer.MAX_VALUE) {
            throw new EsSqlException(name + " is out of range");
        }
        return (int) number;
    }

    public static Map<String, Object> map(String key, Object value) {
        Map<String, Object> map = new LinkedHashMap<>();
        map.put(key, value);
        return map;
    }
}
