package org.dreamcat.elasticsearch.exception;

import java.sql.SQLException;

/** Base for driver exceptions with optional Elasticsearch request context. */
public abstract class EsJdbcException extends SQLException {

    private static final long serialVersionUID = 1L;

    private final String requestMethod;
    private final String requestPath;
    private final String index;
    private final String docId;

    EsJdbcException(String message, String state, int vendorCode, Throwable cause, String requestMethod,
            String requestPath, String index, String docId) {
        super(message, state, vendorCode, cause);
        this.requestMethod = requestMethod;
        this.requestPath = requestPath;
        this.index = index;
        this.docId = docId;
    }

    public String getRequestMethod() {
        return requestMethod;
    }

    /** Logical Elasticsearch API path, without the endpoint, query parameters or proxy credentials. */
    public String getRequestPath() {
        return requestPath;
    }

    public String getIndex() {
        return index;
    }

    public String getDocId() {
        return docId;
    }
}
