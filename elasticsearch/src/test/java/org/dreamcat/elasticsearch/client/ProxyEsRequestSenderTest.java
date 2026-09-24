package org.dreamcat.elasticsearch.client;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.sun.net.httpserver.HttpServer;
import org.apache.hc.client5.http.classic.methods.HttpUriRequestBase;
import org.apache.hc.core5.net.URIBuilder;
import org.dreamcat.elasticsearch.Driver;
import org.dreamcat.elasticsearch.config.EsConfig;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

class ProxyEsRequestSenderTest {

    private static String encode(String json) {
        return Base64.getEncoder().encodeToString(json.getBytes(StandardCharsets.UTF_8));
    }

    @Test
    void resolvesDefaultsAndRejectsInvalidConfigs() throws Exception {
        String prefix = "jdbc:kibana://example.org/kibana/api/console/proxy?&config=";
        EsRequestSender sender = EsConfig.parse(prefix + encode("{\"method\":\"POST\"}"), null).requestSender;
        HttpUriRequestBase request = sender.resolve("GET", "/");
        assertEquals("https://example.org/kibana/api/console/proxy", request.getUri().toString());
        assertEquals("POST", request.getMethod());
        assertEquals("https://example.org", request.getHeader("origin").getValue());
        assertEquals("text/plain, */*; q=0.01", request.getHeader("accept").getValue());
        assertEquals("application/json", request.getHeader("content-type").getValue());
        assertEquals("kibana", request.getHeader("kbn-xsrf").getValue());
        assertNull(request.getEntity());
        for (String invalid : new String[]{"", "!", encode("not json"), encode("{}")}) {
            assertThrows(SQLException.class, () -> EsConfig.parse(prefix + invalid, null));
        }
    }

    @Test
    void forwardsConnectionProbeAndBulkBody(@TempDir Path directory) throws Exception {
        Files.write(directory.resolve(".env"), "cookie=sid=a+b==\n".getBytes(StandardCharsets.UTF_8));
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        List<List<String>> received = new CopyOnWriteArrayList<>();
        server.createContext("/space/api/console/proxy", exchange -> {
            List<String> fields = new ArrayList<>();
            fields.add(exchange.getRequestMethod());
            new URIBuilder(exchange.getRequestURI()).getQueryParams().forEach(param -> fields.add(param.getValue()));
            fields.add(exchange.getRequestHeaders().getFirst("Cookie"));
            fields.add(exchange.getRequestHeaders().getFirst("Accept"));
            ByteArrayOutputStream body = new ByteArrayOutputStream();
            try (InputStream input = exchange.getRequestBody()) {
                byte[] buffer = new byte[1024];
                int count;
                while ((count = input.read(buffer)) != -1) {
                    body.write(buffer, 0, count);
                }
            }
            fields.add(body.toString("UTF-8"));
            received.add(fields);
            byte[] response = "{}".getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, response.length);
            try (java.io.OutputStream output = exchange.getResponseBody()) {
                output.write(response);
            }
        });
        server.start();
        try {
            String endpoint = "jdbc:kibana://127.0.0.1:" + server.getAddress().getPort() + "/space/api/console/proxy";
            String url = endpoint + "?&config=" + encode("{\"scheme\":\"http\",\"method\":\"PUT\",\"dotenv_path\":\""
                    + directory.resolve(".env") + "\",\"query_params\":{\"path\":\"$path\",\"method\":\"${method}\"},"
                    + "\"headers\":{\"cookie\":\"${env.cookie}\",\"Accept\":\"custom/$method\"}}");
            try (Connection connection = new Driver().connect(url, null)) {
                assertEquals(endpoint, connection.getMetaData().getURL());
            }
            String path = "/合同/_bulk?refresh=true&tag=a+b%20c";
            String body = "{\"delete\":{\"_id\":\"文档\"}}\n";
            new EsHttpClient(EsConfig.parse(url, null)).postJson(path, body);
            assertEquals(java.util.Arrays.asList("PUT", "/", "GET", "sid=a+b==", "custom/GET", ""), received.get(0));
            assertEquals(java.util.Arrays.asList("PUT", path, "POST", "sid=a+b==", "custom/POST", body),
                    received.get(1));
        } finally {
            server.stop(0);
        }
    }
}
