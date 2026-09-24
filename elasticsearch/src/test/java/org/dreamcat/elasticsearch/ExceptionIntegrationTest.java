package org.dreamcat.elasticsearch;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import org.dreamcat.elasticsearch.client.EsHttpClient;
import org.dreamcat.elasticsearch.config.EsConfig;
import org.dreamcat.elasticsearch.exception.EsProtocolException;
import org.dreamcat.elasticsearch.exception.EsServerException;
import org.dreamcat.elasticsearch.exception.EsSqlException;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.sql.BatchUpdateException;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.SQLFeatureNotSupportedException;
import java.sql.Statement;
import java.util.Arrays;
import java.util.List;
import java.util.Queue;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.LinkedBlockingQueue;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ExceptionIntegrationTest {

    private final Queue<Reply> rootReplies = new LinkedBlockingQueue<>();
    private final Queue<Reply> replies = new LinkedBlockingQueue<>();
    private final List<String> requests = new CopyOnWriteArrayList<>();
    private HttpServer server;
    private String url;

    @BeforeEach
    void start() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", this::respond);
        server.start();
        url = "jdbc:es://127.0.0.1:" + server.getAddress().getPort();
    }

    @AfterEach
    void stop() {
        server.stop(0);
    }

    @Test
    void exposesServerErrorFromWriteAndLimitsDiagnosticBody() throws Exception {
        try (Connection connection = DriverManager.getConnection(url); Statement statement = connection.createStatement()) {
            char[] padding = new char[600];
            Arrays.fill(padding, 'x');
            String reason = "secret-" + new String(padding);
            reply(409, "{\"error\":{\"type\":\"version_conflict_engine_exception\",\"reason\":\"" + reason + "\"}}");
            EsServerException failure = assertThrows(EsServerException.class, () -> statement.executeUpdate(
                    "INSERT INTO records (_id, name) VALUES ('a/b+1', 'data')"));
            assertEquals(409, failure.getStatusCode());
            assertEquals("version_conflict_engine_exception", failure.getErrorType());
            assertEquals("58000", failure.getSQLState());
            assertEquals("POST", failure.getRequestMethod());
            assertEquals("/records/_create/a%2Fb%2B1", failure.getRequestPath());
            assertEquals("records", failure.getIndex());
            assertEquals("a/b+1", failure.getDocId());
            assertEquals(reason, failure.getReason());
            assertEquals(500, failure.getResponseBody().length());
            assertFalse(failure.getMessage().contains("secret-"));
        }
    }

    @Test
    void distinguishesInvalidSuccessBodyFromProxyAndSecurityErrors() throws Exception {
        rootReplies.add(new Reply(503, "<html>proxy unavailable</html>"));
        EsServerException unavailable = assertThrows(EsServerException.class, () -> DriverManager.getConnection(url));
        assertEquals(503, unavailable.getStatusCode());
        assertEquals("<html>proxy unavailable</html>", unavailable.getResponseBody());
        assertNotNull(unavailable.getCause());
        assertEquals(1, requests.size());

        rootReplies.add(new Reply(403, "{\"error\":{\"type\":\"security_exception\",\"reason\":\"access denied\"}}"));
        EsServerException denied = assertThrows(EsServerException.class, () -> DriverManager.getConnection(url));
        assertEquals("28000", denied.getSQLState());

        try (Connection connection = DriverManager.getConnection(url); Statement statement = connection.createStatement()) {
            reply(200, "{}");
            EsProtocolException malformed = assertThrows(EsProtocolException.class,
                    () -> statement.executeQuery("SELECT COUNT(*) FROM records"));
            assertEquals("/records/_count", malformed.getRequestPath());
            assertEquals("58000", malformed.getSQLState());
            reply(200, "{\"count\":1} trailing");
            assertNotNull(assertThrows(EsProtocolException.class,
                    () -> statement.executeQuery("SELECT COUNT(*) FROM records")).getCause());
        }
    }

    @Test
    void sqlAndParameterFailuresDoNotSendRequests() throws Exception {
        try (Connection connection = DriverManager.getConnection(url + "?index=records");
             Statement statement = connection.createStatement();
             PreparedStatement prepared = connection.prepareStatement("UPDATE records SET name = ? WHERE _id = 'a'")) {
            EsSqlException syntax = assertThrows(EsSqlException.class,
                    () -> statement.executeQuery("SELECT FROM"));
            assertEquals("42000", syntax.getSQLState());
            assertFalse(syntax.getMessage().contains("SELECT FROM"));
            assertEquals("HY009", assertThrows(EsSqlException.class, () -> statement.execute(null)).getSQLState());
            assertEquals("07001", assertThrows(EsSqlException.class, prepared::executeUpdate).getSQLState());
            assertEquals("07009", assertThrows(EsSqlException.class, () -> prepared.setString(2, "x")).getSQLState());
            assertEquals("other", assertThrows(EsSqlException.class,
                    () -> statement.executeUpdate("UPDATE other SET name = 'x' WHERE _id = 'a'")).getIndex());
            assertThrows(SQLFeatureNotSupportedException.class, statement::cancel);
            assertTrue(requests.stream().allMatch("GET /"::equals));
        }
    }

    @Test
    void reportsEveryBulkItemAndDoesNotConvertPartialFailureToWarning() throws Exception {
        try (Connection connection = DriverManager.getConnection(url); Statement statement = connection.createStatement()) {
            reply(200, "{\"items\":[{\"create\":{\"status\":409,\"error\":{\"type\":\"version_conflict_engine_exception\"}}},"
                    + "{\"create\":{\"status\":201,\"result\":\"created\"}},"
                    + "{\"update\":{\"status\":400,\"error\":{\"type\":\"mapper_parsing_exception\"}}},"
                    + "{\"update\":{\"status\":200,\"result\":\"noop\"}}]}");
            BatchUpdateException failure = assertThrows(BatchUpdateException.class, () -> statement.executeUpdate(
                    "BEGIN INSERT INTO records (_id, name) VALUES ('a', 'x'), ('b', 'y');"
                    + " UPDATE records SET name = 'z' WHERE _id = 'c'; UPDATE records SET name = 'z' WHERE _id = 'd'; END"));
            assertArrayEquals(new int[]{Statement.EXECUTE_FAILED, 1, Statement.EXECUTE_FAILED, 0},
                    failure.getUpdateCounts());
            EsServerException first = (EsServerException) failure.getNextException();
            EsServerException second = (EsServerException) first.getNextException();
            assertSame(first, failure.getCause());
            assertEquals("a", first.getDocId());
            assertEquals(409, first.getStatusCode());
            assertEquals("c", second.getDocId());
            assertEquals("mapper_parsing_exception", second.getErrorType());
            assertNull(statement.getWarnings());
            assertEquals("POST /_bulk", requests.get(requests.size() - 1));
        }
    }

    @Test
    void jdbcBatchesStopOnFirstFailureAndRetainPriorCounts() throws Exception {
        try (Connection connection = DriverManager.getConnection(url); Statement statement = connection.createStatement();
             PreparedStatement prepared = connection.prepareStatement("UPDATE records SET name = 'x' WHERE _id = ?")) {
            assertTrue(connection.getMetaData().supportsBatchUpdates());
            for (int i = 0; i < 3; i++) {
                statement.addBatch("UPDATE records SET name = 'x' WHERE _id = 'id-" + i + "'");
                prepared.setString(1, "id-" + i);
                prepared.addBatch();
            }
            for (Statement batch : new Statement[]{statement, prepared}) {
                reply(200, "{\"result\":\"updated\"}");
                reply(429, "{\"error\":{\"type\":\"es_rejected_execution_exception\"}}");
                BatchUpdateException failure = assertThrows(BatchUpdateException.class, batch::executeLargeBatch);
                assertArrayEquals(new long[]{1}, failure.getLargeUpdateCounts());
                assertEquals(429, ((EsServerException) failure.getCause()).getStatusCode());
                assertNull(batch.getWarnings());
                assertArrayEquals(new int[0], batch.executeBatch());
            }
            assertEquals(4, requests.stream().filter(request -> request.startsWith("POST ")).count());
        }
    }

    @Test
    void malformedBulkResponseDoesNotInventCountsAndDeleteNotFoundIsNotAnError() throws Exception {
        try (Connection connection = DriverManager.getConnection(url); Statement statement = connection.createStatement()) {
            reply(200, "{\"items\":[]}");
            BatchUpdateException failure = assertThrows(BatchUpdateException.class, () -> statement.executeUpdate(
                    "BEGIN UPDATE records SET name = 'x' WHERE _id = 'a'; END"));
            assertArrayEquals(new int[0], failure.getUpdateCounts());
            assertTrue(failure.getCause() instanceof EsProtocolException);
            EsHttpClient http = new EsHttpClient(EsConfig.parse(url, null));
            reply(404, "{\"result\":\"not_found\"}");
            assertEquals("{\"result\":\"not_found\"}", http.delete("/records/_doc/a"));
            reply(404, "{\"error\":{\"type\":\"index_not_found_exception\"}}");
            assertThrows(EsServerException.class, () -> http.delete("/records/_doc/a"));
        }
    }

    @Test
    void keepsPriorBulkCountsWhenDeleteByQueryReportsPartialFailure() throws Exception {
        try (Connection connection = DriverManager.getConnection(url); Statement statement = connection.createStatement()) {
            reply(200, "{\"items\":[{\"update\":{\"status\":201,\"result\":\"created\"}}]}");
            reply(200, "{\"deleted\":7,\"timed_out\":false,\"version_conflicts\":1,\"failures\":["
                    + "{\"cause\":{\"type\":\"version_conflict_engine_exception\",\"reason\":\"write conflict\"}}]}");
            BatchUpdateException failure = assertThrows(BatchUpdateException.class, () -> statement.executeUpdate(
                    "BEGIN INSERT INTO records (_id, name) VALUES ('a', 'x') ON DUPLICATE KEY UPDATE name = 'y';"
                    + " DELETE FROM records WHERE name = 'x'; UPDATE records SET name = 'z' WHERE _id = 'c'; END"));
            assertArrayEquals(new int[]{1}, failure.getUpdateCounts());
            EsServerException cause = (EsServerException) failure.getCause();
            assertEquals(200, cause.getStatusCode());
            assertEquals("version_conflict_engine_exception", cause.getErrorType());
            assertEquals("/records/_delete_by_query", cause.getRequestPath());
            assertNull(statement.getWarnings());
            assertEquals(2, requests.stream().filter(request -> request.startsWith("POST ")).count());
        }
    }

    private void reply(int status, String body) {
        replies.add(new Reply(status, body));
    }

    private void respond(HttpExchange exchange) throws IOException {
        String path = exchange.getRequestURI().getRawPath();
        requests.add(exchange.getRequestMethod() + " " + path);
        try (InputStream input = exchange.getRequestBody()) {
            byte[] buffer = new byte[1024];
            while (input.read(buffer) != -1) { /* drain */ }
        }
        Reply reply = ("/".equals(path) ? rootReplies : replies).poll();
        if (reply == null) {
            reply = new Reply(200, "/".equals(path) ? "{\"cluster_name\":\"test\",\"version\":{\"number\":\"8.0.0\"}}" : "{}");
        }
        byte[] data = reply.body.getBytes(StandardCharsets.UTF_8);
        exchange.sendResponseHeaders(reply.status, data.length);
        try (OutputStream output = exchange.getResponseBody()) {
            output.write(data);
        }
    }

    private static final class Reply {
        private final int status;
        private final String body;

        private Reply(int status, String body) {
            this.status = status;
            this.body = body;
        }
    }
}
