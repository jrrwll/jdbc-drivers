package org.dreamcat.elasticsearch.client;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.extern.slf4j.Slf4j;
import org.apache.hc.client5.http.config.RequestConfig;
import org.apache.hc.client5.http.impl.classic.HttpClients;
import org.apache.hc.core5.http.ClassicHttpResponse;
import org.apache.hc.core5.http.ParseException;
import org.apache.hc.core5.http.io.entity.EntityUtils;
import org.apache.hc.core5.util.Timeout;
import org.dreamcat.common.hc.httpclient.HcHttpFetcher;
import org.dreamcat.common.json.JsonUtil;
import org.dreamcat.elasticsearch.config.EsConfig;
import org.dreamcat.elasticsearch.exception.EsProtocolException;
import org.dreamcat.elasticsearch.exception.EsServerException;
import org.dreamcat.elasticsearch.exception.EsSqlException;
import org.dreamcat.elasticsearch.exception.EsTransportException;
import org.dreamcat.elasticsearch.exception.EsTransportException.TransportFailureKind;

import javax.net.ssl.SSLException;
import java.io.IOException;
import java.net.ConnectException;
import java.net.NoRouteToHostException;
import java.net.SocketTimeoutException;
import java.net.URI;
import java.net.UnknownHostException;
import java.nio.charset.StandardCharsets;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeoutException;

@Slf4j
public final class EsHttpClient {

    private static final ObjectMapper RESPONSE_MAPPER = new ObjectMapper()
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS);
    private static final TypeReference<Map<String, Object>> OBJECT_TYPE = new TypeReference<Map<String, Object>>() {};
    private static final TypeReference<List<Object>> ARRAY_TYPE = new TypeReference<List<Object>>() {};
    private static final HcHttpFetcher SCROLL_FETCHER = new HcHttpFetcher(HttpClients.custom()
            .disableAutomaticRetries().disableRedirectHandling()
            .setDefaultRequestConfig(RequestConfig.custom().setResponseTimeout(Timeout.ofMinutes(1)).build())
            .build());

    private final EsRequestSender sender;
    private final HcHttpFetcher fetcher = new HcHttpFetcher(HttpClients.custom()
            .disableAutomaticRetries().disableRedirectHandling().build());

    public EsHttpClient(EsConfig config) {
        this.sender = config.requestSender;
    }

    public String get(String path) throws SQLException {
        return request("GET", path, null).body;
    }

    public String postJson(String path, String requestJson) throws SQLException {
        return request("POST", path, requestJson).body;
    }

    public String putJson(String path, String requestJson) throws SQLException {
        return request("PUT", path, requestJson).body;
    }

    public String delete(String path) throws SQLException {
        return request("DELETE", path, null).body;
    }

    public Map<String, Object> getObject(String path) throws SQLException {
        return request("GET", path, null).object();
    }

    public List<Object> getArray(String path) throws SQLException {
        return request("GET", path, null).parse(ARRAY_TYPE, "array");
    }

    Response request(String method, String path, String body) throws SQLException {
        return send(fetcher, new Request(method, path, null), path, body);
    }

    Response sendScroll(String method, String path, String json, String index) throws SQLException {
        return send(SCROLL_FETCHER, new Request(method, path, index), path, json);
    }

    private Response send(HcHttpFetcher http, Request request, String path, String body) throws SQLException {
        long started = System.nanoTime();
        Integer status = null;
        try (ClassicHttpResponse response = sender.send(http, request.method, path, body)) {
            status = response.getCode();
            return read(response, request, status, started);
        } catch (IOException error) {
            EsTransportException failure = request.transport(error);
            logFailure(failure, request, status, started);
            throw failure;
        } catch (SQLException error) {
            logFailure(error, request, status, started);
            throw error;
        }
    }

    private Response read(ClassicHttpResponse response, Request request, int status, long started) throws SQLException {
        boolean success = status >= 200 && status < 300;
        final String json;
        try {
            // HcHttpFetcher.string discards non-success response bodies before they can be decoded.
            json = response.getEntity() == null ? "" : EntityUtils.toString(response.getEntity(), StandardCharsets.UTF_8);
        } catch (IOException | ParseException | IllegalArgumentException error) {
            if (!success) throw serverError(status, null, response.getReasonPhrase(), null, request, error);
            if (error instanceof IOException) throw request.transport(error);
            throw request.protocol("Failed to decode Elasticsearch response", error);
        }
        Response result = new Response(status, json, request, started);
        if (!success) {
            Map<String, Object> root;
            try {
                root = result.object();
            } catch (EsProtocolException error) {
                // The HTTP status remains authoritative (for example an HTML proxy response).
                throw serverError(status, null, response.getReasonPhrase(), json, request, error.getCause());
            }
            if (status != 404 || root.get("error") != null || !request.isSuccessfulNotFound(root)) {
                throw serverError(status, root.get("error"), response.getReasonPhrase(), json, request, null);
            }
        }
        return result;
    }

    private static void logFailure(SQLException error, Request request, Integer status, long started) {
        String type = error instanceof EsServerException ? ((EsServerException) error).getErrorType() : null;
        log.warn("ES HTTP request failed exception={} sqlState={} status={} errorType={} method={} operation={} index={} elapsedMs={}",
                error.getClass().getSimpleName(), error.getSQLState(), status, logType(type), request.method,
                request.operation, request.index, (System.nanoTime() - started) / 1_000_000L);
    }

    static String logType(String type) {
        return type != null && type.matches("[a-z0-9_]{1,100}") ? type : null;
    }

    private static EsServerException serverError(int status, Object rawError, String fallbackReason, String body,
            Request request, Throwable cause) {
        Map<?, ?> error = rawError instanceof Map ? (Map<?, ?>) rawError : Collections.emptyMap();
        String type = string(error.get("type"));
        String reason = rawError instanceof String ? (String) rawError : string(error.get("reason"));
        String index = string(error.get("index"));
        List<String> rootCauseTypes = new ArrayList<>();
        if (error.get("root_cause") instanceof List) {
            for (Object root : (List<?>) error.get("root_cause")) {
                rootCauseTypes.add(root instanceof Map ? string(((Map<?, ?>) root).get("type")) : null);
            }
        }
        return new EsServerException(status, type, reason == null ? fallbackReason : reason, rootCauseTypes, body,
                request.method, request.path, request.index == null ? index : request.index, request.docId, cause);
    }

    static Object firstFailure(Object failures, String field) {
        if (failures instanceof List && !((List<?>) failures).isEmpty()) {
            Object first = ((List<?>) failures).get(0);
            if (first instanceof Map) return ((Map<?, ?>) first).get(field);
        }
        return null;
    }

    static String json(Object body) throws EsSqlException {
        try {
            return JsonUtil.toJson(body);
        } catch (Exception error) {
            throw new EsSqlException("Cannot serialize Elasticsearch request", "22000", null, error);
        }
    }

    private static String string(Object value) {
        return value instanceof String ? (String) value : null;
    }

    static final class Response {

        private final int status;
        private final String body;
        private final Request request;
        private final long started;

        private Response(int status, String body, Request request, long started) {
            this.status = status;
            this.body = body;
            this.request = request;
            this.started = started;
        }

        Map<String, Object> object() throws EsProtocolException {
            return parse(OBJECT_TYPE, "object");
        }

        private <T> T parse(TypeReference<T> type, String name) throws EsProtocolException {
            try {
                T root = RESPONSE_MAPPER.readValue(body, type);
                if (root != null) return root;
            } catch (IOException error) {
                throw protocol("Invalid Elasticsearch JSON " + name, error);
            }
            throw protocol("Expected an Elasticsearch JSON " + name);
        }

        EsProtocolException protocol(String message) {
            return protocol(message, null);
        }

        EsProtocolException protocol(String message, Throwable cause) {
            EsProtocolException failure = request.protocol(message, cause);
            if (status >= 200 && status < 300) logFailure(failure, request, status, started);
            return failure;
        }

        EsProtocolException itemProtocol(String message, String index, String docId) {
            return new EsProtocolException(message, request.method, request.path, index, docId, null);
        }

        EsServerException operationFailure(Object error, String reason) {
            EsServerException failure = serverError(status, error, reason, body, request, null);
            logFailure(failure, request, status, started);
            return failure;
        }

        EsServerException itemFailure(int status, Map<?, ?> item, String index, String docId) {
            Request itemRequest = new Request(request.method, request.path, request.operation, index, docId);
            return serverError(status, item.get("error"), "Bulk action failed", JsonUtil.toJson(item), itemRequest, null);
        }
    }

    private static final class Request {

        private final String method;
        private final String path;
        private final String operation;
        private final String index;
        private final String docId;

        private Request(String method, String rawPath, String index) {
            this.method = method;
            this.path = rawPath.split("[?#]", 2)[0];
            String[] parts = path.split("/", -1);
            boolean indexPath = parts.length >= 3 && !parts[1].isEmpty() && !parts[1].startsWith("_");
            this.index = index != null ? index : indexPath ? parts[1] : null;
            String api = indexPath ? parts[2] : parts.length >= 2 ? parts[1] : "";
            this.operation = "".equals(api) ? "cluster_info" : api;
            this.docId = indexPath && parts.length == 4
                    && ("_doc".equals(api) || "_create".equals(api) || "_update".equals(api))
                    ? decodePathSegment(parts[3]) : null;
        }

        private Request(String method, String path, String operation, String index, String docId) {
            this.method = method;
            this.path = path;
            this.operation = operation;
            this.index = index;
            this.docId = docId;
        }

        private boolean isSuccessfulNotFound(Map<String, Object> root) {
            if (!"DELETE".equals(method)) return false;
            if ("_doc".equals(operation) && docId != null) return "not_found".equals(root.get("result"));
            Object freed = root.get("num_freed");
            return "/_search/scroll".equals(path) && Boolean.TRUE.equals(root.get("succeeded"))
                    && freed instanceof Number && ((Number) freed).doubleValue() == 0;
        }

        private EsTransportException transport(Throwable cause) {
            return new EsTransportException(failureKind(cause), method, path, index, docId, cause);
        }

        private EsProtocolException protocol(String message, Throwable cause) {
            return new EsProtocolException(message, method, path, index, docId, cause);
        }

        private static String decodePathSegment(String value) {
            try {
                return URI.create("/" + value).getPath().substring(1);
            } catch (IllegalArgumentException error) {
                return null;
            }
        }
    }

    static TransportFailureKind failureKind(Throwable cause) {
        TransportFailureKind kind = TransportFailureKind.UNKNOWN;
        for (Throwable error = cause; error != null; error = error.getCause()) {
            if (error instanceof SocketTimeoutException || error instanceof TimeoutException) {
                return TransportFailureKind.TIMEOUT;
            }
            if (error instanceof UnknownHostException) return TransportFailureKind.DNS;
            if (error instanceof SSLException) kind = TransportFailureKind.TLS;
            if (kind != TransportFailureKind.TLS && (error instanceof ConnectException
                    || error instanceof NoRouteToHostException)) kind = TransportFailureKind.CONNECT;
            if (kind == TransportFailureKind.UNKNOWN && error instanceof IOException) kind = TransportFailureKind.IO;
        }
        return kind;
    }
}
