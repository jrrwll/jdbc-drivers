package org.dreamcat.elasticsearch.client;

import org.apache.hc.client5.http.classic.methods.HttpUriRequestBase;
import org.apache.hc.core5.http.ClassicHttpResponse;
import org.dreamcat.common.hc.httpclient.HcHttpFetcher;
import org.dreamcat.common.hc.httpclient.HttpClientUtil;

import java.io.IOException;
import java.sql.SQLException;

public abstract class EsRequestSender {

    public final String endpoint;

    EsRequestSender(String endpoint) {
        this.endpoint = endpoint;
    }

    abstract HttpUriRequestBase resolve(String method, String path) throws SQLException;

    final ClassicHttpResponse send(HcHttpFetcher fetcher, String method, String path, String body)
            throws IOException, SQLException {
        HttpUriRequestBase request = resolve(method, path);
        if (body != null) {
            request.setEntity(HttpClientUtil.newJsonBody(body));
        }
        return fetcher.request(request);
    }
}
