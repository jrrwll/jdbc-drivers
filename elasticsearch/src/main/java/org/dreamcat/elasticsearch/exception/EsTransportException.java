package org.dreamcat.elasticsearch.exception;

/** A transport failure does not tell the caller whether a write was applied. */
public final class EsTransportException extends EsJdbcException {

    private static final long serialVersionUID = 1L;

    public enum TransportFailureKind {
        CONNECT, TIMEOUT, DNS, TLS, IO, UNKNOWN
    }

    private final TransportFailureKind failureKind;

    public EsTransportException(TransportFailureKind failureKind, String method, String path, String index,
            String docId, Throwable cause) {
        super("Elasticsearch " + method + " request failed: " + path + " (" + failureKind + ")",
                failureKind == TransportFailureKind.TIMEOUT ? "HYT00" : "08006", 0, cause,
                method, path, index, docId);
        this.failureKind = failureKind;
    }

    public TransportFailureKind getFailureKind() { return failureKind; }
}
