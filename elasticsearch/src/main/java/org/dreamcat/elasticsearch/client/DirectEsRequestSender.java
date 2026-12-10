package org.dreamcat.elasticsearch.client;

import org.apache.hc.client5.http.classic.methods.HttpUriRequestBase;
import org.dreamcat.common.codec.Base64Util;

import java.net.URI;

public final class DirectEsRequestSender extends EsRequestSender {

    private final String authorization;

    public DirectEsRequestSender(String authority, String user, String password) {
        super("http://" + authority);
        authorization = user == null && password == null ? null : "Basic " + Base64Util.encodeAsString(
                (user == null ? "" : user) + ":" + (password == null ? "" : password));
    }

    @Override
    HttpUriRequestBase resolve(String method, String path) {
        HttpUriRequestBase request = new HttpUriRequestBase(method, URI.create(endpoint + path));
        if (authorization != null) {
            request.setHeader("Authorization", authorization);
        }
        return request;
    }
}
