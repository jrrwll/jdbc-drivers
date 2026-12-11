package org.dreamcat.elasticsearch.jdbc;

import lombok.extern.slf4j.Slf4j;
import org.dreamcat.elasticsearch.client.EsSearchClient;
import org.dreamcat.elasticsearch.client.EsUpdateClient;
import org.dreamcat.elasticsearch.client.SearchResult;
import org.dreamcat.elasticsearch.sql.SqlCommand;
import org.dreamcat.elasticsearch.sql.SqlCommands;
import org.dreamcat.elasticsearch.sql.SqlDelete;
import org.dreamcat.elasticsearch.sql.SqlInsert;
import org.dreamcat.elasticsearch.sql.SqlQuery;
import org.dreamcat.elasticsearch.sql.SqlScroll;
import org.dreamcat.elasticsearch.sql.SqlUpdate;

import java.lang.reflect.Proxy;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.SQLFeatureNotSupportedException;
import java.sql.SQLWarning;
import java.sql.Statement;
import java.util.Collections;

/** Shared parse-and-execute state used by JDBC Statement and PreparedStatement. */
@Slf4j
final class EsStatementExecutor {

    private final Connection connection;
    private final EsSearchClient searchClient;
    private final EsUpdateClient updateClient;
    private final EsScrollRegistry scrolls;
    private ResultSet resultSet;
    private long updateCount = -1;
    private long maxRows;
    private SQLWarning warnings;

    EsStatementExecutor(Connection connection, EsSearchClient searchClient, EsUpdateClient updateClient,
            EsScrollRegistry scrolls) {
        this.connection = connection;
        this.searchClient = searchClient;
        this.updateClient = updateClient;
        this.scrolls = scrolls;
    }

    ResultSet executeQuery(String sql) throws SQLException {
        resetExecution();
        SqlCommand command = SqlCommands.parse(sql, connection.getCatalog());
        if (!returnsRows(command)) {
            throw new SQLException("executeQuery requires SELECT or FETCH SCROLL");
        }
        resultSet = query(command);
        updateCount = -1;
        return resultSet;
    }

    boolean execute(String sql) throws SQLException {
        resetExecution();
        SqlCommand command = SqlCommands.parse(sql, connection.getCatalog());
        if (returnsRows(command)) {
            resultSet = query(command);
            updateCount = -1;
            return true;
        }
        update(command);
        return false;
    }

    long executeUpdate(String sql) throws SQLException {
        resetExecution();
        SqlCommand command = SqlCommands.parse(sql, connection.getCatalog());
        if (returnsRows(command)) {
            throw new SQLException("executeUpdate requires UPDATE, INSERT, DELETE or CLOSE SCROLL");
        }
        return update(command);
    }

    SQLWarning getWarnings() {
        return warnings;
    }

    void clearWarnings() {
        warnings = null;
    }

    private void resetExecution() throws SQLException {
        closeResultSet();
        updateCount = -1;
        clearWarnings();
    }

    ResultSet getResultSet() {
        return resultSet;
    }

    long getUpdateCount() {
        return updateCount;
    }

    void setMaxRows(long value) {
        maxRows = value;
    }

    long getMaxRows() {
        return maxRows;
    }

    boolean getMoreResults(int mode) throws SQLException {
        if (mode == Statement.KEEP_CURRENT_RESULT) {
            throw new SQLFeatureNotSupportedException("Keeping multiple results is not supported");
        }
        if (mode != Statement.CLOSE_CURRENT_RESULT && mode != Statement.CLOSE_ALL_RESULTS) {
            throw new SQLException("Invalid result closing mode");
        }
        closeResultSet();
        updateCount = -1;
        return false;
    }

    void close() throws SQLException {
        closeResultSet();
        updateCount = -1;
        clearWarnings();
    }

    private static boolean returnsRows(SqlCommand command) {
        return command instanceof SqlQuery || command instanceof SqlScroll && !((SqlScroll) command).close;
    }

    private ResultSet query(SqlCommand command) throws SQLException {
        SearchResult result = command instanceof SqlScroll ? scrolls.fetch((SqlScroll) command, maxRows)
                : select((SqlQuery) command);
        if (result.warning != null) {
            warnings = new SQLWarning(result.warning, "01000");
        }
        return (ResultSet) Proxy.newProxyInstance(EsStatementExecutor.class.getClassLoader(),
                new Class<?>[]{ResultSet.class, EsPageInfo.class}, new EsResultSetHandler(result));
    }

    private SearchResult select(SqlQuery query) throws SQLException {
        if (query.scroll != null) {
            return scrolls.open(query, maxRows);
        }
        SearchResult result;
        if (query.isConnectionProbe()) {
            result = new SearchResult(query.columns, query.probeRow == null ? Collections.emptyList()
                    : Collections.singletonList(query.probeRow));
        } else {
            if (maxRows > 0) {
                query.body.put("size", (int) Math.min(maxRows, (Integer) query.body.get("size")));
            }
            result = searchClient.search(query);
        }
        if (maxRows > 0 && result.rows.size() > maxRows) {
            return result.limitRows((int) maxRows);
        }
        return result;
    }

    private long update(SqlCommand command) throws SQLException {
        closeResultSet();
        if (command instanceof SqlScroll) {
            scrolls.close(((SqlScroll) command).name);
            updateCount = 0;
        } else if (command instanceof SqlUpdate) {
            updateCount = updateClient.update((SqlUpdate) command);
        } else if (command instanceof SqlInsert) {
            updateCount = updateClient.insert((SqlInsert) command);
        } else if (command instanceof SqlDelete) {
            SqlDelete delete = (SqlDelete) command;
            if (!delete.ignoredFields.isEmpty()) {
                String message = "DELETE ignores equality conditions on fields " + delete.ignoredFields
                        + "; documents are deleted only by _id";
                warnings = new SQLWarning(message, "01000");
                log.warn(message);
            }
            updateCount = updateClient.delete(delete);
        } else {
            throw new SQLException("Unsupported write statement");
        }
        return updateCount;
    }

    private void closeResultSet() throws SQLException {
        if (resultSet != null) {
            resultSet.close();
        }
        resultSet = null;
    }
}
