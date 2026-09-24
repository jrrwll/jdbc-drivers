package org.dreamcat.elasticsearch.exception;

/** The response was received but does not match the expected Elasticsearch response format. */
public final class EsProtocolException extends EsJdbcException {

    private static final long serialVersionUID = 1L;

    public EsProtocolException(String message, String method, String path, String index, String docId,
            Throwable cause) {
        super(message, "58000", 0, cause, method, path, index, docId);
    }
}
