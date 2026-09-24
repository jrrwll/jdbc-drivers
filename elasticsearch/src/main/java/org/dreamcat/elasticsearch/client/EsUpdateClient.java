package org.dreamcat.elasticsearch.client;

import lombok.extern.slf4j.Slf4j;
import org.dreamcat.elasticsearch.exception.EsServerException;
import org.dreamcat.elasticsearch.config.EsConfig;
import org.dreamcat.elasticsearch.exception.EsSqlException;
import org.dreamcat.elasticsearch.sql.SqlBatch;
import org.dreamcat.elasticsearch.sql.SqlCommand;
import org.dreamcat.elasticsearch.sql.SqlDelete;
import org.dreamcat.elasticsearch.sql.SqlInsert;
import org.dreamcat.elasticsearch.sql.SqlSupport;
import org.dreamcat.elasticsearch.sql.SqlUpdate;

import java.nio.charset.StandardCharsets;
import java.sql.BatchUpdateException;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.dreamcat.elasticsearch.client.EsHttpClient.json;

/** Executes document writes through the Elasticsearch document, _update, and batch _bulk APIs. */
@Slf4j
public final class EsUpdateClient {

    private final EsHttpClient httpClient;
    private final EsConfig config;

    public EsUpdateClient(EsConfig config) {
        this.config = config;
        this.httpClient = new EsHttpClient(config);
    }

    public int update(SqlUpdate update) throws SQLException {
        requireAllowedIndex(update.index);
        String path = documentPath(update.index, "_update", update.id);
        return documentResult(httpClient.request("POST", path, json(SqlSupport.map("doc", update.doc))), "update");
    }

    public int insert(SqlInsert insert) throws SQLException {
        requireAllowedIndex(insert.index);
        int affected = 0;
        long[] counts = new long[insert.rows.size()];
        for (int i = 0; i < insert.rows.size(); i++) {
            SqlInsert.Row row = insert.rows.get(i);
            try {
                int count = insertRow(insert, row);
                counts[i] = count;
                affected += count;
            } catch (SQLException error) {
                if (i == 0) throw error;
                throw batchFailure(Arrays.copyOf(counts, i), error);
            }
        }
        return affected;
    }

    private int insertRow(SqlInsert insert, SqlInsert.Row row) throws SQLException {
        if (insert.mode == SqlInsert.Mode.UPSERT) {
            if (row.id == null) throw new EsSqlException("_id is required for upsert");
            String path = documentPath(insert.index, "_update", row.id);
            return documentResult(httpClient.request("POST", path, json(upsert(row))), "upsert");
        }
        if (insert.mode == SqlInsert.Mode.REPLACE) {
            String path = documentPath(insert.index, "_doc", row.id);
            return documentResult(httpClient.request(row.id == null ? "POST" : "PUT", path, json(row.doc)), "index");
        }
        String path = documentPath(insert.index, row.id == null ? "_doc" : "_create", row.id);
        return documentResult(httpClient.request("POST", path, json(row.doc)), "create");
    }

    public long delete(SqlDelete delete) throws SQLException {
        requireAllowedIndex(delete.index);
        if (delete.query != null) {
            String path = "/" + delete.index + "/_delete_by_query";
            return deletedRows(httpClient.request("POST", path, json(SqlSupport.map("query", delete.query))));
        }
        return documentResult(httpClient.request("DELETE", documentPath(delete.index, "_doc", delete.id), null),
                "delete");
    }

    /** Each count is one bulk action (including one per INSERT row) or one delete-by-query request. */
    public long executeBatch(SqlBatch batch) throws SQLException {
        List<Long> counts = new ArrayList<>();
        List<BatchAction> pending = new ArrayList<>();
        for (SqlCommand command : batch.commands) {
            try {
                if (command instanceof SqlDelete && ((SqlDelete) command).query != null) {
                    flushBatch(pending, counts);
                    pending.clear();
                    counts.add(delete((SqlDelete) command));
                } else {
                    addActions(command, pending);
                }
            } catch (BatchUpdateException error) {
                throw error;
            } catch (SQLException error) {
                throw batchFailure(counts.stream().mapToLong(Long::longValue).toArray(), error);
            }
        }
        flushBatch(pending, counts);
        return counts.stream().mapToLong(Long::longValue).sum();
    }

    private void addActions(SqlCommand command, List<BatchAction> pending) throws EsSqlException {
        if (command instanceof SqlDelete) {
            SqlDelete delete = (SqlDelete) command;
            requireAllowedIndex(delete.index);
            pending.add(new BatchAction("delete", delete.index, delete.id, null));
        } else if (command instanceof SqlUpdate) {
            SqlUpdate update = (SqlUpdate) command;
            requireAllowedIndex(update.index);
            pending.add(new BatchAction("update", update.index, update.id, SqlSupport.map("doc", update.doc)));
        } else if (command instanceof SqlInsert) {
            SqlInsert insert = (SqlInsert) command;
            requireAllowedIndex(insert.index);
            for (SqlInsert.Row row : insert.rows) {
                if (insert.mode == SqlInsert.Mode.REPLACE) {
                    pending.add(new BatchAction("index", insert.index, row.id, row.doc));
                } else if (insert.mode == SqlInsert.Mode.UPSERT) {
                    if (row.id == null) throw new EsSqlException("_id is required for upsert");
                    pending.add(new BatchAction("update", insert.index, row.id, upsert(row)));
                } else {
                    pending.add(new BatchAction("create", insert.index, row.id, row.doc));
                }
            }
        } else {
            throw new EsSqlException("Unsupported BEGIN block command");
        }
    }

    private void flushBatch(List<BatchAction> actions, List<Long> counts) throws BatchUpdateException {
        if (actions.isEmpty()) return;
        long started = System.nanoTime();
        EsHttpClient.Response response;
        List<?> items;
        try {
            StringBuilder body = new StringBuilder();
            for (BatchAction action : actions) {
                Map<String, Object> metadata = SqlSupport.map("_index", action.index);
                if (action.docId != null) metadata.put("_id", action.docId);
                body.append(json(SqlSupport.map(action.operation, metadata))).append('\n');
                if (action.source != null) body.append(json(action.source)).append('\n');
            }
            response = httpClient.request("POST", "/_bulk", body.toString());
            Object rawItems = response.object().get("items");
            if (!(rawItems instanceof List) || ((List<?>) rawItems).size() != actions.size()) {
                throw response.protocol("Invalid Elasticsearch bulk response: unexpected item count");
            }
            items = (List<?>) rawItems;
        } catch (SQLException error) {
            // No trustworthy per-action results. Do not claim that any of these writes did not run.
            throw batchFailure(counts.stream().mapToLong(Long::longValue).toArray(), error);
        }
        List<SQLException> failures = new ArrayList<>();
        for (int i = 0; i < actions.size(); i++) {
            try {
                counts.add(itemCount(response, items.get(i), actions.get(i), counts.size()));
            } catch (SQLException error) {
                counts.add((long) Statement.EXECUTE_FAILED);
                failures.add(error);
                EsServerException serverError = error instanceof EsServerException ? (EsServerException) error : null;
                log.debug("ES bulk item failed exception={} sqlState={} status={} errorType={} operation={} index={}",
                        error.getClass().getSimpleName(), error.getSQLState(),
                        serverError == null ? null : serverError.getStatusCode(),
                        serverError == null ? null : EsHttpClient.logType(serverError.getErrorType()),
                        actions.get(i).operation, actions.get(i).index);
            }
        }
        if (!failures.isEmpty()) {
            SQLException first = failures.get(0);
            log.warn("ES bulk items failed exception={} sqlState={} failedItems={} elapsedMs={}", first.getClass().getSimpleName(),
                    first.getSQLState(), failures.size(), (System.nanoTime() - started) / 1_000_000L);
            BatchUpdateException failure = batchFailure(counts.stream().mapToLong(Long::longValue).toArray(), first);
            for (int i = 1; i < failures.size(); i++) failure.setNextException(failures.get(i));
            throw failure;
        }
    }

    private static long itemCount(EsHttpClient.Response response, Object rawItem, BatchAction action, int position)
            throws SQLException {
        Object value = rawItem instanceof Map ? ((Map<?, ?>) rawItem).get(action.operation) : null;
        String invalid = "Invalid Elasticsearch bulk response for action " + (position + 1);
        if (!(value instanceof Map)) throw response.itemProtocol(invalid, action.index, action.docId);
        Map<?, ?> item = (Map<?, ?>) value;
        String index = item.get("_index") instanceof String ? (String) item.get("_index") : action.index;
        String docId = item.get("_id") instanceof String ? (String) item.get("_id") : action.docId;
        Object statusValue = item.get("status");
        if (!(statusValue instanceof Integer) || (Integer) statusValue < 100 || (Integer) statusValue > 599) {
            throw response.itemProtocol(invalid + ": invalid status", index, docId);
        }
        int status = (Integer) statusValue;
        Object result = item.get("result");
        if (item.get("error") == null && status == 404 && "delete".equals(action.operation)
                && "not_found".equals(result)) return 0;
        if (status < 200 || status >= 300 || item.get("error") != null) {
            throw response.itemFailure(status, item, index, docId);
        }
        String operation = "update".equals(action.operation) && action.source.containsKey("upsert")
                ? "upsert" : action.operation;
        int count = resultCount(operation, result);
        if (count < 0) throw response.itemProtocol(invalid + ": unexpected result", index, docId);
        return count;
    }

    private static BatchUpdateException batchFailure(long[] counts, SQLException first) {
        BatchUpdateException failure = new BatchUpdateException("Elasticsearch batch did not complete successfully",
                first.getSQLState(), first.getErrorCode(), counts, first);
        failure.setNextException(first);
        return failure;
    }

    private static final class BatchAction {
        private final String operation;
        private final String index;
        private final String docId;
        private final Map<String, Object> source;

        private BatchAction(String operation, String index, String docId, Map<String, Object> source) {
            this.operation = operation;
            this.index = index;
            this.docId = docId;
            this.source = source;
        }
    }

    private void requireAllowedIndex(String index) throws EsSqlException {
        if (!config.allowsIndex(index)) throw EsSqlException.indexNotAllowed(index);
    }

    private static Map<String, Object> upsert(SqlInsert.Row row) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("doc", row.updateDoc);
        body.put("upsert", row.doc);
        return body;
    }

    private static long deletedRows(EsHttpClient.Response response) throws SQLException {
        Map<String, Object> root = response.object();
        Object value = root.get("deleted");
        if (!(value instanceof Integer || value instanceof Long) || ((Number) value).longValue() < 0) {
            throw response.protocol("Elasticsearch delete-by-query response has no valid deleted count");
        }
        long deleted = ((Number) value).longValue();
        Object failures = root.get("failures");
        Object conflicts = root.get("version_conflicts");
        if (!(failures instanceof List) || !(root.get("timed_out") instanceof Boolean)
                || conflicts != null && (!(conflicts instanceof Integer || conflicts instanceof Long)
                || ((Number) conflicts).longValue() < 0)) {
            throw response.protocol("Elasticsearch delete-by-query response is incomplete");
        }
        if (Boolean.TRUE.equals(root.get("timed_out")) || !((List<?>) failures).isEmpty()
                || conflicts instanceof Number && ((Number) conflicts).longValue() > 0) {
            throw response.operationFailure(EsHttpClient.firstFailure(failures, "cause"),
                    "Elasticsearch delete-by-query was incomplete; " + deleted + " document(s) were deleted");
        }
        return deleted;
    }

    private static int documentResult(EsHttpClient.Response response, String operation) throws SQLException {
        Map<String, Object> root = response.object();
        int count = resultCount(operation, root.get("result"));
        if (count < 0) throw response.protocol("Unexpected Elasticsearch " + operation + " result");
        return count;
    }

    private static int resultCount(String operation, Object result) {
        switch (operation) {
            case "create": return "created".equals(result) ? 1 : -1;
            case "index": return "created".equals(result) || "updated".equals(result) ? 1 : -1;
            case "update": return "updated".equals(result) ? 1
                    : "noop".equals(result) || "not_found".equals(result) ? 0 : -1;
            case "upsert": return "created".equals(result) ? 1 : resultCount("update", result);
            case "delete": return "deleted".equals(result) ? 1 : "not_found".equals(result) ? 0 : -1;
            default: return -1;
        }
    }

    private static String documentPath(String index, String api, String docId) {
        return "/" + index + "/" + api + (docId == null ? "" : "/" + encodePathSegment(docId));
    }

    private static String encodePathSegment(String value) {
        byte[] bytes = value.getBytes(StandardCharsets.UTF_8);
        StringBuilder encoded = new StringBuilder(bytes.length);
        for (byte item : bytes) {
            int c = item & 0xff;
            if (c >= 'A' && c <= 'Z' || c >= 'a' && c <= 'z' || c >= '0' && c <= '9'
                    || c == '-' || c == '.' || c == '_' || c == '~') {
                encoded.append((char) c);
            } else {
                encoded.append('%');
                encoded.append(Character.toUpperCase(Character.forDigit((c >> 4) & 0xf, 16)));
                encoded.append(Character.toUpperCase(Character.forDigit(c & 0xf, 16)));
            }
        }
        return encoded.toString();
    }
}
