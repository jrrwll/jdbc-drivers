package org.dreamcat.elasticsearch.jdbc;

import lombok.extern.slf4j.Slf4j;
import org.dreamcat.elasticsearch.client.EsSearchClient;
import org.dreamcat.elasticsearch.client.EsUpdateClient;
import org.dreamcat.elasticsearch.client.SearchResult;
import org.dreamcat.elasticsearch.sql.SqlBatch;
import org.dreamcat.elasticsearch.sql.SqlCommand;
import org.dreamcat.elasticsearch.sql.SqlCommands;
import org.dreamcat.elasticsearch.sql.SqlDelete;
import org.dreamcat.elasticsearch.sql.SqlDescribe;
import org.dreamcat.elasticsearch.sql.SqlInsert;
import org.dreamcat.elasticsearch.sql.SqlQuery;
import org.dreamcat.elasticsearch.sql.SqlScroll;
import org.dreamcat.elasticsearch.sql.SqlSupport;
import org.dreamcat.elasticsearch.sql.SqlUpdate;
import org.dreamcat.elasticsearch.exception.EsSqlException;

import java.lang.reflect.Proxy;
import java.sql.BatchUpdateException;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.SQLFeatureNotSupportedException;
import java.sql.SQLSyntaxErrorException;
import java.sql.SQLWarning;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Map;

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
        SqlCommand command = parse(sql);
        if (!returnsRows(command)) {
            throw new EsSqlException("executeQuery requires SELECT, DESCRIBE, SHOW COLUMNS or FETCH SCROLL");
        }
        resultSet = query(command);
        updateCount = -1;
        return resultSet;
    }

    boolean execute(String sql) throws SQLException {
        resetExecution();
        SqlCommand command = parse(sql);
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
        SqlCommand command = parse(sql);
        if (returnsRows(command)) {
            throw new EsSqlException("executeUpdate requires UPDATE, INSERT, DELETE or CLOSE SCROLL");
        }
        return update(command);
    }

    private SqlCommand parse(String sql) throws SQLException {
        try {
            return SqlCommands.parse(sql, connection.getCatalog());
        } catch (SQLSyntaxErrorException error) {
            throw new EsSqlException("Invalid Elasticsearch SQL", error.getSQLState() == null ? "42000"
                    : error.getSQLState(), null, error);
        }
    }

    Object executeBatch(List<String> batch, boolean large) throws SQLException {
        long[] counts = new long[batch.size()];
        int completed = 0;
        try {
            resetExecution();
            for (String statement : batch) {
                counts[completed] = executeUpdate(statement);
                completed++;
            }
        } catch (SQLException error) {
            BatchUpdateException failure = new BatchUpdateException("Elasticsearch JDBC batch stopped at entry "
                    + (completed + 1), error.getSQLState(), error.getErrorCode(), Arrays.copyOf(counts, completed), error);
            failure.setNextException(error);
            throw failure;
        } finally {
            batch.clear();
        }
        if (large) return counts;
        int[] result = new int[counts.length];
        for (int i = 0; i < result.length; i++) {
            result[i] = counts[i] > Integer.MAX_VALUE ? Statement.SUCCESS_NO_INFO : (int) counts[i];
        }
        return result;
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
            throw new EsSqlException("Invalid result closing mode", "HY092");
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
        return command instanceof SqlQuery || command instanceof SqlDescribe
                || command instanceof SqlScroll && !((SqlScroll) command).close;
    }

    private ResultSet query(SqlCommand command) throws SQLException {
        SearchResult result;
        if (command instanceof SqlDescribe) {
            result = describe((SqlDescribe) command);
        } else if (command instanceof SqlScroll) {
            result = scrolls.fetch((SqlScroll) command, maxRows);
        } else {
            result = select((SqlQuery) command);
        }
        if (result.warning != null) {
            warnings = new SQLWarning(result.warning, "01000");
        }
        return (ResultSet) Proxy.newProxyInstance(EsStatementExecutor.class.getClassLoader(),
                new Class<?>[]{ResultSet.class, EsPageInfo.class}, new EsResultSetHandler(result));
    }

    private SearchResult describe(SqlDescribe command) throws SQLException {
        List<Map<String, Object>> rows = new ArrayList<>();
        String table = command.index.replace("_", "\\_");
        try (ResultSet columns = connection.getMetaData().getColumns(null, null, table, null)) {
            while ((maxRows == 0 || rows.size() < maxRows) && columns.next()) {
                Map<String, Object> row = SqlSupport.map("column", columns.getString("COLUMN_NAME"));
                row.put("type", columns.getString("TYPE_NAME"));
                rows.add(row);
            }
        }
        return new SearchResult(Arrays.asList("column", "type"), rows);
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
                Object querySize = query.body.get("size");
                long rowLimit = querySize instanceof Number
                        ? Math.min(maxRows, ((Number) querySize).longValue())
                        : Math.min(maxRows, Integer.MAX_VALUE);
                query.body.put("size", (int) rowLimit);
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
        } else if (command instanceof SqlBatch) {
            updateCount = updateClient.executeBatch((SqlBatch) command);
        } else if (command instanceof SqlDelete) {
            SqlDelete delete = (SqlDelete) command;
            updateCount = updateClient.delete(delete);
            if (!delete.ignoredConditions.isEmpty()) {
                String message = "DELETE ignores WHERE conditions " + delete.ignoredConditions
                        + " because single _id equality predicates take precedence";
                warnings = new SQLWarning(message, "01000");
                log.warn("ES JDBC ignored {} DELETE conditions in favor of an ID lookup",
                        delete.ignoredConditions.size());
            }
        } else {
            throw new EsSqlException("Unsupported write statement");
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
