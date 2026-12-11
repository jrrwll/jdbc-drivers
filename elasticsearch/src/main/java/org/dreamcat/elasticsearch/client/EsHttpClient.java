package org.dreamcat.elasticsearch.client;

import org.apache.hc.client5.http.config.RequestConfig;
import org.apache.hc.client5.http.impl.classic.HttpClients;
import org.apache.hc.core5.http.ClassicHttpResponse;
import org.apache.hc.core5.http.ParseException;
import org.apache.hc.core5.http.io.entity.EntityUtils;
import org.apache.hc.core5.util.Timeout;
import org.dreamcat.common.hc.httpclient.HcHttpFetcher;
import org.dreamcat.elasticsearch.config.EsConfig;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.sql.SQLException;

public final class EsHttpClient {

    private static final HcHttpFetcher SCROLL_FETCHER = new HcHttpFetcher(HttpClients.custom()
            .disableAutomaticRetries().disableRedirectHandling()
            .setDefaultRequestConfig(RequestConfig.custom().setResponseTimeout(Timeout.ofMinutes(1)).build())
            .build());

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

    String sendScroll(String method, String path, String json) throws SQLException {
        return send(SCROLL_FETCHER, method, path, json);
    }

    private String send(String method, String path, String body) throws SQLException {
        return send(fetcher, method, path, body);
    }

    private String send(HcHttpFetcher http, String method, String path, String body) throws SQLException {
        try (ClassicHttpResponse response = sender.send(http, method, path, body)) {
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
            throw new HttpError(context + ": " + (json.isEmpty() ? response.getReasonPhrase() : json), status, json);
        }
        return json;
    }

    static final class HttpError extends SQLException {

        final String body;

        HttpError(String message, int status, String body) {
            super(message, status == 401 || status == 403 ? "28000" : "HY000", status);
            this.body = body;
        }
    }
}
