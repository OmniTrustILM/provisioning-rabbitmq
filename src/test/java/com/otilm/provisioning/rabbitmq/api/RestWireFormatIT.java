package com.otilm.provisioning.rabbitmq.api;

import com.otilm.provisioning.rabbitmq.TestcontainersConfiguration;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Pins the exact bytes of the REST answers. The requests go through a real server because MockMvc does not render the
 * error answers of Spring Boot itself.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {
                "app.security.api-key-enabled=true",
                "app.security.api-key=" + RestWireFormatIT.API_KEY,
                "app.proxy.amqp-url=amqp://broker.example.com:5672",
                "app.proxy.username=wire-user",
                "app.proxy.password=wire-pass",
                "app.proxy.token-config.signing-key=wire-test-signing-key-of-32-characters"})
@Import(TestcontainersConfiguration.class)
class RestWireFormatIT {

    static final String API_KEY = "test-api-key";

    private static final String JSON = "application/json";
    private static final String PROXIES = "/api/v1/proxies";
    private static final String QUEUES = "/api/v1/queues";

    private final HttpClient client = HttpClient.newHttpClient();

    @Value("${local.server.port}")
    private int port;

    @Test
    void proxyLifecycle() throws Exception {
        assertAnswer(send("POST", PROXIES, "{\"proxyCode\":\"WIRE_PROXY\"}"), 201, null, "");

        var installation = send("GET", PROXIES + "/WIRE_PROXY/installation?format=helm", null);
        String token = installation.body().split("\\\\\"")[1];
        assertThat(installation.statusCode()).isEqualTo(200);
        assertThat(contentType(installation)).isEqualTo(JSON);
        assertThat(installation.body().replace(token, "TOKEN"))
                .isEqualTo(
                        "{\"command\":{\"shell\":\"# Log in to the chart registry\\nhelm registry login hub.omnitrustregistry.com\\n\\n"
                                + "# Install the chart\\nhelm install proxy oci://hub.omnitrustregistry.com/ilm-helm/proxy "
                                + "--set token=\\\"TOKEN\\\"\\n\"}}");
        assertThat(decode(token.split("\\.")[0])).isEqualTo("{\"alg\":\"HS256\"}");
        assertThat(decode(token.split("\\.")[1]))
                .isEqualTo("{\"sub\":\"proxy-config\",\"v\":1,\"config\":{\"amqp\":{\"broker_type\":\"rabbitmq\","
                        + "\"url\":\"amqp://broker.example.com:5672\",\"auth_method\":\"sasl-plain\","
                        + "\"username\":\"wire-user\",\"password\":\"wire-pass\",\"subscription\":\"WIRE_PROXY\","
                        + "\"topic_name\":\"ilm-proxy\",\"response_topic\":\"ilm-proxy\"}}}");

        assertAnswer(send("DELETE", PROXIES + "/WIRE_PROXY", null), 204, null, "");
        assertAnswer(send("GET", PROXIES + "/WIRE_PROXY/installation?format=helm", null), 404, JSON,
                "{\"error\":\"Queue not found for proxy code: WIRE_PROXY\"}");
    }

    @Test
    void queueLifecycle() throws Exception {
        String queue = "{\"name\":\"wire-q\",\"exchange\":\"ilm-proxy\",\"routingKey\":\"wire.q\",\"properties\":{\"x-expires\":%d}}";

        assertAnswer(send("POST", QUEUES, queue.formatted(60000)), 201, null, "");
        assertAnswer(send("POST", QUEUES, queue.formatted(120000)), 409, JSON,
                "{\"error\":\"Queue already exists with a conflicting definition: wire-q\"}");
        assertAnswer(send("DELETE", QUEUES + "/wire-q", null), 204, null, "");
    }

    @Test
    void unsupportedInstallationFormat() throws Exception {
        assertAnswer(send("GET", PROXIES + "/WIRE_PROXY/installation?format=curl", null), 400, JSON,
                "{\"error\":\"Format 'curl' is not supported\"}");
    }

    @Test
    void wrongApiKey() throws Exception {
        var request = HttpRequest
                .newBuilder(uri(PROXIES + "/WIRE_PROXY"))
                .DELETE()
                .header("X-API-Key", "wrong")
                .build();

        assertAnswer(client.send(request, HttpResponse.BodyHandlers.ofString()), 401, JSON,
                "{\"error\":\"Invalid or missing X-API-Key header\"}");
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', quoteCharacter = '`',
            textBlock = """
                    POST   | /api/v1/proxies                       | {}             | 400 | Bad Request
                    POST   | /api/v1/proxies                       | {"proxyCode":  | 400 | Bad Request
                    POST   | /api/v1/queues                        | {"name":"x"}   | 400 | Bad Request
                    GET    | /api/v1/proxies/WIRE_PROXY/installation |              | 400 | Bad Request
                    GET    | /api/v1/unknown                       |                | 404 | Not Found
                    PUT    | /api/v1/queues                        | {}             | 405 | Method Not Allowed
                    POST   | /api/v1/queues                        | {"name":"wire-orphan","exchange":"missing","routingKey":"k","properties":{"x-expires":1000}} | 500 | Internal Server Error
                    """)
    void springBootError(String method, String path, String body, int status, String error) throws Exception {
        assertAnswer(send(method, path, body), status, JSON,
                "{\"timestamp\":\"IGNORED\",\"status\":%d,\"error\":\"%s\",\"path\":\"%s\"}"
                        .formatted(status, error, path));
    }

    private HttpResponse<String> send(String method, String path, String body)
            throws IOException, InterruptedException {
        var publisher = body == null ? HttpRequest.BodyPublishers.noBody() : HttpRequest.BodyPublishers.ofString(body);
        var request = HttpRequest
                .newBuilder(uri(path))
                .method(method, publisher)
                .header("X-API-Key", API_KEY)
                .header("Content-Type", JSON)
                .build();
        return client.send(request, HttpResponse.BodyHandlers.ofString());
    }

    private URI uri(String path) {
        return URI.create("http://localhost:" + port + path);
    }

    private static void assertAnswer(HttpResponse<String> answer, int status, String contentType, String body) {
        assertThat(answer.statusCode()).isEqualTo(status);
        assertThat(contentType(answer)).isEqualTo(contentType);
        assertThat(answer.body().replaceFirst("\"timestamp\":\"[^\"]+\"", "\"timestamp\":\"IGNORED\"")).isEqualTo(body);
    }

    private static String contentType(HttpResponse<String> answer) {
        return answer.headers().firstValue("Content-Type").orElse(null);
    }

    private static String decode(String tokenPart) {
        return new String(Base64.getUrlDecoder().decode(tokenPart), StandardCharsets.UTF_8);
    }
}
