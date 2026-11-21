package cn.hollis.llm.mentor.agent.runtime;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.web.client.RestClient;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.*;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.*;
import static org.springframework.test.web.client.response.MockRestResponseCreators.*;

class LiveResearchBackendTest {
    private final ObjectMapper json = new ObjectMapper();
    private final RestClient.Builder model = RestClient.builder().baseUrl("https://model.example/v1");
    private final RestClient.Builder search = RestClient.builder().baseUrl("https://search.example");
    private final MockRestServiceServer modelServer = MockRestServiceServer.bindTo(model).build();
    private final MockRestServiceServer searchServer = MockRestServiceServer.bindTo(search).build();
    private final LiveResearchBackend backend = new LiveResearchBackend(model.build(), search.build(),
            json, "test-model");

    @Test
    void buildsBoundedRequestsAndParsesStructuredResponse() throws Exception {
        modelServer.expect(requestTo("https://model.example/v1/chat/completions")).andExpect(method(HttpMethod.POST))
                .andExpect(jsonPath("$.response_format.type").value("json_object"))
                .andRespond(withSuccess(modelResponse(Map.of("queries", List.of("replay cursor"))), MediaType.APPLICATION_JSON));
        var report = new ResearchRun.Report(List.of(new ResearchRun.Finding("Resume using a cursor.", List.of("S1"))),
                List.of("Does the client persist the cursor?"));
        modelServer.expect(requestTo("https://model.example/v1/chat/completions"))
                .andExpect(jsonPath("$.messages[1].content").isString())
                .andRespond(withSuccess(modelResponse(report), MediaType.APPLICATION_JSON));
        searchServer.expect(requestTo("https://search.example/search")).andExpect(method(HttpMethod.POST))
                .andExpect(jsonPath("$.max_results").value(4))
                .andExpect(jsonPath("$.query").value("replay cursor"))
                .andRespond(withSuccess("""
                        {"results":[{"title":"Event specification","url":"https://example.org/events","content":"A cursor identifies the last event."}]}
                        """, MediaType.APPLICATION_JSON));

        assertThat(backend.plan("How do I replay events?")).containsExactly("replay cursor");
        assertThat(backend.search("replay cursor")).containsExactly(
                new ResearchRun.Source(null, "Event specification", "https://example.org/events", "A cursor identifies the last event."));
        assertThat(backend.synthesize("How do I replay events?", List.of(
                new ResearchRun.Source("S1", "Event specification", "https://example.org/events", "Use a cursor."))))
                .isEqualTo(report);
        modelServer.verify();
        searchServer.verify();
    }

    @Test
    void upstreamErrorsExposeStableCodesAndPreserveRetryPolicy() {
        searchServer.expect(requestTo("https://search.example/search"))
                .andRespond(withStatus(HttpStatus.TOO_MANY_REQUESTS).body("provider detail"));
        searchServer.expect(requestTo("https://search.example/search"))
                .andRespond(withStatus(HttpStatus.UNAUTHORIZED).body("provider detail"));

        assertThatThrownBy(() -> backend.search("query"))
                .isInstanceOfSatisfying(LiveResearchBackend.ProviderFailure.class, failure -> {
                    assertThat(failure).hasMessage("PROVIDER_UNAVAILABLE");
                    assertThat(failure.retryable).isTrue();
                });
        assertThatThrownBy(() -> backend.search("query"))
                .isInstanceOfSatisfying(LiveResearchBackend.ProviderFailure.class, failure -> {
                    assertThat(failure).hasMessage("PROVIDER_REJECTED");
                    assertThat(failure.retryable).isFalse();
                });
        searchServer.verify();
    }
    private String modelResponse(Object output) throws Exception {
        return json.writeValueAsString(Map.of("choices", List.of(
                Map.of("message", Map.of("content", json.writeValueAsString(output))))));
    }

}
