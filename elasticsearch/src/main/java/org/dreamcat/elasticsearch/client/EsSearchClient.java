package org.dreamcat.elasticsearch.client;

import org.dreamcat.common.json.JsonUtil;
import org.dreamcat.elasticsearch.config.EsConfig;
import org.dreamcat.elasticsearch.sql.SqlQuery;

import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

public final class EsSearchClient {

    private final EsHttpClient httpClient;
    private final EsConfig config;

    public EsSearchClient(EsConfig config) {
        this.config = config;
        this.httpClient = new EsHttpClient(config);
    }

    public SearchResult search(SqlQuery query) throws SQLException {
        if (!config.allowsIndex(query.index)) {
            throw new SQLException("Index is not allowed by the JDBC URL: " + query.index);
        }
        EsFieldResolver resolver = new EsFieldResolver(httpClient, query.index);
        Map<String, Object> body = query.searchBody(resolver);
        if (query.count) {
            return count(query, body);
        }
        Set<String> multiFields = new LinkedHashSet<>();
        for (String column : query.columns) {
            if (resolver.isMultiField(column)) {
                multiFields.add(column);
            }
        }
        if (!multiFields.isEmpty()) {
            body.put("fields", multiFields);
        }
        String json = httpClient.postJson("/" + query.index + "/_search", JsonUtil.toJson(body));
        return parseResult(json, query, multiFields);
    }

    private SearchResult count(SqlQuery query, Map<String, Object> body) throws SQLException {
        String json = httpClient.postJson("/" + query.index + "/_count",
                JsonUtil.toJson(Collections.singletonMap("query", body.get("query"))));
        Map<String, Object> root = responseObject(json);
        Object shards = root.get("_shards");
        if (shards instanceof Map) {
            Object failed = ((Map<?, ?>) shards).get("failed");
            if (failed instanceof Number && ((Number) failed).longValue() > 0) {
                throw new SQLException("Elasticsearch count failed on one or more shards: " + shards);
            }
        }
        Object value = root.get("count");
        if (!(value instanceof Integer || value instanceof Long) || ((Number) value).longValue() < 0) {
            throw new SQLException("Elasticsearch response has no valid count");
        }
        String column = query.columns.get(0);
        List<Map<String, Object>> rows = (Integer) body.get("from") == 0 && (Integer) body.get("size") > 0
                ? Collections.singletonList(Collections.singletonMap(column, ((Number) value).longValue()))
                : Collections.emptyList();
        return new SearchResult(query.columns, query.columnLabels, rows,
                Collections.singletonMap(column, SearchResult.ColumnType.COUNT));
    }

    static Map<String, Object> responseObject(String json) throws SQLException {
        try {
            Map<String, Object> root = JsonUtil.fromJsonObject(json);
            if (root != null) {
                return root;
            }
        } catch (Exception e) {
            throw new SQLException("Invalid Elasticsearch response", e);
        }
        throw new SQLException("Invalid Elasticsearch response");
    }

    @SuppressWarnings("unchecked")
    private static SearchResult parseResult(String json, SqlQuery query, Set<String> multiFields) throws SQLException {
        Map<String, Object> root = responseObject(json);
        Object hitsObject = root.get("hits");
        if (!(hitsObject instanceof Map)) {
            throw new SQLException("Elasticsearch response has no hits object");
        }
        Object hitListObject = ((Map<?, ?>) hitsObject).get("hits");
        if (!(hitListObject instanceof Collection)) {
            throw new SQLException("Elasticsearch response has no hits list");
        }
        List<Map<String, Object>> rows = new ArrayList<>();
        Set<String> dynamicColumns = new LinkedHashSet<>();
        for (Object hitObject : (Collection<?>) hitListObject) {
            if (!(hitObject instanceof Map)) {
                continue;
            }
            Map<?, ?> hit = (Map<?, ?>) hitObject;
            Object sourceObject = hit.get("_source");
            Map<String, Object> source =
                    sourceObject instanceof Map ? (Map<String, Object>) sourceObject : Collections.emptyMap();
            Map<String, Object> row = new LinkedHashMap<>();
            if (query.allColumns) {
                row.put("_id", hit.get("_id"));
                flatten(source, "", row);
                dynamicColumns.addAll(row.keySet());
            } else {
                for (String column : query.columns) {
                    if ("_id".equals(column)) {
                        row.put(column, hit.get("_id"));
                    } else if ("_score".equals(column)) {
                        Object score = hit.get("_score");
                        row.put(column, score instanceof Number ? ((Number) score).doubleValue() : null);
                    } else if ("_source".equals(column)) {
                        row.put(column, sourceObject instanceof Map ? JsonUtil.toJson(source) : null);
                    } else if (multiFields.contains(column)) {
                        row.put(column, multiFieldValue(hit.get("fields"), column));
                    } else {
                        row.put(column, valueAt(source, column));
                    }
                }
            }
            rows.add(row);
        }
        List<String> columns = query.allColumns ? new ArrayList<>(dynamicColumns) : query.columns;
        if (query.allColumns) {
            for (Map<String, Object> row : rows) {
                for (String column : columns) {
                    row.putIfAbsent(column, null);
                }
            }
        }
        Map<String, SearchResult.ColumnType> columnTypes = new LinkedHashMap<>();
        if (columns.contains("_source") && !query.allColumns) {
            columnTypes.put("_source", SearchResult.ColumnType.SOURCE);
        }
        if (columns.contains("_score") && !query.allColumns) {
            columnTypes.put("_score", SearchResult.ColumnType.SCORE);
        }
        return new SearchResult(columns, query.allColumns ? columns : query.columnLabels, rows, columnTypes);
    }

    private static Object multiFieldValue(Object hitFields, String field) {
        if (!(hitFields instanceof Map)) {
            return null;
        }
        Object value = ((Map<?, ?>) hitFields).get(field);
        if (!(value instanceof List)) {
            return value;
        }
        List<?> values = (List<?>) value;
        if (values.isEmpty()) {
            return null;
        }
        return values.size() == 1 ? values.get(0) : values;
    }

    @SuppressWarnings("unchecked")
    private static Object valueAt(Map<String, Object> source, String path) {
        if (source.containsKey(path)) {
            return source.get(path);
        }
        Object current = source;
        for (String part : path.split("\\.")) {
            if (!(current instanceof Map)) {
                return null;
            }
            current = ((Map<String, Object>) current).get(part);
        }
        return current;
    }

    @SuppressWarnings("unchecked")
    private static void flatten(Map<String, Object> source, String prefix, Map<String, Object> result) {
        for (Map.Entry<String, Object> entry : source.entrySet()) {
            String name = prefix.isEmpty() ? entry.getKey() : prefix + "." + entry.getKey();
            if (entry.getValue() instanceof Map) {
                flatten((Map<String, Object>) entry.getValue(), name, result);
            } else {
                result.put(name, entry.getValue());
            }
        }
    }
}
