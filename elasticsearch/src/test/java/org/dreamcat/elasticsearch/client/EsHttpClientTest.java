package org.dreamcat.elasticsearch.client;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.sun.net.httpserver.HttpServer;
import org.dreamcat.elasticsearch.config.EsConfig;
import org.dreamcat.elasticsearch.exception.EsServerException;
import org.dreamcat.elasticsearch.exception.EsTransportException;
import org.junit.jupiter.api.Test;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.sql.SQLException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

class EsHttpClientTest {

    @Test
    void refreshesMappingAfterOneMinute() throws Exception {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        AtomicInteger requests = new AtomicInteger();
        server.createContext("/records/_mapping", exchange -> {
            byte[] data = ("{\"generation\":" + requests.incrementAndGet() + "}").getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, data.length);
            try (java.io.OutputStream output = exchange.getResponseBody()) {
                output.write(data);
            }
        });
        server.start();
        try {
            EsHttpClient client = new EsHttpClient(EsConfig.parse("jdbc:es://127.0.0.1:"
                    + server.getAddress().getPort(), null));
            AtomicLong clock = new AtomicLong();
            EsMappingCache cache = new EsMappingCache(client, clock::get);
            assertEquals(1, cache.get("records").get("generation"));
            clock.set(TimeUnit.SECONDS.toNanos(59));
            assertEquals(1, cache.get("records").get("generation"));
            clock.set(TimeUnit.MINUTES.toNanos(1));
            assertEquals(2, cache.get("records").get("generation"));
            cache.close();
            assertThrows(SQLException.class, () -> cache.get("records"));
        } finally {
            server.stop(0);
        }
    }

    @Test
    void preservesHttpStatusAndErrorBodyForGetAndPost() throws Exception {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        String detail = "{\"error\":{\"type\":\"index_not_found_exception\",\"reason\":\"no such index [不存在]\"}}";
        for (int status : new int[]{400, 401, 403, 404, 500}) {
            server.createContext("/status" + status, exchange -> {
                byte[] data = detail.getBytes(StandardCharsets.UTF_8);
                exchange.getResponseHeaders().set("Content-Type", "application/json");
                exchange.sendResponseHeaders(status, data.length);
                try (java.io.OutputStream output = exchange.getResponseBody()) {
                    output.write(data);
                }
            });
        }
        server.createContext("/empty", exchange -> {
            exchange.sendResponseHeaders(502, -1);
            exchange.close();
        });
        server.createContext("/proxy", exchange -> {
            byte[] data = "<html>upstream unavailable</html>".getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(503, data.length);
            try (java.io.OutputStream output = exchange.getResponseBody()) {
                output.write(data);
            }
        });
        server.start();
        try {
            EsHttpClient client = new EsHttpClient(EsConfig.parse("jdbc:es://127.0.0.1:"
                    + server.getAddress().getPort(), null));
            for (int status : new int[]{400, 401, 403, 404, 500}) {
                String path = "/status" + status;
                for (String method : new String[]{"GET", "POST"}) {
                    EsServerException error = assertThrows(EsServerException.class, () -> {
                        if ("GET".equals(method)) {
                            client.get(path);
                        } else {
                            client.postJson(path, "{}");
                        }
                    });
                    assertTrue(error.getMessage().contains(method + " " + path));
                    assertTrue(error.getMessage().contains("HTTP " + status));
                    assertEquals(detail, error.getResponseBody());
                    assertEquals("index_not_found_exception", error.getErrorType());
                    assertEquals("no such index [不存在]", error.getReason());
                    assertEquals(status, error.getErrorCode());
                    assertEquals("58000", error.getSQLState());
                }
            }
            SQLException empty = assertThrows(SQLException.class, () -> client.get("/empty"));
            assertEquals(502, empty.getErrorCode());
            assertTrue(empty.getMessage().contains("HTTP 502"));
            EsServerException proxy = assertThrows(EsServerException.class, () -> client.postJson("/proxy", "{}"));
            assertTrue(proxy.getResponseBody().contains("upstream unavailable"));
        } finally {
            server.stop(0);
        }
    }

    @Test
    void preservesNetworkFailureCauseAndRequestContext() throws Exception {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        int port = server.getAddress().getPort();
        server.start();
        server.stop(0);
        EsHttpClient client = new EsHttpClient(EsConfig.parse("jdbc:es://127.0.0.1:" + port, null));
        EsTransportException error = assertThrows(EsTransportException.class,
                () -> client.postJson("/records/_search", "{}"));
        assertEquals("08006", error.getSQLState());
        assertNotNull(error.getCause());
        assertEquals(EsTransportException.TransportFailureKind.CONNECT, error.getFailureKind());
        assertEquals("records", error.getIndex());
        assertTrue(error.getMessage().contains("/records/_search"));
    }
    @Test
    void distinguishesWrappedTimeoutDnsAndTlsFailures() {
        java.io.IOException timeout = new java.io.IOException(new java.net.SocketTimeoutException());
        assertEquals(EsTransportException.TransportFailureKind.TIMEOUT, EsHttpClient.failureKind(timeout));
        assertEquals("HYT00", new EsTransportException(EsHttpClient.failureKind(timeout), "GET", "/", null, null,
                timeout).getSQLState());
        assertEquals(EsTransportException.TransportFailureKind.DNS, EsHttpClient.failureKind(
                new java.io.IOException(new java.net.UnknownHostException())));
        assertEquals(EsTransportException.TransportFailureKind.TLS, EsHttpClient.failureKind(
                new javax.net.ssl.SSLHandshakeException("handshake failed")));
    }

}
