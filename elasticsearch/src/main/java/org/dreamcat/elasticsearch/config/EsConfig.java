package org.dreamcat.elasticsearch.config;

import org.dreamcat.common.util.StringUtil;
import org.dreamcat.elasticsearch.client.DirectEsRequestSender;
import org.dreamcat.elasticsearch.client.EsRequestSender;
import org.dreamcat.elasticsearch.client.ProxyEsRequestSender;
import org.dreamcat.elasticsearch.exception.EsSqlException;

import java.net.URI;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.regex.Pattern;

public final class EsConfig {

    public static final String URL_PREFIX = "jdbc:es:";
    public static final String ELASTICSEARCH_URL_PREFIX = "jdbc:elasticsearch:";
    public static final String KIBANA_URL_PREFIX = "jdbc:kibana:";

    public final EsRequestSender requestSender;
    public final String endpoint;
    public final String urlPrefix;
    public final String user;
    public final String password;
    private final List<Pattern> indexPatterns;

    private EsConfig(EsRequestSender requestSender, String urlPrefix, String user, String password,
            List<Pattern> indexPatterns) {
        this.requestSender = requestSender;
        this.endpoint = requestSender.endpoint;
        this.urlPrefix = urlPrefix;
        this.user = user;
        this.password = password;
        this.indexPatterns = indexPatterns;
    }

    public static String urlPrefix(String url) {
        if (url == null) {
            return null;
        }
        for (String prefix : new String[]{URL_PREFIX, ELASTICSEARCH_URL_PREFIX, KIBANA_URL_PREFIX}) {
            if (url.startsWith(prefix)) {
                return prefix;
            }
        }
        return null;
    }

    public static EsConfig parse(String jdbcUrl, Properties supplied) throws SQLException {
        String prefix = urlPrefix(jdbcUrl);
        if (prefix == null) {
            throw new EsSqlException("Unsupported Elasticsearch JDBC URL prefix", "08001");
        }
        String raw = jdbcUrl.substring(prefix.length());
        if (!raw.startsWith("//")) {
            throw new EsSqlException(
                    "JDBC URL must start with " + prefix + "//host[:port]", "08001");
        }
        int queryStart = raw.indexOf('?');
        String endpointPart = queryStart < 0 ? raw : raw.substring(0, queryStart);
        String query = queryStart < 0 ? null : raw.substring(queryStart + 1);
        if (query != null && query.indexOf('#') >= 0) {
            throw new EsSqlException("JDBC URL fragments are not supported", "08001");
        }
        URI uri;
        try {
            uri = new URI("http:" + endpointPart);
        } catch (Exception e) {
            throw new EsSqlException("Invalid Elasticsearch JDBC URL", "08001", null, e);
        }
        boolean proxy = KIBANA_URL_PREFIX.equals(prefix);
        String path = uri.getRawPath();
        if (uri.getHost() == null || uri.getRawUserInfo() != null || uri.getFragment() != null
                || !proxy && path != null && !path.isEmpty() && !"/".equals(path)) {
            throw new EsSqlException("Invalid JDBC endpoint for " + prefix, "08001");
        }
        String authority = uri.getRawAuthority();
        if (authority == null || authority.isEmpty()) {
            throw new EsSqlException("Elasticsearch host is required", "08001");
        }
        Map<String, List<String>> values = parseQuery(query);
        List<Pattern> indexPatterns = new ArrayList<>();
        for (String index : values.getOrDefault("index", Collections.emptyList())) {
            if (index.isEmpty()) {
                throw new EsSqlException("index URL parameter must not be empty", "08001");
            }
            StringBuilder regex = new StringBuilder("^");
            String[] parts = index.split("%", -1);
            for (int i = 0; i < parts.length; i++) {
                if (i > 0) {
                    regex.append(".*");
                }
                regex.append(Pattern.quote(parts[i]));
            }
            indexPatterns.add(Pattern.compile(regex.append('$').toString()));
        }
        Properties info = supplied == null ? new Properties() : supplied;
        String user = property(info, values, "user");
        String password = property(info, values, "password");
        EsRequestSender sender = proxy
                ? ProxyEsRequestSender.fromConfig(uri, property(info, values, "config"))
                : new DirectEsRequestSender(authority, user, password);
        return new EsConfig(sender, prefix, user, password, Collections.unmodifiableList(indexPatterns));
    }

    public boolean allowsIndex(String index) {
        if (indexPatterns.isEmpty()) {
            return true;
        }
        for (Pattern pattern : indexPatterns) {
            if (pattern.matcher(index).matches()) {
                return true;
            }
        }
        return false;
    }

    public boolean hasIndexFilter() {
        return !indexPatterns.isEmpty();
    }

    private static String property(Properties info, Map<String, List<String>> urlValues, String name) {
        if (info.containsKey(name)) {
            return info.getProperty(name);
        }
        List<String> values = urlValues.get(name);
        return values == null || values.isEmpty() ? null : values.get(values.size() - 1);
    }

    private static Map<String, List<String>> parseQuery(String query) throws SQLException {
        Map<String, List<String>> values = new LinkedHashMap<>();
        if (query == null || query.isEmpty()) {
            return values;
        }
        for (String item : query.split("&")) {
            if (item.isEmpty()) {
                continue;
            }
            int separator = item.indexOf('=');
            String key = separator < 0 ? item : item.substring(0, separator);
            String value = separator < 0 ? "" : item.substring(separator + 1);
            try {
                String decodedKey = URLDecoder.decode(key, StandardCharsets.UTF_8.name());
                if ("config".equals(decodedKey)) {
                    value = value.replace("+", "%2B");
                }
                String decodedValue = URLDecoder.decode("index".equals(decodedKey) ? escapeBarePercent(value) : value,
                        StandardCharsets.UTF_8.name());
                values.computeIfAbsent(decodedKey, ignored -> new ArrayList<>()).add(decodedValue);
            } catch (Exception e) {
                throw new EsSqlException("Invalid URL parameter", "08001", null, e);
            }
        }
        return values;
    }

    private static String escapeBarePercent(String value) {
        StringBuilder result = new StringBuilder();
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            if (c == '%' && (i + 2 >= value.length() || !StringUtil.isHexChar(value.charAt(i + 1))
                    || !StringUtil.isHexChar(value.charAt(i + 2)))) {
                result.append("%25");
            } else {
                result.append(c);
            }
        }
        return result.toString();
    }
}
