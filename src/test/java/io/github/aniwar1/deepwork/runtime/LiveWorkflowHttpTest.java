package io.github.aniwar1.deepwork.runtime;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentLinkedQueue;

import static org.assertj.core.api.Assertions.assertThat;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "deepwork.database-url=jdbc:h2:mem:live-http",
        "deepwork.backend=live",
        "deepwork.access-token=workspace-test",
        "deepwork.model.api-key=model-test",
        "deepwork.search.api-key=search-test"
})
class LiveWorkflowHttpTest {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final ConcurrentLinkedQueue<String> CALLS = new ConcurrentLinkedQueue<>();
    private static final HttpServer UPSTREAM = upstream();
    @LocalServerPort int port;

    @DynamicPropertySource
    static void upstreamUrls(DynamicPropertyRegistry registry) {
        String base = "http://127.0.0.1:" + UPSTREAM.getAddress().getPort();
        registry.add("deepwork.model.base-url", () -> base + "/v1");
        registry.add("deepwork.search.base-url", () -> base);
    }

    @AfterAll
    static void stopUpstream() {
        UPSTREAM.stop(0);
    }

    @Test
    void liveResearchUsesRealHttpAdaptersAndPublishesAValidCitedReport() throws Exception {
        var client = HttpClient.newHttpClient();
        var created = client.send(request("/api/v1/runs").header("Content-Type", "application/json")
                .header("Idempotency-Key", UUID.randomUUID().toString())
                .POST(HttpRequest.BodyPublishers.ofString("{\"question\":\"Safe retries\"}")).build(),
                HttpResponse.BodyHandlers.ofString());
        assertThat(created.statusCode()).isEqualTo(202);
        String id = JSON.readTree(created.body()).path("id").asText();
        var events = client.send(request("/api/v1/runs/" + id + "/events").GET().build(), HttpResponse.BodyHandlers.ofString());
        assertThat(events.body()).contains("event:run.succeeded");
        var result = client.send(request("/api/v1/runs/" + id).GET().build(), HttpResponse.BodyHandlers.ofString());
        JsonNode saved = JSON.readTree(result.body());
        assertThat(saved.path("backend").asText()).isEqualTo("live");
        assertThat(saved.at("/checkpoint/report/findings/0/sourceIds/0").asText()).isEqualTo("S1");
        assertThat(saved.at("/checkpoint/sources/0/url").asText()).isEqualTo("https://example.org/retries");
        assertThat(CALLS).containsExactly("plan", "search", "synthesize");
    }

    private HttpRequest.Builder request(String path) {
        return HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
                .header("Authorization", "Bearer workspace-test").timeout(Duration.ofSeconds(12));
    }

    private static HttpServer upstream() {
        try {
            var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            server.createContext("/v1/chat/completions", request -> {
                if (!"Bearer model-test".equals(request.getRequestHeaders().getFirst("Authorization"))) {
                    send(request, 401, Map.of());
                    return;
                }
                var body = JSON.readTree(request.getRequestBody());
                String user = body.at("/messages/1/content").asText();
                var input = JSON.readTree(user);
                boolean report = input.has("sources");
                CALLS.add(report ? "synthesize" : "plan");
                Object answer = report
                        ? Map.of("findings", List.of(Map.of("text", "Reuse the request key.", "sourceIds", List.of("S1"))),
                                "openQuestions", List.of())
                        : Map.of("queries", List.of("safe retries"));
                send(request, 200, Map.of("choices", List.of(Map.of("message",
                        Map.of("content", JSON.writeValueAsString(answer))))));
            });
            server.createContext("/search", request -> {
                if (!"Bearer search-test".equals(request.getRequestHeaders().getFirst("Authorization"))) {
                    send(request, 401, Map.of());
                    return;
                }
                var body = JSON.readTree(request.getRequestBody());
                if (!"safe retries".equals(body.path("query").asText())) {
                    send(request, 400, Map.of());
                    return;
                }
                CALLS.add("search");
                send(request, 200, Map.of("results", List.of(Map.of("url", "https://example.org/retries",
                        "title", "Retries", "content", "Use a stable idempotency key."))));
            });
            server.start();
            return server;
        } catch (IOException failure) {
            throw new UncheckedIOException(failure);
        }
    }

    private static void send(HttpExchange request, int status, Object value) throws IOException {
        byte[] body = JSON.writeValueAsBytes(value);
        try (request) {
            request.getResponseHeaders().set("Content-Type", "application/json");
            request.sendResponseHeaders(status, body.length);
            request.getResponseBody().write(body);
        }
    }
}
