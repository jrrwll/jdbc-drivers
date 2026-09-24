package org.dreamcat.elasticsearch;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import org.dreamcat.common.json.JsonUtil;
import org.dreamcat.elasticsearch.jdbc.EsPageInfo;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.math.BigInteger;
import java.net.InetSocketAddress;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.SQLTransientException;
import java.sql.Statement;
import java.util.Arrays;
import java.util.Base64;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Queue;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

class PaginationIntegrationTest {

    private static final String OPEN = "SELECT title AS label FROM records WITH SCROLL export KEEP ALIVE '1m' BATCH "
            + "SIZE 2";
    private static final String FETCH = "FETCH SCROLL export";
    private static final String CLOSE = "CLOSE SCROLL export";
    private static final String HIT = "{\"_id\":\"first\",\"_source\":{\"title\":\"one\"}}";
    private final Queue<Request> requests = new ConcurrentLinkedQueue<>();
    private final Queue<Reply> replies = new ConcurrentLinkedQueue<>();
    private HttpServer server;
    private ExecutorService workers;
    private String endpoint;

    @BeforeEach
    void start() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        workers = Executors.newCachedThreadPool();
        server.setExecutor(workers);
        server.createContext("/", this::handle);
        server.start();
        endpoint = "127.0.0.1:" + server.getAddress().getPort();
    }

    @AfterEach
    void stop() {
        server.stop(0);
        workers.shutdownNow();
    }

    @Test
    void roundTripsSortValuesFromUnprojectedFields() throws Exception {
        String hit = "{\"_source\":{\"title\":\"one\"},\"sort\":[1796947200000,\"00'1\",18446744073709551615,null]}";
        reply(200, page(null, hit));
        reply(200, page(null, ""));
        String sorted = "SELECT title FROM records ORDER BY updated_at DESC, biz_id ASC, unsigned_id, optional_id";
        try (Connection connection = connect(); Statement statement = connection.createStatement();
                ResultSet first = statement.executeQuery(sorted + " LIMIT 1");
                PreparedStatement next = connection.prepareStatement(sorted + " /* ? SEARCH_AFTER (0) */"
                        + " SEARCH_AFTER (?, ?, ?, ?) LIMIT 1; -- ?")) {
            assertTrue(first.next());
            assertEquals("one", first.getString(1));
            List<Object> sort = first.unwrap(EsPageInfo.class).getLastSortValues();
            assertEquals(Arrays.asList(1796947200000L, "00'1", new BigInteger("18446744073709551615"), null), sort);
            assertEquals(4, next.getParameterMetaData().getParameterCount());
            assertThrows(SQLException.class, next::executeQuery);
            for (int index = 0; index < sort.size(); index++) {
                next.setObject(index + 1, sort.get(index));
            }
            try (ResultSet last = next.executeQuery()) {
                assertFalse(last.next());
                assertTrue(last.unwrap(EsPageInfo.class).getLastSortValues().isEmpty());
            }
            assertEquals(0, request("POST", "/records/_search").get("from"));
            Map<String, Object> continuation = request("POST", "/records/_search");
            assertFalse(continuation.containsKey("from"));
            assertEquals(sort, continuation.get("search_after"));
        }
    }

    @Test
    void sendsTopAndScoreSortAndReturnsEmptyForTopZero() throws Exception {
        try (Connection connection = connect(); Statement statement = connection.createStatement()) {
            reply(200, page(null, HIT));
            try (ResultSet rows = statement.executeQuery("SELECT TOP 2 title FROM records ORDER BY SCORE() DESC")) {
                assertTrue(rows.next());
                assertEquals("one", rows.getString(1));
            }
            Map<String, Object> request = request("POST", "/records/_search");
            assertEquals(2, request.get("size"));
            assertEquals(Collections.singletonList(Collections.singletonMap("_score", "desc")), request.get("sort"));
            reply(200, page(null, ""));
            try (ResultSet rows = statement.executeQuery("SELECT TOP 0 * FROM records")) {
                assertFalse(rows.next());
            }
            assertEquals(0, request("POST", "/records/_search").get("size"));
            try (ResultSet probe = statement.executeQuery("SELECT TOP 0 1 AS ping")) {
                assertFalse(probe.next());
                assertEquals("ping", probe.getMetaData().getColumnLabel(1));
            }
            assertTrue(requests.isEmpty());
        }
    }

    @Test
    void rejectsInvalidPagingAndPartialSearchResults() throws Exception {
        try (Connection connection = connect(); Statement statement = connection.createStatement()) {
            for (String sql : Arrays.asList("SELECT * FROM records SEARCH_AFTER (1)",
                    "SELECT * FROM records ORDER BY title SEARCH_AFTER (1, 2)",
                    "SELECT * FROM records ORDER BY title SEARCH_AFTER (1) LIMIT 2 OFFSET 0",
                    "SELECT * FROM records ORDER BY title SEARCH_AFTER (1) LIMIT 0, 2",
                    "SELECT * FROM records ORDER BY title SEARCH_AFTER (1) "
                            + "WITH SCROLL export KEEP ALIVE '1m' BATCH SIZE 2",
                    "SELECT * FROM records ORDER BY _id WITH SCROLL export KEEP ALIVE '1m' BATCH SIZE 2",
                    OPEN.replace("BATCH SIZE 2", "BATCH SIZE 0"), OPEN.replace("'1m'", "'0m'"))) {
                assertThrows(SQLException.class, () -> statement.executeQuery(sql), sql);
            }
            assertTrue(requests.isEmpty());
            reply(200, "{\"timed_out\":true,\"hits\":{\"hits\":[]}}");
            assertThrows(SQLException.class, () -> statement.executeQuery("SELECT * FROM records ORDER BY title"));
        }
    }

    @Test
    void keepsProjectionAndLatestIdThroughKibanaAndCleansEmptyBatch() throws Exception {
        String config = "{\"scheme\":\"http\",\"method\":\"POST\","
                + "\"query_params\":{\"path\":\"$path\",\"method\":\"$method\"}}";
        String url = "jdbc:kibana://" + endpoint + "/proxy?config="
                + Base64.getEncoder().encodeToString(config.getBytes(StandardCharsets.UTF_8));
        reply(200, page("start", HIT));
        reply(200, page("next", HIT));
        reply(200, page("last", ""));
        reply(200, "{\"succeeded\":true,\"num_freed\":1}");
        try (Connection connection = new Driver().connect(url, null);
                Statement opener = connection.createStatement(); Statement reader = connection.createStatement()) {
            try (ResultSet first = opener.executeQuery(OPEN)) {
                assertTrue(first.next());
                assertEquals("one", first.getString("label"));
            }
            assertThrows(SQLException.class, () -> reader.executeQuery(OPEN.replace("export", "EXPORT")));
            reader.setMaxRows(1);
            assertThrows(SQLException.class, () -> reader.executeQuery(FETCH));
            reader.setMaxRows(0);
            try (ResultSet next = reader.executeQuery("FETCH SCROLL EXPORT KEEP ALIVE '2m'")) {
                assertTrue(next.next());
                assertEquals("one", next.getString("label"));
            }
            try (ResultSet last = reader.executeQuery(FETCH)) {
                assertFalse(last.next());
                assertEquals("label", last.getMetaData().getColumnLabel(1));
            }
            assertThrows(SQLException.class, () -> reader.executeQuery(FETCH));
            assertEquals(0, reader.executeUpdate(CLOSE));
            Map<String, Object> opened = request("POST", "/records/_search?scroll=1m");
            assertEquals(2, opened.get("size"));
            assertEquals(Collections.singletonList(Collections.singletonMap("_doc", "asc")), opened.get("sort"));
            assertFalse(opened.containsKey("from"));
            assertFetch("start", "2m");
            assertFetch("next", "2m");
            assertClear("last");
            assertTrue(requests.isEmpty());
        }
    }

    @Test
    void isolatesConnectionsAndSerializesOnlyTheSameCursor() throws Exception {
        CountDownLatch fetching = new CountDownLatch(1);
        CountDownLatch sendPage = new CountDownLatch(1);
        try (Connection connection = connect(); Connection other = connect(); Statement first =
                connection.createStatement();
                Statement parallel = connection.createStatement(); Statement separate = other.createStatement()) {
            reply(200, page("shared", HIT));
            first.executeQuery(OPEN).close();
            assertThrows(SQLException.class, () -> separate.executeQuery(FETCH));
            reply(200, page("separate", HIT));
            separate.executeQuery(OPEN).close();
            blockFetch(fetching, sendPage, "advanced");
            Future<?> inFlight = workers.submit(() -> {
                first.executeQuery(FETCH).close();
                return null;
            });
            try {
                assertTrue(fetching.await(5, TimeUnit.SECONDS));
                assertThrows(SQLTransientException.class, () -> parallel.executeQuery(FETCH));
                assertThrows(SQLTransientException.class, () -> parallel.executeUpdate(CLOSE));
                reply(200, page("different", HIT));
                parallel.executeQuery(OPEN.replace("export", "different")).close();
                reply(200, "{\"succeeded\":true,\"num_freed\":1}");
                assertEquals(0, separate.executeUpdate(CLOSE));
            } finally {
                sendPage.countDown();
            }
            inFlight.get(5, TimeUnit.SECONDS);
            request("POST", "/records/_search?scroll=1m");
            request("POST", "/records/_search?scroll=1m");
            assertFetch("shared", "1m");
            request("POST", "/records/_search?scroll=1m");
            assertClear("separate");
            reply(200, "{\"succeeded\":true,\"num_freed\":1}");
            reply(200, "{\"succeeded\":true,\"num_freed\":1}");
            connection.close();
            Object firstId = request("DELETE", "/_search/scroll").get("scroll_id");
            Object secondId = request("DELETE", "/_search/scroll").get("scroll_id");
            assertTrue(Arrays.asList(firstId, secondId).containsAll(Arrays.asList(
                    Collections.singletonList("advanced"), Collections.singletonList("different"))));
        }
    }

    @Test
    void connectionCloseWaitsForInFlightFetchAndClearsLatestId() throws Exception {
        CountDownLatch fetching = new CountDownLatch(1);
        CountDownLatch sendPage = new CountDownLatch(1);
        try (Connection connection = connect(); Statement statement = connection.createStatement()) {
            reply(200, page("before_close", HIT));
            statement.executeQuery(OPEN).close();
            blockFetch(fetching, sendPage, "after_fetch");
            Future<?> inFlight = workers.submit(() -> {
                statement.executeQuery(FETCH).close();
                return null;
            });
            Future<?> closing;
            try {
                assertTrue(fetching.await(5, TimeUnit.SECONDS));
                reply(200, "{\"succeeded\":true,\"num_freed\":1}");
                closing = workers.submit(() -> {
                    connection.close();
                    return null;
                });
                long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
                while (!connection.isClosed() && System.nanoTime() < deadline) {
                    Thread.sleep(5);
                }
                assertTrue(connection.isClosed());
                assertFalse(closing.isDone());
                assertEquals(2, requests.size());
                assertThrows(SQLException.class, connection::createStatement);
            } finally {
                sendPage.countDown();
            }
            inFlight.get(5, TimeUnit.SECONDS);
            closing.get(5, TimeUnit.SECONDS);
            request("POST", "/records/_search?scroll=1m");
            assertFetch("before_close", "1m");
            assertClear("after_fetch");
        }
    }

    @Test
    void expiresConfirmedMissingCursorsAndDoesNotRetryAmbiguousFailures() throws Exception {
        try (Connection connection = connect(); Statement statement = connection.createStatement()) {
            reply(200, page("expired", HIT));
            statement.executeQuery(OPEN).close();
            reply(404, "{\"error\":{\"type\":\"search_phase_execution_exception\","
                    + "\"root_cause\":[{\"type\":\"search_context_missing_exception\"}]}}");
            assertEquals("24000", assertThrows(SQLException.class, () -> statement.executeQuery(FETCH)).getSQLState());
            reply(200, page("known", HIT));
            statement.executeQuery(OPEN).close();
            reply(503, "{\"error\":\"busy upstream\"}");
            assertEquals(503, assertThrows(SQLException.class, () -> statement.executeQuery(FETCH)).getErrorCode());
            assertThrows(SQLException.class, () -> statement.executeQuery(FETCH));
            reply(404, "{\"succeeded\":true,\"num_freed\":0}");
            assertEquals(0, statement.executeUpdate(CLOSE));
            request("POST", "/records/_search?scroll=1m");
            assertFetch("expired", "1m");
            request("POST", "/records/_search?scroll=1m");
            assertFetch("known", "1m");
            assertClear("known");
            assertTrue(requests.isEmpty());
        }
    }

    private Connection connect() throws SQLException {
        return new Driver().connect("jdbc:es://" + endpoint, null);
    }

    private void handle(HttpExchange exchange) throws IOException {
        try {
            String method = exchange.getRequestMethod();
            String path = exchange.getRequestURI().toString();
            if (path.startsWith("/proxy?")) {
                for (String parameter : exchange.getRequestURI().getRawQuery().split("&")) {
                    String[] pair = parameter.split("=", 2);
                    String value = URLDecoder.decode(pair[1], "UTF-8");
                    if ("method".equals(pair[0])) {
                        method = value;
                    } else if ("path".equals(pair[0])) {
                        path = value;
                    }
                }
            }
            if ("/".equals(path) || path.endsWith("/_mapping")) {
                send(exchange, 200, "{\"cluster_name\":\"test\"}");
                return;
            }
            ByteArrayOutputStream body = new ByteArrayOutputStream();
            try (InputStream input = exchange.getRequestBody()) {
                byte[] buffer = new byte[1024];
                int count;
                while ((count = input.read(buffer)) != -1) {
                    body.write(buffer, 0, count);
                }
            }
            requests.add(new Request(method, path, JsonUtil.fromJsonObject(body.toString("UTF-8"))));
            Reply reply = replies.poll();
            if (reply == null) {
                send(exchange, 400, "{\"error\":\"unexpected request\"}");
            } else {
                reply.send(exchange);
            }
        } finally {
            exchange.close();
        }
    }

    private Map<String, Object> request(String method, String path) {
        Request request = requests.remove();
        assertEquals(method, request.method);
        assertEquals(path, request.path);
        return request.body;
    }

    private void assertFetch(String id, String keepAlive) {
        Map<String, Object> body = request("POST", "/_search/scroll");
        assertEquals(id, body.get("scroll_id"));
        assertEquals(keepAlive, body.get("scroll"));
    }

    private void assertClear(String id) {
        assertEquals(Collections.singletonList(id), request("DELETE", "/_search/scroll").get("scroll_id"));
    }

    private void reply(int status, String json) {
        replies.add(exchange -> send(exchange, status, json));
    }

    private void blockFetch(CountDownLatch fetching, CountDownLatch sendPage, String id) {
        replies.add(exchange -> {
            fetching.countDown();
            try {
                if (!sendPage.await(10, TimeUnit.SECONDS)) {
                    throw new IOException("Test did not release blocked fetch");
                }
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                throw new IOException(interrupted);
            }
            send(exchange, 200, page(id, HIT));
        });
    }

    private static void send(HttpExchange exchange, int status, String json) throws IOException {
        byte[] bytes = json.getBytes(StandardCharsets.UTF_8);
        exchange.sendResponseHeaders(status, bytes.length);
        exchange.getResponseBody().write(bytes);
    }

    private static String page(String id, String hits) {
        return "{" + (id == null ? "" : "\"_scroll_id\":\"" + id + "\",") + "\"hits\":{\"hits\":[" + hits + "]}}";
    }

    private interface Reply {

        void send(HttpExchange exchange) throws IOException;
    }

    private static final class Request {

        private final String method;
        private final String path;
        private final Map<String, Object> body;

        private Request(String method, String path, Map<String, Object> body) {
            this.method = method;
            this.path = path;
            this.body = body;
        }
    }
}
