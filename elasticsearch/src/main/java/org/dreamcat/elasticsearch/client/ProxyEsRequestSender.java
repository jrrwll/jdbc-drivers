package org.dreamcat.elasticsearch.client;

import com.fasterxml.jackson.annotation.JsonProperty;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.apache.hc.client5.http.classic.methods.HttpUriRequestBase;
import org.apache.hc.core5.net.URIBuilder;
import org.dreamcat.common.io.FileUtil;
import org.dreamcat.common.text.InterpolationUtil;
import org.dreamcat.elasticsearch.exception.EsSqlException;

import java.io.IOException;
import java.io.Reader;
import java.net.URI;
import java.net.URISyntaxException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Paths;
import java.sql.SQLException;
import java.util.Base64;
import java.util.Collections;
import java.util.HashMap;
import java.util.Map;
import java.util.Properties;
import java.util.TreeMap;

public final class ProxyEsRequestSender extends EsRequestSender {

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private final String proxyMethod;
    private final Map<String, String> queryParams;
    private final Map<String, String> headers = new TreeMap<>(String.CASE_INSENSITIVE_ORDER);
    private final Map<String, String> env = new HashMap<>();

    private static final class Options {

        public String scheme = "https";
        public String method;
        @JsonProperty("dotenv_path")
        public String dotenvPath;
        @JsonProperty("query_params")
        public Map<String, String> queryParams = Collections.emptyMap();
        public Map<String, String> headers = Collections.emptyMap();
    }

    public static ProxyEsRequestSender fromConfig(URI uri, String encoded) throws SQLException {
        if (encoded == null || encoded.isEmpty()) {
            throw new EsSqlException("Kibana JDBC URL requires config", "08001");
        }
        try {
            Options options = MAPPER.readValue(Base64.getDecoder().decode(encoded), Options.class);
            if (options == null || options.method == null || !options.method.matches("[!#$%&'*+.^_`|~0-9A-Za-z-]+")) {
                throw new EsSqlException("Kibana config requires a valid HTTP method", "08001");
            }
            if (!"https".equalsIgnoreCase(options.scheme) && !"http".equalsIgnoreCase(options.scheme)) {
                throw new EsSqlException("Kibana scheme must be http or https", "08001");
            }
            if (options.headers == null || options.queryParams == null
                    || options.headers.containsValue(null) || options.queryParams.containsValue(null)) {
                throw new EsSqlException("Kibana headers and query_params must contain string values", "08001");
            }
            return new ProxyEsRequestSender(options.scheme + "://" + uri.getRawAuthority(), uri.getRawPath(), options);
        } catch (IOException | IllegalArgumentException e) {
            throw new EsSqlException("Failed to load Kibana config", "08001", null, e);
        }
    }

    private ProxyEsRequestSender(String origin, String path, Options options) throws IOException {
        super(origin + path);
        proxyMethod = options.method;
        queryParams = options.queryParams;
        headers.put("accept", "text/plain, */*; q=0.01");
        headers.put("kbn-xsrf", "kibana");
        headers.put("content-type", "application/json");
        headers.put("origin", origin);
        headers.putAll(options.headers);
        Properties properties;
        if (options.dotenvPath == null) {
            properties = FileUtil.detectDotEnvFile();
        } else {
            properties = new Properties();
            try (Reader reader = Files.newBufferedReader(Paths.get(options.dotenvPath), StandardCharsets.UTF_8)) {
                properties.load(reader);
            }
        }
        if (properties != null) {
            properties.forEach((key, value) -> env.put("env." + key, value.toString()));
        }
    }

    @Override
    HttpUriRequestBase resolve(String method, String path) throws SQLException {
        Map<String, String> variables = new HashMap<>(env);
        variables.put("method", method);
        variables.put("path", path);
        try {
            URIBuilder url = new URIBuilder(endpoint);
            queryParams.forEach((name, value) -> url.addParameter(name, InterpolationUtil.format(value, variables)));
            HttpUriRequestBase request = new HttpUriRequestBase(proxyMethod, url.build());
            headers.forEach((name, value) -> request.setHeader(name, InterpolationUtil.format(value, variables)));
            return request;
        } catch (URISyntaxException | IllegalArgumentException e) {
            throw new EsSqlException("Invalid Kibana request", "HY009", null, e);
        }
    }
}
