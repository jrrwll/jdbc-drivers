package org.dreamcat.elasticsearch.sql;

import net.sf.jsqlparser.expression.Expression;
import net.sf.jsqlparser.expression.StringValue;
import net.sf.jsqlparser.expression.operators.relational.ExpressionList;
import net.sf.jsqlparser.schema.Column;

import java.sql.SQLException;
import java.sql.SQLSyntaxErrorException;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;

final class SqlMatch {

    private SqlMatch() {
    }

    static Map<String, Object> query(ExpressionList<?> parameters, String text, String alias,
            SqlQuery.FieldResolver resolver) throws SQLException {
        boolean hasOptions = parameters.size() == 3;
        Map<String, Object> options = SqlSupport.map("query", text);
        Expression target = parameters.get(0);
        if (target instanceof Column) {
            if (hasOptions) {
                parseOptions(parameters.get(2), options, false);
            }
            String field = resolver.resolve(SqlSupport.field((Column) target, alias), "text");
            return SqlSupport.map("match", SqlSupport.map(field, hasOptions ? options : text));
        }
        if (target instanceof StringValue) {
            if (hasOptions) {
                parseOptions(parameters.get(2), options, true);
            }
            options.put("fields", fields((String) SqlSupport.literal(target), alias, resolver));
            return SqlSupport.map("multi_match", options);
        }
        throw invalid("first argument must be a column or a quoted field list");
    }

    private static List<String> fields(String specification, String alias, SqlQuery.FieldResolver resolver)
            throws SQLException {
        List<String> fields = new ArrayList<>();
        for (String item : specification.split(",", -1)) {
            String[] parts = item.trim().split("\\^", -1);
            String field = parts[0].trim();
            if (alias != null && field.startsWith(alias + ".")) {
                field = field.substring(alias.length() + 1);
            }
            if (field.isEmpty() || field.matches(".*[\\s,\\^].*") || parts.length > 2) {
                throw invalid("invalid field in list: " + item);
            }
            field = SqlSupport.requireUsableField(field);
            if (!field.contains("*")) {
                field = resolver.resolve(field, "text");
            }
            if (parts.length == 2) {
                String boost = parts[1].trim();
                decimal(boost, "field boost");
                field += "^" + boost;
            }
            fields.add(field);
        }
        return fields;
    }

    private static void parseOptions(Expression expression, Map<String, Object> options, boolean multi)
            throws SQLException {
        Object value = SqlSupport.literal(expression);
        if (!(value instanceof String)) {
            throw invalid("options must be a string of name=value pairs");
        }
        String text = (String) value;
        if (text.trim().isEmpty()) {
            return;
        }
        for (String pair : text.split(";")) {
            String[] parts = pair.split("=", 2);
            String key = parts[0].trim().toLowerCase(Locale.ROOT);
            if (parts.length != 2 || key.isEmpty() || parts[1].trim().isEmpty()) {
                throw invalid("expected name=value option: " + pair);
            }
            Object setting = option(key, parts[1].trim(), multi);
            if (options.putIfAbsent(key, setting) != null) {
                throw invalid("repeated option: " + key);
            }
        }
    }

    private static Object option(String key, String value, boolean multi) throws SQLException {
        switch (key) {
            case "operator":
                String operator = value.toUpperCase(Locale.ROOT);
                if (!"AND".equals(operator) && !"OR".equals(operator)) {
                    throw invalid("operator must be AND or OR");
                }
                return operator;
            case "analyzer":
            case "fuzziness":
            case "minimum_should_match":
            case "fuzzy_rewrite":
                return value;
            case "zero_terms_query":
                String mode = value.toLowerCase(Locale.ROOT);
                if (!"none".equals(mode) && !"all".equals(mode)) {
                    throw invalid("zero_terms_query must be none or all");
                }
                return mode;
            case "max_expansions":
            case "prefix_length":
                try {
                    int number = Integer.parseInt(value);
                    if (number >= ("max_expansions".equals(key) ? 1 : 0)) {
                        return number;
                    }
                } catch (NumberFormatException ignored) {
                    // Report malformed and out-of-range values the same way.
                }
                throw invalid("invalid integer value for " + key);
            case "auto_generate_synonyms_phrase_query":
            case "fuzzy_transpositions":
            case "lenient":
                if ("true".equalsIgnoreCase(value) || "false".equalsIgnoreCase(value)) {
                    return Boolean.valueOf(value);
                }
                throw invalid("invalid Boolean value for " + key);
            case "boost":
                return decimal(value, key);
            case "tie_breaker":
                if (multi) {
                    return decimal(value, key);
                }
                break;
            case "slop":
                if (multi) {
                    try {
                        int slop = Integer.parseInt(value);
                        if (slop >= 0) {
                            return slop;
                        }
                    } catch (NumberFormatException ignored) {
                        // Report malformed and out-of-range values the same way.
                    }
                    throw invalid("invalid integer value for " + key);
                }
                break;
            case "type":
                if (multi) {
                    return value.toLowerCase(Locale.ROOT);
                }
                break;
            default:
                break;
        }
        throw invalid("unsupported option: " + key);
    }

    private static double decimal(String value, String option) throws SQLException {
        try {
            double number = Double.parseDouble(value);
            if (Double.isFinite(number) && number >= 0 && number <= Float.MAX_VALUE) {
                return number;
            }
        } catch (NumberFormatException ignored) {
            // Report malformed and out-of-range values the same way.
        }
        throw invalid("invalid number for " + option);
    }

    private static SQLException invalid(String detail) {
        return new SQLSyntaxErrorException("Invalid MATCH: " + detail, "42000");
    }
}
