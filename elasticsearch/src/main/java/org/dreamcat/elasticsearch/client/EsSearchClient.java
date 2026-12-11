package org.dreamcat.elasticsearch.client;

import org.dreamcat.common.json.JsonUtil;
import org.dreamcat.elasticsearch.config.EsConfig;
import org.dreamcat.elasticsearch.sql.SqlQuery;
import org.dreamcat.elasticsearch.sql.SqlSupport;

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
    private final EsMappingCache mappings;
    private final boolean supportsSearchFields;

    public EsSearchClient(EsConfig config, EsMappingCache mappings, boolean supportsSearchFields) {
        this.config = config;
        this.httpClient = new EsHttpClient(config);
        this.mappings = mappings;
        this.supportsSearchFields = supportsSearchFields;
    }

    public SearchResult search(SqlQuery query) throws SQLException {
        EsFieldResolver resolver = resolver(query);
        Map<String, Object> body = query.searchBody(resolver);
        if (query.count) {
            return count(query, body).withWarning(resolver.warning());
        }
        Projection projection = new Projection(query, resolver, body, supportsSearchFields);
        String json = httpClient.postJson("/" + query.index + "/_search", JsonUtil.toJson(body));
        Map<String, Object> root = responseObject(json);
        if (body.containsKey("sort")) {
            requireComplete(root);
        }
        return parseResult(root, query, projection, body.containsKey("sort"));
    }

    public Scroll scroll(SqlQuery query) {
        return new Scroll(query);
    }

    public final class Scroll {

        private final SqlQuery query;
        private Projection projection;
        private String scrollId;

        private Scroll(SqlQuery query) {
            this.query = query;
        }

        public SearchResult open(int batchSize) throws SQLException {
            EsFieldResolver resolver = resolver(query);
            Map<String, Object> body = query.searchBody(resolver);
            body.put("size", batchSize);
            projection = new Projection(query, resolver, body, supportsSearchFields);
            return readPage(
                    httpClient.sendScroll("POST", "/" + query.index + "/_search?scroll=" + query.scroll.keepAlive,
                            JsonUtil.toJson(body)));
        }

        public SearchResult fetch(String keepAlive) throws SQLException {
            Map<String, Object> body = new LinkedHashMap<>();
            body.put("scroll_id", scrollId);
            body.put("scroll", keepAlive);
            try {
                return readPage(httpClient.sendScroll("POST", "/_search/scroll", JsonUtil.toJson(body)));
            } catch (EsHttpClient.HttpError error) {
                if (isMissingContext(error)) {
                    throw new ScrollExpiredException(error);
                }
                throw error;
            }
        }

        public boolean hasId() {
            return scrollId != null;
        }

        public void clear() throws SQLException {
            if (!hasId()) {
                return;
            }
            String body = JsonUtil.toJson(Collections.singletonMap("scroll_id", Collections.singletonList(scrollId)));
            try {
                Map<String, Object> root = responseObject(httpClient.sendScroll("DELETE", "/_search/scroll", body));
                if (!Boolean.TRUE.equals(root.get("succeeded"))) {
                    throw new SQLException("Elasticsearch did not clear the scroll context");
                }
            } catch (EsHttpClient.HttpError error) {
                if (!isMissingContext(error) && !isAlreadyCleared(error)) {
                    throw error;
                }
            }
            scrollId = null;
        }

        private SearchResult readPage(String json) throws SQLException {
            Map<String, Object> root = responseObject(json);
            Object id = root.get("_scroll_id");
            if (!(id instanceof String) || ((String) id).isEmpty()) {
                throw new SQLException("Elasticsearch response has no scroll ID");
            }
            scrollId = (String) id;
            requireComplete(root);
            return parseResult(root, query, projection, false);
        }
    }

    public static final class ScrollExpiredException extends SQLException {

        private ScrollExpiredException(SQLException cause) {
            super("Elasticsearch scroll context has expired", "24000", cause.getErrorCode(), cause);
        }
    }

    private static boolean isMissingContext(EsHttpClient.HttpError error) {
        if (error.getErrorCode() != 404) {
            return false;
        }
        try {
            Object details = responseObject(error.body).get("error");
            if (!(details instanceof Map)) {
                return false;
            }
            Map<?, ?> errorObject = (Map<?, ?>) details;
            if (missingContextType(errorObject)) {
                return true;
            }
            Object causes = errorObject.get("root_cause");
            return causes instanceof List && !((List<?>) causes).isEmpty()
                    && ((List<?>) causes).stream().allMatch(EsSearchClient::missingContextType);
        } catch (SQLException ignored) {
            return false;
        }
    }

    private static boolean missingContextType(Object error) {
        return error instanceof Map && "search_context_missing_exception".equals(((Map<?, ?>) error).get("type"));
    }

    private static boolean isAlreadyCleared(EsHttpClient.HttpError error) {
        if (error.getErrorCode() != 404) {
            return false;
        }
        try {
            Map<String, Object> root = responseObject(error.body);
            Object freed = root.get("num_freed");
            return Boolean.TRUE.equals(root.get("succeeded")) && freed instanceof Number
                    && ((Number) freed).intValue() == 0;
        } catch (SQLException ignored) {
            return false;
        }
    }

    private EsFieldResolver resolver(SqlQuery query) throws SQLException {
        if (!config.allowsIndex(query.index)) {
            throw new SQLException("Index is not allowed by the JDBC URL: " + query.index);
        }
        return new EsFieldResolver(mappings, query.index);
    }

    private static final class Projection {

        private final EsFieldResolver resolver;
        private final Map<String, SearchResult.ColumnType> types = new LinkedHashMap<>();
        private final Set<String> fields = new LinkedHashSet<>();

        private Projection(SqlQuery query, EsFieldResolver resolver, Map<String, Object> body,
                boolean supportsSearchFields) throws SQLException {
            this.resolver = resolver;
            List<Object> requested = new ArrayList<>();
            if (query.allColumns) {
                if (supportsSearchFields) {
                    for (String column : resolver.sourceDateFields()) {
                        requestDate(column, requested);
                    }
                } else {
                    resolver.loadSnapshot();
                }
            }
            for (String column : query.columns) {
                SearchResult.ColumnType type = type(column);
                if (type == SearchResult.ColumnType.DATETIME) {
                    if (supportsSearchFields) {
                        requestDate(column, requested);
                    }
                } else if (!"_id".equals(column) && !"_source".equals(column) && !"_score".equals(column)
                        && resolver.usesFields(column)) {
                    fields.add(column);
                    requested.add(column);
                }
            }
            if (!requested.isEmpty()) {
                body.put("fields", requested);
            }
        }

        private void requestDate(String column, List<Object> requested) {
            if (fields.add(column)) {
                Map<String, Object> dateField = SqlSupport.map("field", column);
                dateField.put("format", "strict_date_optional_time_nanos");
                requested.add(dateField);
            }
        }

        private SearchResult.ColumnType type(String field) throws SQLException {
            if (!types.containsKey(field)) {
                SearchResult.ColumnType type;
                switch (field) {
                    case "_id":
                        type = SearchResult.ColumnType.KEYWORD;
                        break;
                    case "_score":
                        type = SearchResult.ColumnType.SCORE;
                        break;
                    case "_source":
                        type = SearchResult.ColumnType.SOURCE;
                        break;
                    default:
                        type = resolver.columnType(field);
                        break;
                }
                types.put(field, type);
            }
            return types.get(field);
        }
    }

    private static void requireComplete(Map<String, Object> root) throws SQLException {
        Object shards = root.get("_shards");
        if (Boolean.TRUE.equals(root.get("timed_out")) || Boolean.TRUE.equals(root.get("terminated_early"))) {
            throw new SQLException("Elasticsearch returned an incomplete page");
        }
        if (shards instanceof Map) {
            Object failed = ((Map<?, ?>) shards).get("failed");
            if (failed instanceof Number && ((Number) failed).longValue() > 0) {
                throw new SQLException("Elasticsearch page failed on one or more shards: " + shards);
            }
        }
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
    private static SearchResult parseResult(Map<String, Object> root, SqlQuery query, Projection projection,
            boolean captureSort) throws SQLException {
        Object hitsObject = root.get("hits");
        if (!(hitsObject instanceof Map)) {
            throw new SQLException("Elasticsearch response has no hits object");
        }
        Object hitListObject = ((Map<?, ?>) hitsObject).get("hits");
        if (!(hitListObject instanceof Collection)) {
            throw new SQLException("Elasticsearch response has no hits list");
        }
        List<Map<String, Object>> rows = new ArrayList<>();
        List<List<Object>> sortValues = new ArrayList<>();
        Set<String> dynamicColumns = new LinkedHashSet<>();
        for (Object hitObject : (Collection<?>) hitListObject) {
            if (!(hitObject instanceof Map)) {
                if (captureSort || query.scroll != null) {
                    throw new SQLException("Elasticsearch page contains an invalid hit");
                }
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
                    } else if (projection.fields.contains(column)) {
                        row.put(column, multiFieldValue(hit.get("fields"), column));
                    } else {
                        row.put(column, valueAt(source, column));
                    }
                }
            }
            for (Map.Entry<String, Object> entry : row.entrySet()) {
                if (query.allColumns && projection.fields.contains(entry.getKey())) {
                    entry.setValue(multiFieldValue(hit.get("fields"), entry.getKey()));
                }
                SearchResult.ColumnType type = projection.type(entry.getKey());
                if (type != null) {
                    entry.setValue(type.convert(entry.getValue(), entry.getKey()));
                }
            }
            rows.add(row);
            if (captureSort) {
                Object sort = hit.get("sort");
                if (query.body.containsKey("search_after") && (!(sort instanceof List)
                        || ((List<?>) sort).size() != ((List<?>) query.body.get("search_after")).size())) {
                    throw new SQLException("Elasticsearch response has no valid SEARCH_AFTER sort values");
                }
                sortValues.add(sort instanceof List ? Collections.unmodifiableList(new ArrayList<>((List<?>) sort))
                        : Collections.emptyList());
            }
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
        for (String column : columns) {
            SearchResult.ColumnType type = projection.type(column);
            if (type != null) {
                columnTypes.put(column, type);
            }
        }
        return new SearchResult(columns, query.allColumns ? columns : query.columnLabels, rows, columnTypes, sortValues,
                projection.resolver.warning());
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
