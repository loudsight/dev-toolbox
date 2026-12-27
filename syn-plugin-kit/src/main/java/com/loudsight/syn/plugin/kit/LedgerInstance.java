package com.loudsight.syn.plugin.kit;

import java.io.IOException;
import java.net.InetAddress;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;
import org.jspecify.annotations.Nullable;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * The work ledger of a running instance, over {@code POST /api/rpc/ledger.*}. The caller signs in as the instance's
 * agent client (client credentials); its secret comes from the environment only. No message of this class holds a
 * secret, a token or a response body, and redirects are not followed, so no credential travels to another address.
 */
final class LedgerInstance {

    static final String URL_ENV = "SYN_REMOTE_URL";
    static final String SECRET_ENV = "AGENT_CLIENT_SECRET";
    /** Further request headers, one {@code Name: value} a line, for whatever stands in front of the instance. */
    static final String HEADERS_ENV = "SYN_REMOTE_HEADERS";
    /** The service token of an access proxy in front of the instance, sent only when both are set. */
    static final String ACCESS_ID_ENV = "CF_ACCESS_CLIENT_ID";
    static final String ACCESS_SECRET_ENV = "CF_ACCESS_CLIENT_SECRET";

    static final String READ_SCOPE = "ledger:read";
    static final String WRITE_SCOPE = "ledger:read ledger:write";

    private static final String CLIENT_ID = "agent-client";
    private static final Pattern HEADER_NAME = Pattern.compile("[A-Za-z0-9-]+");
    private static final Pattern HEADER_VALUE = Pattern.compile("[ -~]+");
    /** The headers the HTTP client keeps to itself. */
    private static final Pattern RESTRICTED =
            Pattern.compile("connection|content-length|expect|host|upgrade", Pattern.CASE_INSENSITIVE);
    private static final Set<String> LOOPBACK = Set.of("localhost",
            InetAddress.getLoopbackAddress().getHostAddress());
    private static final Duration TIMEOUT = Duration.ofSeconds(30);
    private static final int OK = 200;
    private static final int UNAUTHORIZED = 401;
    private static final JsonMapper JSON = JsonMapper.builder().build();

    /** Why the instance gave no answer; the message is safe to print. */
    static final class Failure extends Exception {
        private static final long serialVersionUID = 1L;

        private final boolean configuration;

        private Failure(String message, boolean configuration) {
            super(message);
            this.configuration = configuration;
        }

        private Failure(String message, boolean configuration, Throwable cause) {
            super(message, cause);
            this.configuration = configuration;
        }

        /** A failure of the instance, not of the caller's environment. */
        static Failure of(String message) {
            return new Failure(message, false);
        }

        /** True when the caller's environment is wrong and nothing was sent. */
        boolean isConfiguration() {
            return configuration;
        }
    }

    private final URI base;
    private final List<String[]> headers;
    private final String secret;
    private final String scope;
    private final HttpClient http;
    private @Nullable String token;

    private LedgerInstance(URI base, String secret, String scope, List<String[]> headers) {
        this.base = base;
        this.secret = secret;
        this.scope = scope;
        this.headers = List.copyOf(headers);
        this.http = HttpClient.newBuilder().connectTimeout(TIMEOUT).build();
    }

    /**
     * The instance named by {@code environment}. There is no default address.
     *
     * @throws Failure if the address or secret is missing, or the address is not https (plain http is for this
     *     machine only)
     */
    static LedgerInstance from(Map<String, String> environment, String scope) throws Failure {
        String url = environment.getOrDefault(URL_ENV, "").strip();
        String secret = environment.getOrDefault(SECRET_ENV, "");
        if (url.isBlank() || secret.isBlank()) {
            throw new Failure("set " + URL_ENV + " to the instance's address and " + SECRET_ENV
                    + " to its agent client secret", true);
        }
        List<String[]> headers = new ArrayList<>(accessHeaders(environment));
        headers.addAll(headers(environment.getOrDefault(HEADERS_ENV, "")));
        return new LedgerInstance(address(url), secret, scope, headers);
    }

    private static List<String[]> accessHeaders(Map<String, String> environment) throws Failure {
        String id = environment.getOrDefault(ACCESS_ID_ENV, "").strip();
        String secret = environment.getOrDefault(ACCESS_SECRET_ENV, "").strip();
        if (id.isEmpty() || secret.isEmpty()) {
            return List.of();
        }
        if (!HEADER_VALUE.matcher(id).matches() || !HEADER_VALUE.matcher(secret).matches()) {
            throw new Failure(ACCESS_ID_ENV + " and " + ACCESS_SECRET_ENV + " must be printable ASCII", true);
        }
        return List.of(new String[] {"CF-Access-Client-Id", id}, new String[] {"CF-Access-Client-Secret", secret});
    }

    private static List<String[]> headers(String lines) throws Failure {
        List<String[]> headers = new ArrayList<>();
        for (String line : lines.lines().filter(line -> !line.isBlank()).toList()) {
            int colon = line.indexOf(':');
            String name = colon < 0 ? "" : line.substring(0, colon).strip();
            String value = line.substring(colon + 1).strip();
            // Checked here, since the client's own refusal repeats the value, which may be a secret.
            if (!HEADER_NAME.matcher(name).matches() || !HEADER_VALUE.matcher(value).matches()
                    || RESTRICTED.matcher(name).matches()) {
                throw new Failure(HEADERS_ENV + " takes one 'Name: value' a line", true);
            }
            headers.add(new String[] {name, value});
        }
        return headers;
    }

    private static URI address(String url) throws Failure {
        URI uri;
        try {
            uri = URI.create(url.endsWith("/") ? url.substring(0, url.length() - 1) : url);
        } catch (IllegalArgumentException e) {
            throw new Failure(URL_ENV + " is not a URL", true, e);
        }
        String host = uri.getHost();
        boolean secure = "https".equals(uri.getScheme())
                || ("http".equals(uri.getScheme()) && host != null && LOOPBACK.contains(host));
        if (host == null || !secure || uri.getUserInfo() != null) {
            throw new Failure(URL_ENV + " must be an https URL", true);
        }
        return uri;
    }

    /** The value {@code ledger.<operation>} answers with; a JSON null is returned as such. */
    JsonNode call(String operation, Map<String, String> arguments) throws Failure, InterruptedException {
        String name = "ledger." + operation;
        String body = JSON.writeValueAsString(arguments);
        HttpResponse<String> response = post(name, body, false);
        if (response.statusCode() == UNAUTHORIZED) {
            // A long run outlives its token; a refused call did nothing, so it is safe to send again.
            response = post(name, body, true);
        }
        JsonNode reply = read(response, name);
        if (!reply.has("value")) {
            throw new Failure(name + " answered without a value", false);
        }
        return reply.get("value");
    }

    private HttpResponse<String> post(String name, String body, boolean renew)
            throws Failure, InterruptedException {
        return exchange(request("/api/rpc/" + name)
                .header("Authorization", "Bearer " + token(renew))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(body))
                .build(), name);
    }

    private String token(boolean renew) throws Failure, InterruptedException {
        if (token != null && !renew) {
            return token;
        }
        String basic = Base64.getEncoder()
                .encodeToString((CLIENT_ID + ":" + secret).getBytes(StandardCharsets.UTF_8));
        HttpRequest request = request("/oauth2/token")
                .header("Authorization", "Basic " + basic)
                .header("Content-Type", "application/x-www-form-urlencoded")
                .POST(HttpRequest.BodyPublishers.ofString("grant_type=client_credentials&scope="
                        + URLEncoder.encode(scope, StandardCharsets.UTF_8)))
                .build();
        JsonNode value = read(exchange(request, "sign-in"), "sign-in").path("access_token");
        if (!value.isString() || value.stringValue().isEmpty()) {
            throw new Failure("sign-in answered without an access token", false);
        }
        token = value.stringValue();
        return token;
    }

    private HttpRequest.Builder request(String path) {
        HttpRequest.Builder request = HttpRequest.newBuilder(URI.create(base + path))
                .timeout(TIMEOUT)
                .header("Accept", "application/json");
        headers.forEach(header -> request.header(header[0], header[1]));
        return request;
    }

    private HttpResponse<String> exchange(HttpRequest request, String step) throws Failure, InterruptedException {
        try {
            return http.send(request, HttpResponse.BodyHandlers.ofString());
        } catch (IOException e) {
            throw new Failure("cannot reach " + base + " for " + step + ": " + e.getClass().getSimpleName(), false, e);
        }
    }

    private JsonNode read(HttpResponse<String> response, String step) throws Failure {
        if (response.statusCode() != OK) {
            throw new Failure(step + " at " + base + " failed: HTTP " + response.statusCode(), false);
        }
        try {
            return JSON.readTree(response.body());
        } catch (JacksonException e) {
            throw new Failure(step + " at " + base + " did not answer with JSON", false, e);
        }
    }
}
