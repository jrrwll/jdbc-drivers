package org.dreamcat.elasticsearch.exception;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/** Elasticsearch or its proxy returned an HTTP error or reported an operation failure. */
public final class EsServerException extends EsJdbcException {

    private static final long serialVersionUID = 1L;
    private static final int MAX_BODY_LENGTH = 500;

    private final int statusCode;
    private final String errorType;
    private final String reason;
    private final List<String> rootCauseTypes;
    private final String responseBody;

    public EsServerException(int statusCode, String errorType, String reason, List<String> rootCauseTypes,
            String responseBody, String method, String path, String index, String docId, Throwable cause) {
        super("Elasticsearch " + method + " " + path + " (HTTP " + statusCode + ")"
                + (errorType == null ? "" : ": " + errorType), sqlState(errorType), statusCode, cause,
                method, path, index, docId);
        this.statusCode = statusCode;
        this.errorType = errorType;
        this.reason = reason;
        this.rootCauseTypes = Collections.unmodifiableList(new ArrayList<>(rootCauseTypes));
        this.responseBody = truncate(responseBody);
    }

    private static String sqlState(String type) {
        if ("security_exception".equals(type) || "authentication_exception".equals(type)
                || "authorization_exception".equals(type)) {
            return "28000";
        }
        if ("parsing_exception".equals(type) || "x_content_parse_exception".equals(type)
                || "query_shard_exception".equals(type)) {
            return "42000";
        }
        return "58000";
    }

    private static String truncate(String body) {
        if (body == null || body.length() <= MAX_BODY_LENGTH) return body;
        int end = Character.isHighSurrogate(body.charAt(MAX_BODY_LENGTH - 1)) ? MAX_BODY_LENGTH - 1 : MAX_BODY_LENGTH;
        return body.substring(0, end);
    }

    /** HTTP status, or the item status for a Bulk API failure. */
    public int getStatusCode() { return statusCode; }

    public String getErrorType() { return errorType; }

    /** Server-provided reason; may contain data from the original request. */
    public String getReason() { return reason; }

    public List<String> getRootCauseTypes() { return rootCauseTypes; }

    /** Diagnostic body excerpt (at most 500 chars). May contain sensitive data; do not log by default. */
    public String getResponseBody() { return responseBody; }
}
