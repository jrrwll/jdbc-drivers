package org.dreamcat.elasticsearch.client;

import org.apache.hc.core5.http.ClassicHttpResponse;
import org.apache.hc.core5.http.ParseException;
import org.apache.hc.core5.http.io.entity.EntityUtils;
import org.dreamcat.common.hc.httpclient.HcHttpFetcher;
import org.dreamcat.elasticsearch.config.EsConfig;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.sql.SQLException;

public final class EsHttpClient {

    private final EsRequestSender sender;
    private final HcHttpFetcher fetcher = new HcHttpFetcher();

    public EsHttpClient(EsConfig config) {
        this.sender = config.requestSender;
    }

    public String get(String path) throws SQLException {
        return send("GET", path, null);
    }

    public String postJson(String path, String requestJson) throws SQLException {
        return send("POST", path, requestJson);
    }

    private String send(String method, String path, String body) throws SQLException {
        try (ClassicHttpResponse response = sender.send(fetcher, method, path, body)) {
            return read(response, method, path);
        } catch (IOException e) {
            throw new SQLException("Elasticsearch " + method + " request failed: " + path + ": " + e.getMessage(),
                    "08006", e);
        }
    }

    private String read(ClassicHttpResponse response, String method, String path) throws SQLException {
        int status = response.getCode();
        String context = "Elasticsearch " + method + " " + path + " (HTTP " + status + ")";
        final String json;
        try {
            // HcHttpFetcher.string checks status first and discards error response bodies.
            json = response.getEntity() == null ? ""
                    : EntityUtils.toString(response.getEntity(), StandardCharsets.UTF_8);
        } catch (IOException | ParseException e) {
            throw new SQLException(context + ": failed to read response: " + e.getMessage(), "08006", status, e);
        }
        if (status < 200 || status >= 300) {
            throw new SQLException(context + ": " + (json.isEmpty() ? response.getReasonPhrase() : json),
                    status == 401 || status == 403 ? "28000" : "HY000", status);
        }
        return json;
    }

}
