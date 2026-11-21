package cn.hollis.llm.mentor.agent.runtime;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "deepwork.database-url=jdbc:h2:mem:research-http", "deepwork.access-token=test-token"
})
class ResearchHttpTest {
    @LocalServerPort int port;
    @Autowired ObjectMapper json;
    private final HttpClient client = HttpClient.newHttpClient();

    @Test
    void authenticatedHttpRunProvidesOrderedResumableEventsAndGroundedReport() throws Exception {
        String key = UUID.randomUUID().toString();
        var unauthorized = send(post(key, "研究可靠执行", false));
        assertThat(unauthorized.statusCode()).isEqualTo(401);

        var created = send(post(key, "研究可靠执行", true));
        assertThat(created.statusCode()).isEqualTo(202);
        String id = json.readTree(created.body()).path("id").asText();
        String path = "/api/v1/research/runs/" + id;

        var duplicate = send(post(key, "研究可靠执行", true));
        assertThat(duplicate.statusCode()).isEqualTo(200);
        assertThat(json.readTree(duplicate.body()).path("id").asText()).isEqualTo(id);
        assertThat(send(post(key, "不同的问题", true)).statusCode()).isEqualTo(409);

        var all = send(request(path + "/events").GET().build());
        assertThat(all.statusCode()).isEqualTo(200);
        assertThat(all.headers().firstValue("content-type").orElseThrow()).startsWith("text/event-stream");
        assertThat(all.body()).contains("event:run.queued", "event:run.succeeded");
        var eventIds = all.body().lines().filter(line -> line.startsWith("id:"))
                .map(line -> Long.parseLong(line.substring(3).trim())).toList();
        assertThat(eventIds).isNotEmpty().isSorted().doesNotHaveDuplicates();

        var replay = send(request(path + "/events").header("Last-Event-ID",
                eventIds.get(eventIds.size() - 2).toString()).GET().build());
        assertThat(replay.body()).contains("event:run.succeeded").doesNotContain("event:stage.completed");
        var report = json.readTree(send(request(path).GET().build()).body());
        assertThat(report.path("status").asText()).isEqualTo("SUCCEEDED");
        assertThat(report.at("/checkpoint/sources").size()).isEqualTo(2);
        assertThat(report.at("/checkpoint/report/findings/0/sourceIds/0").asText()).isEqualTo("S1");
    }

    private HttpRequest post(String key, String question, boolean auth) throws Exception {
        var builder = base("/api/v1/research/runs").header("Idempotency-Key", key)
                .header("Content-Type", "application/json");
        if (auth) {
            builder.header("Authorization", "Bearer test-token");
        }
        return builder.POST(HttpRequest.BodyPublishers.ofString(
                json.writeValueAsString(new ResearchController.StartRequest(question)))).build();
    }

    private HttpRequest.Builder request(String path) {
        return base(path).header("Authorization", "Bearer test-token");
    }

    private HttpRequest.Builder base(String path) {
        return HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path)).timeout(Duration.ofSeconds(15));
    }

    private HttpResponse<String> send(HttpRequest request) throws Exception {
        return client.send(request, HttpResponse.BodyHandlers.ofString());
    }
}
