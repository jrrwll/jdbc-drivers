package org.dreamcat.elasticsearch.client;

import org.dreamcat.common.json.JsonUtil;
import org.dreamcat.elasticsearch.exception.EsServerException;
import org.dreamcat.elasticsearch.exception.EsSqlException;
import org.dreamcat.elasticsearch.config.EsConfig;
import org.dreamcat.elasticsearch.sql.SqlQuery;
import org.dreamcat.elasticsearch.sql.SqlSupport;

import java.sql.SQLException;
import java.sql.SQLSyntaxErrorException;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

public final class EsSearchClient {

    private static final int DEFAULT_SCROLL_BATCH_SIZE = 1000;
    private static final String DEFAULT_SCROLL_KEEP_ALIVE = "1m";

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
        Map<String, Object> body = searchBody(query, resolver);
        if (query.count) {
            return count(query, body).withWarning(resolver.warning());
        }
        if (!body.containsKey("size")) {
            return searchAll(query);
        }
        Projection projection = new Projection(query, resolver, body, supportsSearchFields);
        EsHttpClient.Response response = httpClient.request("POST", "/" + query.index + "/_search", EsHttpClient.json(body));
        Map<String, Object> root = response.object();
        requireComplete(response, root);
        return parseResult(response, root, query, projection, body.containsKey("sort"));
    }

    public Scroll scroll(SqlQuery query) {
        return new Scroll(query, query.scroll.keepAlive);
    }

    private SearchResult searchAll(SqlQuery query) throws SQLException {
        Scroll scroll = new Scroll(query, DEFAULT_SCROLL_KEEP_ALIVE);
        List<Map<String, Object>> rows = new ArrayList<>();
        Set<String> columns = new LinkedHashSet<>();
        Map<String, SearchResult.ColumnType> columnTypes = new LinkedHashMap<>();
        String warning = null;
        SQLException failure = null;
        try {
            SearchResult page = scroll.open(DEFAULT_SCROLL_BATCH_SIZE);
            warning = page.warning;
            while (true) {
                columns.addAll(page.columns);
                columnTypes.putAll(page.columnTypes);
                rows.addAll(page.rows);
                if (page.rows.isEmpty()) {
                    break;
                }
                page = scroll.fetch(DEFAULT_SCROLL_KEEP_ALIVE);
            }
        } catch (SQLException error) {
            failure = error;
            throw error;
        } finally {
            try {
                scroll.clear();
            } catch (SQLException cleanupError) {
                if (failure != null) {
                    failure.addSuppressed(cleanupError);
                } else {
                    throw cleanupError;
                }
            }
        }
        List<String> resultColumns = new ArrayList<>(columns);
        if (query.allColumns) {
            for (Map<String, Object> row : rows) {
                for (String column : resultColumns) {
                    row.putIfAbsent(column, null);
                }
            }
        }
        return new SearchResult(resultColumns, query.allColumns ? resultColumns : query.columnLabels,
                rows, columnTypes, Collections.emptyList(), warning);
    }

    public final class Scroll {

        private final SqlQuery query;
        private final String keepAlive;
        private Projection projection;
        private String scrollId;

        private Scroll(SqlQuery query, String keepAlive) {
            this.query = query;
            this.keepAlive = keepAlive;
        }

        public SearchResult open(int batchSize) throws SQLException {
            EsFieldResolver resolver = resolver(query);
            Map<String, Object> body = searchBody(query, resolver);
            body.put("size", batchSize);
            if (!body.containsKey("sort")) {
                body.put("sort", Collections.singletonList(SqlSupport.map("_doc", "asc")));
            }
            projection = new Projection(query, resolver, body, supportsSearchFields);
            return readPage(
                    httpClient.sendScroll("POST", "/" + query.index + "/_search?scroll=" + keepAlive,
                            EsHttpClient.json(body), query.index));
        }

        public SearchResult fetch(String keepAlive) throws SQLException {
            Map<String, Object> body = new LinkedHashMap<>();
            body.put("scroll_id", scrollId);
            body.put("scroll", keepAlive);
            try {
                return readPage(httpClient.sendScroll("POST", "/_search/scroll", EsHttpClient.json(body), query.index));
            } catch (EsServerException error) {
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
            String body = EsHttpClient.json(Collections.singletonMap("scroll_id", Collections.singletonList(scrollId)));
            try {
                EsHttpClient.Response response = httpClient.sendScroll("DELETE", "/_search/scroll", body, query.index);
                Object succeeded = response.object().get("succeeded");
                if (!(succeeded instanceof Boolean)) throw response.protocol("Elasticsearch scroll response has no success flag");
                if (Boolean.FALSE.equals(succeeded)) {
                    throw response.operationFailure(null, "Elasticsearch did not clear the scroll context");
                }
            } catch (EsServerException error) {
                if (!isMissingContext(error)) {
                    throw error;
                }
            }
            scrollId = null;
        }

        private SearchResult readPage(EsHttpClient.Response response) throws SQLException {
            Map<String, Object> root = response.object();
            Object id = root.get("_scroll_id");
            if (!(id instanceof String) || ((String) id).isEmpty()) {
                throw response.protocol("Elasticsearch response has no scroll ID");
            }
            scrollId = (String) id;
            requireComplete(response, root);
            return parseResult(response, root, query, projection, false);
        }
    }

    public static final class ScrollExpiredException extends SQLException {

        private static final long serialVersionUID = 1L;

        private ScrollExpiredException(SQLException cause) {
            super("Elasticsearch scroll context has expired", "24000", cause.getErrorCode(), cause);
        }
    }

    private static boolean isMissingContext(EsServerException error) {
        return error.getStatusCode() == 404 && ("search_context_missing_exception".equals(error.getErrorType())
                || !error.getRootCauseTypes().isEmpty()
                && error.getRootCauseTypes().stream().allMatch("search_context_missing_exception"::equals));
    }

    private EsFieldResolver resolver(SqlQuery query) throws SQLException {
        for (String target : query.index.split(",")) {
            if (!target.contains("*") && !config.allowsIndex(target)) {
                throw EsSqlException.indexNotAllowed(target);
            }
        }
        return new EsFieldResolver(mappings, query.index, query.indexExpression);
    }

    private Map<String, Object> searchBody(SqlQuery query, EsFieldResolver resolver) throws SQLException {
        Set<String> allowedIndices = Collections.emptySet();
        if (config.hasIndexFilter() && query.index.contains("*")) {
            allowedIndices = resolver.mappedIndices();
            if (allowedIndices.isEmpty() || !allowedIndices.stream().allMatch(config::allowsIndex)) {
                throw new EsSqlException("Cannot verify that the index pattern stays within the JDBC URL index filter: "
                        + query.index, "42000", query.index, null);
            }
        }
        Map<String, Object> body;
        try {
            body = query.searchBody(resolver);
        } catch (SQLSyntaxErrorException error) {
            throw new EsSqlException("Invalid Elasticsearch SQL predicate", error.getSQLState() == null ? "42000"
                    : error.getSQLState(), query.index, error);
        }
        if (!allowedIndices.isEmpty()) {
            // Keep the original target so Elasticsearch still applies alias filters and routing.
            // Pin the allowed concrete indices in case the pattern expands differently at search time.
            Map<String, Object> filter = SqlSupport.map("terms", SqlSupport.map("_index", allowedIndices));
            Map<String, Object> bool = SqlSupport.map("filter", Collections.singletonList(filter));
            bool.put("must", Collections.singletonList(body.get("query")));
            body.put("query", SqlSupport.map("bool", bool));
        }
        return body;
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

    private static void requireComplete(EsHttpClient.Response response, Map<String, Object> root) throws SQLException {
        if (Boolean.TRUE.equals(root.get("timed_out")) || Boolean.TRUE.equals(root.get("terminated_early"))) {
            throw response.operationFailure(null, "Elasticsearch returned an incomplete result");
        }
        Object shards = root.get("_shards");
        if (shards instanceof Map) {
            Map<?, ?> details = (Map<?, ?>) shards;
            Object failed = details.get("failed");
            if (failed instanceof Number && ((Number) failed).longValue() > 0) {
                throw response.operationFailure(EsHttpClient.firstFailure(details.get("failures"), "reason"),
                        "Elasticsearch request failed on one or more shards");
            }
        }
    }

    private SearchResult count(SqlQuery query, Map<String, Object> body) throws SQLException {
        EsHttpClient.Response response = httpClient.request("POST", "/" + query.index + "/_count",
                EsHttpClient.json(Collections.singletonMap("query", body.get("query"))));
        Map<String, Object> root = response.object();
        requireComplete(response, root);
        Object value = root.get("count");
        if (!(value instanceof Integer || value instanceof Long) || ((Number) value).longValue() < 0) {
            throw response.protocol("Elasticsearch response has no valid count");
        }
        String column = query.columns.get(0);
        List<Map<String, Object>> rows = (Integer) body.get("from") == 0 && (Integer) body.get("size") > 0
                ? Collections.singletonList(Collections.singletonMap(column, ((Number) value).longValue()))
                : Collections.emptyList();
        return new SearchResult(query.columns, query.columnLabels, rows,
                Collections.singletonMap(column, SearchResult.ColumnType.COUNT));
    }

    @SuppressWarnings("unchecked")
    private static SearchResult parseResult(EsHttpClient.Response response, Map<String, Object> root, SqlQuery query,
            Projection projection,
            boolean captureSort) throws SQLException {
        Object hitsObject = root.get("hits");
        if (!(hitsObject instanceof Map)) {
            throw response.protocol("Elasticsearch response has no hits object");
        }
        Object hitListObject = ((Map<?, ?>) hitsObject).get("hits");
        if (!(hitListObject instanceof Collection)) {
            throw response.protocol("Elasticsearch response has no hits list");
        }
        List<Map<String, Object>> rows = new ArrayList<>();
        List<List<Object>> sortValues = new ArrayList<>();
        Set<String> dynamicColumns = new LinkedHashSet<>();
        if (query.allColumns) {
            dynamicColumns.add("_id");
            dynamicColumns.add("_source");
        }
        for (Object hitObject : (Collection<?>) hitListObject) {
            if (!(hitObject instanceof Map)) {
                throw response.protocol("Elasticsearch page contains an invalid hit");
            }
            Map<?, ?> hit = (Map<?, ?>) hitObject;
            Object sourceObject = hit.get("_source");
            Map<String, Object> source =
                    sourceObject instanceof Map ? (Map<String, Object>) sourceObject : Collections.emptyMap();
            Map<String, Object> row = new LinkedHashMap<>();
            if (query.allColumns) {
                row.put("_id", hit.get("_id"));
                row.put("_source", sourceObject instanceof Map ? JsonUtil.toJson(source) : null);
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
                    try {
                        entry.setValue(type.convert(entry.getValue(), entry.getKey()));
                    } catch (SQLException error) {
                        throw response.protocol("Cannot decode Elasticsearch field value", error);
                    }
                }
            }
            rows.add(row);
            if (captureSort) {
                Object sort = hit.get("sort");
                if (query.body.containsKey("search_after") && (!(sort instanceof List)
                        || ((List<?>) sort).size() != ((List<?>) query.body.get("search_after")).size())) {
                    throw response.protocol("Elasticsearch response has no valid SEARCH_AFTER sort values");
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
