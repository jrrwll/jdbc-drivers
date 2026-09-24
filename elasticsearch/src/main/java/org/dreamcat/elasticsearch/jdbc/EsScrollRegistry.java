package org.dreamcat.elasticsearch.jdbc;

import org.dreamcat.elasticsearch.client.EsSearchClient;
import org.dreamcat.elasticsearch.client.SearchResult;
import org.dreamcat.elasticsearch.sql.SqlQuery;
import org.dreamcat.elasticsearch.sql.SqlScroll;
import org.dreamcat.elasticsearch.exception.EsSqlException;

import java.sql.SQLException;
import java.sql.SQLTransientException;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.concurrent.locks.ReentrantLock;
import java.util.concurrent.locks.ReentrantReadWriteLock;

final class EsScrollRegistry {

    private final EsSearchClient client;
    private final ConcurrentMap<String, Cursor> cursors = new ConcurrentHashMap<>();
    private final ReentrantReadWriteLock lifecycle = new ReentrantReadWriteLock(true);
    private volatile boolean closed;

    EsScrollRegistry(EsSearchClient client) {
        this.client = client;
    }

    SearchResult open(SqlQuery query, long maxRows) throws SQLException {
        lifecycle.readLock().lock();
        try {
            checkOpen();
            String name = query.scroll.name;
            int batchSize = maxRows > 0 ? (int) Math.min(maxRows, query.scroll.batchSize) : query.scroll.batchSize;
            Cursor cursor = new Cursor(client.scroll(query), batchSize, query.scroll.keepAlive);
            cursor.lock.lock();
            try {
                if (cursors.putIfAbsent(name, cursor) != null) {
                    throw new SQLException("Scroll name is already in use: " + name, "24000");
                }
                SearchResult first;
                try {
                    first = cursor.scroll.open(batchSize);
                } catch (SQLException failure) {
                    try {
                        clear(name, cursor);
                    } catch (SQLException cleanupFailure) {
                        failure.addSuppressed(cleanupFailure);
                    }
                    throw failure;
                }
                return finishIfEmpty(name, cursor, first);
            } finally {
                cursor.lock.unlock();
            }
        } finally {
            lifecycle.readLock().unlock();
        }
    }

    SearchResult fetch(SqlScroll command, long maxRows) throws SQLException {
        return withCursor(command.name, false, cursor -> {
            if (cursor.failed) {
                throw new SQLException("Scroll cannot be continued. Close it before opening a new one: " + command.name,
                        "24000");
            }
            if (maxRows > 0 && maxRows < cursor.batchSize) {
                throw new EsSqlException("Statement maxRows is smaller than the scroll batch size", "HY092");
            }
            String keepAlive = command.keepAlive == null ? cursor.keepAlive : command.keepAlive;
            SearchResult page;
            try {
                page = cursor.scroll.fetch(keepAlive);
            } catch (EsSearchClient.ScrollExpiredException expired) {
                cursors.remove(command.name, cursor);
                throw expired;
            } catch (SQLException failure) {
                cursor.failed = true;
                throw failure;
            }
            cursor.keepAlive = keepAlive;
            return finishIfEmpty(command.name, cursor, page);
        });
    }

    void close(String name) throws SQLException {
        withCursor(name, true, cursor -> {
            clear(name, cursor);
            return null;
        });
    }

    void closeAll() throws SQLException {
        closed = true;
        lifecycle.writeLock().lock();
        try {
            SQLException firstFailure = null;
            for (Map.Entry<String, Cursor> entry : cursors.entrySet()) {
                try {
                    clear(entry.getKey(), entry.getValue());
                } catch (SQLException failure) {
                    if (firstFailure == null) {
                        firstFailure = failure;
                    } else {
                        firstFailure.addSuppressed(failure);
                    }
                }
            }
            if (firstFailure != null) {
                throw firstFailure;
            }
        } finally {
            lifecycle.writeLock().unlock();
        }
    }

    boolean isClosed() {
        return closed;
    }

    private SearchResult withCursor(String name, boolean allowMissing, CursorOperation operation) throws SQLException {
        lifecycle.readLock().lock();
        try {
            checkOpen();
            Cursor cursor = cursors.get(name);
            if (cursor == null) {
                return missing(name, allowMissing);
            }
            if (!cursor.lock.tryLock()) {
                throw new SQLTransientException("Scroll is busy: " + name, "HYT00");
            }
            try {
                return cursors.get(name) == cursor ? operation.execute(cursor) : missing(name, allowMissing);
            } finally {
                cursor.lock.unlock();
            }
        } finally {
            lifecycle.readLock().unlock();
        }
    }

    private static SearchResult missing(String name, boolean allowMissing) throws SQLException {
        if (allowMissing) {
            return null;
        }
        throw new SQLException("Unknown scroll: " + name, "24000");
    }

    private SearchResult finishIfEmpty(String name, Cursor cursor, SearchResult page) throws SQLException {
        if (page.rows.isEmpty()) {
            clear(name, cursor);
        }
        return page;
    }

    private void clear(String name, Cursor cursor) throws SQLException {
        cursor.failed = true;
        cursor.scroll.clear();
        cursors.remove(name, cursor);
    }

    private void checkOpen() throws SQLException {
        if (closed) {
            throw new SQLException("Connection is closed", "08003");
        }
    }

    @FunctionalInterface
    private interface CursorOperation {

        SearchResult execute(Cursor cursor) throws SQLException;
    }

    private static final class Cursor {

        private final ReentrantLock lock = new ReentrantLock();
        private final EsSearchClient.Scroll scroll;
        private final int batchSize;
        private String keepAlive;
        private boolean failed;

        private Cursor(EsSearchClient.Scroll scroll, int batchSize, String keepAlive) {
            this.scroll = scroll;
            this.batchSize = batchSize;
            this.keepAlive = keepAlive;
        }
    }
}
