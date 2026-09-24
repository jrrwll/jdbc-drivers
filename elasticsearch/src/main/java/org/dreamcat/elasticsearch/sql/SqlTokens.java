package org.dreamcat.elasticsearch.sql;

import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

public final class SqlTokens {

    private static final Pattern TOKEN = Pattern.compile(
            "(?<skip>\\s+|--[^\\r\\n]*|/\\*[\\s\\S]*?(?:\\*/|\\z))"
                    + "|'(?:''|\\\\.|[^'\\\\]++)*+'|\"(?:\"\"|[^\"]++)*+\"|`(?:``|[^`]++)*+`"
                    + "|[\\p{L}_$][\\p{L}\\p{N}_$]*|(?:[0-9]+(?:\\.[0-9]*)?|\\.[0-9]+)(?:[eE][+-]?[0-9]+)?|[\\s\\S]");

    final String text;
    final int start;
    final int end;

    private SqlTokens(String text, int start, int end) {
        this.text = text;
        this.start = start;
        this.end = end;
    }

    static List<SqlTokens> scan(String sql) {
        List<SqlTokens> tokens = new ArrayList<>();
        if (sql != null) {
            Matcher matcher = TOKEN.matcher(sql);
            while (matcher.find()) {
                if (matcher.group("skip") == null) {
                    tokens.add(new SqlTokens(matcher.group(), matcher.start(), matcher.end()));
                }
            }
        }
        return tokens;
    }

    public static List<Integer> parameters(String sql) {
        List<Integer> positions = new ArrayList<>();
        for (SqlTokens token : scan(sql)) {
            if (token.is("?")) {
                positions.add(token.start);
            }
        }
        return positions;
    }

    boolean is(String value) {
        return text.equalsIgnoreCase(value);
    }
}
