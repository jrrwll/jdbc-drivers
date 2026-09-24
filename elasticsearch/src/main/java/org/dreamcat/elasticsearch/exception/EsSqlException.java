package org.dreamcat.elasticsearch.exception;

/** SQL syntax, translation, or local driver input error. */
public final class EsSqlException extends EsJdbcException {

    private static final long serialVersionUID = 1L;

    public EsSqlException(String message) {
        this(message, "42000", null, null);
    }

    public EsSqlException(String message, Throwable cause) {
        this(message, "42000", null, cause);
    }

    public EsSqlException(String message, String sqlState) {
        this(message, sqlState, null, null);
    }

    public EsSqlException(String message, String sqlState, String index, Throwable cause) {
        super(message, sqlState, 0, cause, null, null, index, null);
    }

    public static EsSqlException indexNotAllowed(String index) {
        return new EsSqlException("Index is not allowed by the JDBC URL: " + index, "42000", index, null);
    }
}
