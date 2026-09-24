package org.dreamcat.elasticsearch.jdbc;

import org.dreamcat.elasticsearch.client.EsHttpClient;
import org.dreamcat.elasticsearch.client.EsMappingCache;
import org.dreamcat.elasticsearch.client.EsSearchClient;
import org.dreamcat.elasticsearch.client.EsUpdateClient;
import org.dreamcat.elasticsearch.config.EsConfig;
import org.dreamcat.elasticsearch.exception.EsSqlException;

import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.sql.Connection;
import java.sql.DatabaseMetaData;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.sql.SQLFeatureNotSupportedException;
import java.sql.Statement;

public final class EsConnectionHandler implements InvocationHandler {

    private final EsConfig config;
    private final EsSearchClient client;
    private final EsUpdateClient updateClient;
    private final EsHttpClient http;
    private final EsMappingCache mappings;
    private final EsScrollRegistry scrolls;
    private EsDatabaseMetaDataHandler metadata;
    private boolean autoCommit = true;

    public EsConnectionHandler(EsConfig config, boolean supportsSearchFields) {
        this.config = config;
        this.http = new EsHttpClient(config);
        this.mappings = new EsMappingCache(http);
        this.client = new EsSearchClient(config, mappings, supportsSearchFields);
        this.scrolls = new EsScrollRegistry(client);
        this.updateClient = new EsUpdateClient(config);
    }

    @Override
    public Object invoke(Object proxy, Method method, Object[] args) throws Throwable {
        if (method.getDeclaringClass() == Object.class) {
            return JdbcSupport.objectMethod(proxy, method, args, "ESConnection[" + config.endpoint + "]");
        }
        switch (method.getName()) {
            case "close":
                try {
                    scrolls.closeAll();
                } finally {
                    mappings.close();
                }
                return null;
            case "isClosed":
                return scrolls.isClosed();
            case "isValid":
                if ((Integer) args[0] < 0) {
                    throw new EsSqlException("Timeout must not be negative", "HY092");
                }
                if (scrolls.isClosed()) {
                    return false;
                }
                try {
                    http.getObject("/");
                    return true;
                } catch (SQLException e) {
                    return false;
                }
        }
        checkOpen();
        switch (method.getName()) {
            case "createStatement":
                if (args != null && args.length >= 2
                        && (((Integer) args[0]) != java.sql.ResultSet.TYPE_FORWARD_ONLY
                        || ((Integer) args[1]) != java.sql.ResultSet.CONCUR_READ_ONLY)) {
                    throw new SQLFeatureNotSupportedException("Only forward-only read-only statements are supported");
                }
                return Proxy.newProxyInstance(EsConnectionHandler.class.getClassLoader(),
                        new Class<?>[]{Statement.class},
                        new EsStatementHandler((Connection) proxy, client, updateClient, scrolls));
            case "prepareStatement":
                validatePreparedStatement(args);
                return Proxy.newProxyInstance(EsConnectionHandler.class.getClassLoader(),
                        new Class<?>[]{PreparedStatement.class},
                        new EsPreparedStatementHandler((Connection) proxy, client, updateClient, scrolls,
                                (String) args[0]));
            case "getMetaData":
                return Proxy.newProxyInstance(EsConnectionHandler.class.getClassLoader(),
                        new Class<?>[]{DatabaseMetaData.class},
                        metadata((Connection) proxy));
            case "isReadOnly":
                return false;
            case "setReadOnly":
                return null;
            case "getAutoCommit":
                return autoCommit;
            case "setAutoCommit":
                autoCommit = Boolean.TRUE.equals(args[0]);
                return null;
            case "commit":
            case "rollback":
                return null;
            case "getCatalog":
                return metadata((Connection) proxy).clusterName();
            case "setCatalog":
                if (args[0] != null && !args[0].equals(metadata((Connection) proxy).clusterName())) {
                    throw new EsSqlException("Unknown catalog: " + args[0], "3D000");
                }
                return null;
            case "getSchema":
                return null;
            case "getTransactionIsolation":
                return Connection.TRANSACTION_NONE;
            case "setTransactionIsolation":
                return null;
            case "getWarnings":
                return null;
            case "clearWarnings":
                return null;
            case "getClientInfo":
                return args == null || args.length == 0 ? new java.util.Properties() : null;
            case "unwrap":
                if (((Class<?>) args[0]).isInstance(proxy)) {
                    return proxy;
                }
                throw new SQLException("Not a wrapper for " + args[0]);
            case "isWrapperFor":
                return ((Class<?>) args[0]).isInstance(proxy);
            default:
                throw JdbcSupport.unsupported(method);
        }
    }

    private void checkOpen() throws SQLException {
        if (scrolls.isClosed()) {
            throw new SQLException("Connection is closed", "08003");
        }
    }

    private static void validatePreparedStatement(Object[] args) throws SQLException {
        if (args == null || args.length == 0 || !(args[0] instanceof String)) {
            throw new EsSqlException("SQL text is required", "HY009");
        }
        if (args.length < 2) {
            return;
        }
        if (!(args[1] instanceof Integer)) {
            throw new SQLFeatureNotSupportedException("prepareStatement generated columns are not supported");
        }
        if (args.length == 2) {
            if ((Integer) args[1] != Statement.NO_GENERATED_KEYS) {
                throw new SQLFeatureNotSupportedException("prepareStatement generated keys are not supported");
            }
            return;
        }
        if ((Integer) args[1] != java.sql.ResultSet.TYPE_FORWARD_ONLY
                || (Integer) args[2] != java.sql.ResultSet.CONCUR_READ_ONLY) {
            throw new SQLFeatureNotSupportedException("Only forward-only read-only statements are supported");
        }
    }

    private EsDatabaseMetaDataHandler metadata(Connection connection) {
        if (metadata == null) {
            metadata = new EsDatabaseMetaDataHandler(connection, config, mappings);
        }
        return metadata;
    }
}
