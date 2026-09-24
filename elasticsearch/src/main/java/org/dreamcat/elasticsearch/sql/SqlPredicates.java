package org.dreamcat.elasticsearch.sql;

import net.sf.jsqlparser.expression.Function;
import net.sf.jsqlparser.expression.operators.relational.ExpressionList;
import net.sf.jsqlparser.schema.Column;

import java.sql.SQLException;
import java.sql.SQLSyntaxErrorException;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Pattern;

final class SqlPredicates {

    private static final String FUNCTION_PREFIX = "__ES_PREDICATE_";
    private static final Pattern IDENTIFIER = Pattern.compile("[\\p{L}_$][\\p{L}\\p{N}_$]*");

    private SqlPredicates() {
    }

    static String normalize(String sql) {
        List<SqlTokens> tokens = SqlTokens.scan(sql);
        if (!at(tokens, 0, "SELECT")) {
            return sql;
        }
        int where = where(tokens);
        if (where < 0) {
            return sql;
        }
        StringBuilder normalized = new StringBuilder();
        int copied = 0;
        for (int index = where + 2; index < tokens.size(); index++) {
            if (at(tokens, index, ";") || at(tokens, index, "LIMIT") || at(tokens, index, "OFFSET")
                    || at(tokens, index, "ORDER") && at(tokens, index + 1, "BY")) {
                break;
            }
            SqlTokens operator = tokens.get(index);
            boolean insensitive = at(tokens, index + 1, "~");
            int operand = index + (insensitive ? 2 : 1);
            boolean parenthesized = at(tokens, operand, "(");
            Kind kind = kind(operator, insensitive, parenthesized, operand < tokens.size() ? tokens.get(operand) : null);
            if (kind == null) {
                continue;
            }
            boolean negated = at(tokens, index - 1, "NOT");
            int fieldEnd = index - (negated ? 2 : 1);
            if (fieldEnd <= where || !identifier(tokens.get(fieldEnd))) {
                continue;
            }
            int fieldStart = fieldEnd;
            while (fieldStart - 2 > where && at(tokens, fieldStart - 1, ".")
                    && identifier(tokens.get(fieldStart - 2))) {
                fieldStart -= 2;
            }

            int fieldOffset = tokens.get(fieldStart).start;
            if (fieldOffset < copied) {
                continue;
            }
            int firstValue = parenthesized ? operand + 1 : operand;
            int end = endOfOperand(tokens, firstValue, parenthesized, kind.allowsMultiple);
            if (end < 0) {
                // Leave unmatched syntax for the SQL parser to report.
                continue;
            }

            normalized.append(sql, copied, fieldOffset).append(FUNCTION_PREFIX);
            if (negated) {
                normalized.append("NOT_");
            }
            normalized.append(kind.name()).append('(')
                    .append(sql, tokens.get(fieldStart).start, tokens.get(fieldEnd).end);
            int valuesEnd = parenthesized ? end - 1 : end;
            for (int valueIndex = firstValue; valueIndex < valuesEnd; valueIndex += 2) {
                String value = tokens.get(valueIndex).text;
                String literal = doubleQuotedLiteral(value);
                if (literal == null) {
                    normalized.append(", ").append(value);
                } else {
                    normalized.append(", '").append(literal.replace("'", "''")).append('\'');
                }
            }
            normalized.append(')');
            index = end - 1;
            copied = tokens.get(index).end;
        }
        return copied == 0 ? sql : normalized.append(sql, copied, sql.length()).toString();
    }

    private static int endOfOperand(List<SqlTokens> tokens, int index, boolean parenthesized, boolean allowsMultiple) {
        while (index < tokens.size()) {
            SqlTokens value = tokens.get(index++);
            if (!quoted(value, '\'') && !quoted(value, '"') && !value.is("?")) {
                return -1;
            }
            if (!parenthesized) {
                return index;
            }
            if (at(tokens, index, ")")) {
                return index + 1;
            }
            if (!allowsMultiple || !at(tokens, index, ",")) {
                return -1;
            }
            index++;
        }
        return -1;
    }

    private static int where(List<SqlTokens> tokens) {
        int depth = 0;
        for (int index = 1; index < tokens.size(); index++) {
            SqlTokens token = tokens.get(index);
            if (token.is("(")) {
                depth++;
            } else if (token.is(")")) {
                depth--;
            } else if (depth == 0 && token.is("WHERE")) {
                return index;
            } else if (depth == 0 && token.is(";")) {
                break;
            }
        }
        return -1;
    }

    private static Kind kind(SqlTokens operator, boolean insensitive, boolean list, SqlTokens operand) {
        if (operator.is("IN") && insensitive && list) {
            return Kind.IN_CI;
        }
        if (operator.is("LIKE") && (insensitive || quoted(operand, '"'))) {
            return insensitive ? Kind.LIKE_CI : Kind.LIKE;
        }
        if (operator.is("RLIKE") && insensitive) {
            return Kind.RLIKE_CI;
        }
        return null;
    }

    private static boolean at(List<SqlTokens> tokens, int index, String value) {
        return index >= 0 && index < tokens.size() && tokens.get(index).is(value);
    }

    private static boolean identifier(SqlTokens token) {
        return quoted(token, '"') || quoted(token, '`') || IDENTIFIER.matcher(token.text).matches();
    }

    private static boolean quoted(SqlTokens token, char delimiter) {
        return token != null && token.text.length() >= 2 && token.text.charAt(0) == delimiter
                && token.text.charAt(token.text.length() - 1) == delimiter;
    }

    static String doubleQuotedLiteral(String value) {
        return value != null && value.length() >= 2 && value.startsWith("\"") && value.endsWith("\"")
                ? value.substring(1, value.length() - 1).replace("\"\"", "\"") : null;
    }

    private static SQLSyntaxErrorException invalid(String operator) {
        return new SQLSyntaxErrorException(operator + " requires a column and string literals", "42000");
    }

    static Map<String, Object> query(Function function, String alias, SqlQuery.FieldResolver resolver)
            throws SQLException {
        String name = function.getName().toUpperCase(Locale.ROOT);
        if (!name.startsWith(FUNCTION_PREFIX)) {
            return null;
        }
        String operation = name.substring(FUNCTION_PREFIX.length());
        boolean negated = operation.startsWith("NOT_");
        Kind kind;
        try {
            kind = Kind.valueOf(negated ? operation.substring(4) : operation);
        } catch (IllegalArgumentException error) {
            throw invalid(operation);
        }
        ExpressionList<?> parameters = function.getParameters();
        if (parameters == null || parameters.size() < 2 || !kind.allowsMultiple && parameters.size() > 2
                || !(parameters.get(0) instanceof Column) || SqlQuery.hasFunctionModifiers(function)) {
            throw invalid(operation);
        }
        List<String> values = new ArrayList<>();
        for (int index = 1; index < parameters.size(); index++) {
            Object value = SqlSupport.literal(parameters.get(index));
            if (!(value instanceof String)) {
                throw invalid(operation);
            }
            values.add((String) value);
        }

        String field = resolver.resolve(SqlSupport.field((Column) parameters.get(0), alias), "keyword");
        List<Map<String, Object>> clauses = new ArrayList<>();
        for (String value : values) {
            Object options = value;
            if (kind.insensitive) {
                Map<String, Object> flags = SqlSupport.map("value", value);
                flags.put("case_insensitive", true);
                options = flags;
            }
            clauses.add(SqlSupport.map(kind.query, SqlSupport.map(field, options)));
        }
        Map<String, Object> clause = clauses.size() == 1 ? clauses.get(0) : SqlQuery.should(clauses, 1);
        return negated ? SqlQuery.notExistingSafe(field, clause) : clause;
    }

    private enum Kind {
        IN_CI("term", true, true),
        LIKE("wildcard", false, false),
        LIKE_CI("wildcard", true, false),
        RLIKE_CI("regexp", true, false);

        private final String query;
        private final boolean insensitive;
        private final boolean allowsMultiple;

        Kind(String query, boolean insensitive, boolean allowsMultiple) {
            this.query = query;
            this.insensitive = insensitive;
            this.allowsMultiple = allowsMultiple;
        }
    }
}
