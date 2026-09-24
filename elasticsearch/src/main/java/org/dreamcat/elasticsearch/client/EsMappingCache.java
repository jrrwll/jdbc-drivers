package org.dreamcat.elasticsearch.client;

import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.function.LongSupplier;

public final class EsMappingCache {

    private static final long TTL_NANOS = TimeUnit.MINUTES.toNanos(1);
    private static final int MAX_ENTRIES = 64;

    private final EsHttpClient http;
    private final LongSupplier clock;
    private final Map<String, Entry> entries = new LinkedHashMap<>(16, 0.75f, true);
    private final Map<String, CompletableFuture<Map<String, Object>>> pending = new HashMap<>();
    private boolean closed;

    public EsMappingCache(EsHttpClient http) {
        this(http, System::nanoTime);
    }

    EsMappingCache(EsHttpClient http, LongSupplier clock) {
        this.http = http;
        this.clock = clock;
    }

    public Map<String, Object> get(String index) throws SQLException {
        return get(index, index);
    }

    Map<String, Object> get(String indexExpression, String target) throws SQLException {
        CompletableFuture<Map<String, Object>> request;
        boolean load;
        synchronized (this) {
            if (closed) {
                throw new SQLException("Connection is closed", "08003");
            }
            Entry entry = entries.get(indexExpression);
            if (entry != null && clock.getAsLong() - entry.loadedAt < TTL_NANOS) {
                return entry.mapping;
            }
            entries.remove(indexExpression);
            request = pending.get(indexExpression);
            load = request == null;
            if (load) {
                request = new CompletableFuture<>();
                pending.put(indexExpression, request);
            }
        }
        if (!load) {
            return await(request);
        }
        try {
            Map<String, Object> mapping = freezeMap(http.getObject("/" + target + "/_mapping"));
            synchronized (this) {
                if (!closed) {
                    entries.put(indexExpression, new Entry(mapping, clock.getAsLong()));
                    if (entries.size() > MAX_ENTRIES) {
                        entries.remove(entries.keySet().iterator().next());
                    }
                }
            }
            request.complete(mapping);
            return mapping;
        } catch (SQLException | RuntimeException | Error error) {
            request.completeExceptionally(error);
            throw error;
        } finally {
            synchronized (this) {
                pending.remove(indexExpression);
            }
        }
    }

    public synchronized void close() {
        closed = true;
        entries.clear();
    }

    private static Map<String, Object> await(CompletableFuture<Map<String, Object>> request) throws SQLException {
        try {
            return request.get();
        } catch (InterruptedException error) {
            Thread.currentThread().interrupt();
            throw new SQLException("Interrupted while loading Elasticsearch mapping", error);
        } catch (ExecutionException error) {
            if (error.getCause() instanceof SQLException) {
                throw (SQLException) error.getCause();
            }
            throw new SQLException("Failed to load Elasticsearch mapping", error.getCause());
        }
    }

    private static Map<String, Object> freezeMap(Map<String, Object> values) {
        Map<String, Object> copy = new LinkedHashMap<>();
        values.forEach((name, value) -> copy.put(name, freeze(value)));
        return Collections.unmodifiableMap(copy);
    }

    @SuppressWarnings("unchecked")
    private static Object freeze(Object value) {
        if (value instanceof Map) {
            return freezeMap((Map<String, Object>) value);
        }
        if (value instanceof List) {
            List<Object> copy = new ArrayList<>();
            ((List<?>) value).forEach(item -> copy.add(freeze(item)));
            return Collections.unmodifiableList(copy);
        }
        return value;
    }

    private static final class Entry {

        private final Map<String, Object> mapping;
        private final long loadedAt;

        private Entry(Map<String, Object> mapping, long loadedAt) {
            this.mapping = mapping;
            this.loadedAt = loadedAt;
        }
    }
}
