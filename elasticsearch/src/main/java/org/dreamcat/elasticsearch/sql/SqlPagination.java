package org.dreamcat.elasticsearch.sql;

import java.math.BigDecimal;
import java.math.BigInteger;
import java.sql.SQLSyntaxErrorException;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.regex.Pattern;

final class SqlPagination {

    private static final Pattern NAME = Pattern.compile("[A-Za-z_][A-Za-z0-9_]*");
    private static final Pattern INTEGER = Pattern.compile("[+-]?[0-9]+");
    private static final Pattern DECIMAL = Pattern.compile(
            "[+-]?(?:[0-9]+(?:\\.[0-9]*)?|\\.[0-9]+)(?:[eE][+-]?[0-9]+)?");
    private static final Pattern DURATION = Pattern.compile("[0-9]*[1-9][0-9]*(?:d|h|m|s|ms|micros|nanos)");

    String sql;
    List<Object> searchAfter;
    SqlScroll.Open open;
    SqlScroll command;

    private final List<SqlTokens> tokens;
    private int position;

    private SqlPagination(String sql) {
        this.sql = sql;
        this.tokens = SqlTokens.scan(sql);
    }

    static SqlPagination parse(String sql) throws SQLSyntaxErrorException {
        SqlPagination pagination = new SqlPagination(sql);
        pagination.parse();
        return pagination;
    }

    private void parse() throws SQLSyntaxErrorException {
        if ((at(0, "FETCH") || at(0, "CLOSE")) && at(1, "SCROLL")) {
            boolean close = at(0, "CLOSE");
            position = 2;
            String name = name();
            String keepAlive = !close && at(position, "KEEP") ? keepAlive() : null;
            end();
            command = new SqlScroll(name, keepAlive, close);
        } else if (at(0, "SELECT")) {
            parseSelect();
        }
    }

    private void parseSelect() throws SQLSyntaxErrorException {
        int depth = 0;
        boolean orderBy = false;
        boolean limitOrOffset = false;
        for (int index = 1; index < tokens.size(); index++) {
            if (at(index, "(")) {
                depth++;
            } else if (at(index, ")")) {
                depth--;
            } else if (depth == 0) {
                if (at(index, ";")) {
                    return;
                }
                if (at(index, "ORDER") && at(index + 1, "BY")) {
                    orderBy = true;
                }
                if (at(index, "LIMIT") || at(index, "OFFSET")) {
                    limitOrOffset = true;
                }
                if (at(index, "SEARCH_AFTER") && at(index + 1, "(")) {
                    if (!orderBy || limitOrOffset) {
                        throw invalid("SEARCH_AFTER must appear after ORDER BY and before LIMIT");
                    }
                    position = index + 2;
                    searchAfter = new ArrayList<>();
                    do {
                        searchAfter.add(sortValue());
                    } while (take(","));
                    expect(")");
                    if (at(position, "LIMIT") || at(position, "OFFSET")) {
                        sql = sql.substring(0, tokens.get(index).start) + sql.substring(tokens.get(position - 1).end);
                    } else {
                        end();
                        sql = sql.substring(0, tokens.get(index).start);
                    }
                    return;
                }
                if (at(index, "WITH") && at(index + 1, "SCROLL")) {
                    position = index + 2;
                    String name = name();
                    String keepAlive = keepAlive();
                    expect("BATCH");
                    expect("SIZE");
                    int batchSize = batchSize();
                    end();
                    open = new SqlScroll.Open(name, keepAlive, batchSize);
                    sql = sql.substring(0, tokens.get(index).start);
                    return;
                }
            }
        }
    }

    private Object sortValue() throws SQLSyntaxErrorException {
        String value = next();
        if (value.startsWith("'") && value.length() > 1) {
            return unquote(value);
        }
        if ("NULL".equalsIgnoreCase(value)) {
            return null;
        }
        if ("TRUE".equalsIgnoreCase(value) || "FALSE".equalsIgnoreCase(value)) {
            return Boolean.valueOf(value);
        }
        if ("+".equals(value) || "-".equals(value)) {
            value += next();
        }
        try {
            if (INTEGER.matcher(value).matches()) {
                BigInteger number = new BigInteger(value);
                return number.bitLength() <= 63 ? number.longValue() : number;
            }
            if (DECIMAL.matcher(value).matches()) {
                return new BigDecimal(value);
            }
        } catch (NumberFormatException cause) {
            throw new SQLSyntaxErrorException("Invalid SEARCH_AFTER number", cause);
        }
        throw invalid("SEARCH_AFTER requires scalar literals");
    }

    private int batchSize() throws SQLSyntaxErrorException {
        String value = next();
        try {
            if (value.matches("[0-9]+")) {
                int size = Integer.parseInt(value);
                if (size > 0) {
                    return size;
                }
            }
        } catch (NumberFormatException cause) {
            throw new SQLSyntaxErrorException("BATCH SIZE exceeds the integer range", cause);
        }
        throw invalid("BATCH SIZE must be a positive integer");
    }

    private String name() throws SQLSyntaxErrorException {
        String name = next();
        if (!NAME.matcher(name).matches()) {
            throw invalid("Invalid scroll name. Expected an unquoted identifier");
        }
        return name.toLowerCase(Locale.ROOT);
    }

    private String keepAlive() throws SQLSyntaxErrorException {
        expect("KEEP");
        expect("ALIVE");
        String value = next();
        if (!value.startsWith("'") || value.length() < 2 || !DURATION.matcher(unquote(value)).matches()) {
            throw invalid("KEEP ALIVE requires a quoted positive duration such as '1m'");
        }
        return unquote(value);
    }

    private static String unquote(String value) {
        return value.substring(1, value.length() - 1).replace("''", "'");
    }

    private String next() throws SQLSyntaxErrorException {
        if (position >= tokens.size()) {
            throw invalid("Unexpected end of paging clause");
        }
        return tokens.get(position++).text;
    }

    private boolean at(int index, String value) {
        return index < tokens.size() && tokens.get(index).is(value);
    }

    private boolean take(String value) {
        if (!at(position, value)) {
            return false;
        }
        position++;
        return true;
    }

    private void expect(String value) throws SQLSyntaxErrorException {
        if (!take(value)) {
            throw invalid("Expected " + value);
        }
    }

    private void end() throws SQLSyntaxErrorException {
        take(";");
        if (position != tokens.size()) {
            throw invalid("Unexpected token in paging clause: " + tokens.get(position).text);
        }
    }

    private static SQLSyntaxErrorException invalid(String message) {
        return new SQLSyntaxErrorException(message);
    }
}
