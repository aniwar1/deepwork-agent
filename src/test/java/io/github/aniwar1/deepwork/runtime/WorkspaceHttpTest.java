package io.github.aniwar1.deepwork.runtime;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.pdmodel.PDPage;
import org.apache.pdfbox.pdmodel.PDPageContentStream;
import org.apache.pdfbox.pdmodel.font.PDType1Font;
import org.apache.pdfbox.pdmodel.font.Standard14Fonts;
import org.apache.poi.xslf.usermodel.XMLSlideShow;
import org.apache.poi.xslf.usermodel.XSLFTextShape;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "deepwork.database-url=jdbc:h2:mem:research-http", "deepwork.access-token=test-token"
})
class WorkspaceHttpTest {
    @LocalServerPort int port;
    @Autowired ObjectMapper json;
    private final HttpClient client = HttpClient.newHttpClient();

    @Test
    void followsPdfCitationToCompletePhysicalPage() throws Exception {
        byte[] bytes;
        try (var pdf = new PDDocument(); var out = new ByteArrayOutputStream()) {
            pdf.addPage(new PDPage());
            var notes = new PDPage();
            pdf.addPage(notes);
            try (var lines = new PDPageContentStream(pdf, notes)) {
                lines.beginText();
                lines.setFont(new PDType1Font(Standard14Fonts.FontName.COURIER), 10);
                lines.setLeading(14);
                lines.newLineAtOffset(40, 740);
                lines.showText("Orchard harvest register");
                for (int i = 0; i < 24; i++) {
                    lines.newLine();
                    lines.showText("Parcel " + i + " - counted at the north gate before sunrise.");
                }
                lines.newLine();
                lines.showText("Auditor on duty: Rowan");
                lines.endText();
            }
            pdf.save(out);
            bytes = out.toByteArray();
        }
        String id = upload("orchard.PDF", "application/pdf", bytes);
        String runId = create(Map.of("mode", "FILE_QA", "documentId", id, "question", "Orchard harvest"));
        var source = finish(runId).path("checkpoint").path("sources").get(0);
        String url = "/api/v1/documents/" + id + "/pages/2";
        assertThat(source.path("pageUrl").asText()).isEqualTo(url);
        assertThat(get(source.path("url").asText()).path("text").asText()).doesNotContain("Auditor on duty");
        var page = get(url);
        assertThat(page.path("page").asInt()).isEqualTo(2);
        assertThat(page.path("pageCount").asInt()).isEqualTo(2);
        assertThat(page.path("text").asText()).startsWith("Orchard harvest").endsWith("Auditor on duty: Rowan");
        assertThat(get("/api/v1/documents/" + id + "/pages/1").path("text").asText()).isEmpty();
        assertThat(send(base(url).GET().build()).statusCode()).isEqualTo(401);
        assertThat(send(request("/api/v1/documents/" + id + "/pages/3").GET().build()).statusCode()).isEqualTo(404);
        String text = upload("note.txt", "orchard");
        assertThat(send(request("/api/v1/documents/" + text + "/pages/1").GET().build()).statusCode()).isEqualTo(415);
    }

    @Test
    void documentQuestionAnswersOnlyFromSelectedFileAndProtectsReferencedChunks() throws Exception {
        String selected = upload("delivery.md", "# Customer migration\nRollback requires a signed ledger receipt from Atlas-QA.");
        String other = upload("other.txt", "The rollback receipt code for a different workspace task is Maple-PRIVATE.");
        String key = UUID.randomUUID().toString();
        var creation = post("/api/v1/runs", Map.of("mode", "FILE_QA", "question", "rollback receipt", "documentId", selected), key);
        assertThat(creation.statusCode()).isEqualTo(202);
        String id = deserialize(creation).path("id").asText();
        var result = finish(id);
        var source = result.at("/checkpoint/sources/0");
        assertThat(source.path("kind").asText()).isEqualTo("DOCUMENT");
        assertThat(source.path("url").asText()).contains(selected);
        assertThat(result.toString()).contains("signed ledger receipt").doesNotContain("Maple-PRIVATE");
        assertThat(get(source.path("url").asText()).path("text").asText()).contains("Atlas-QA");
        assertThat(post("/api/v1/runs", Map.of("mode", "FILE_QA", "question", "rollback receipt", "documentId", other), key)
                .statusCode()).isEqualTo(409);
        assertThat(send(request("/api/v1/documents/" + selected).DELETE().build()).statusCode()).isEqualTo(409);
        assertThat(get(source.path("url").asText()).path("text").asText()).contains("Atlas-QA");
        assertThat(send(request("/api/v1/documents/" + other).DELETE().build()).statusCode()).isEqualTo(204);
    }

    @Test
    void briefingProducesEvidenceFromBothAgentsAndDurableEditablePresentation() throws Exception {
        String document = upload("brief.md", "# 事件治理\n断线后恢复，任务重试采用同一编号。人工审核确认已记录的处置结果。");
        String id = create(Map.of("mode", "BRIEFING", "question", "断线恢复与人工审核", "documentId", document));
        var events = send(request("/api/v1/runs/" + id + "/events").GET().build());
        assertThat(events.body()).contains("document-retriever", "web-researcher", "presentation-renderer",
                "event:artifact.ready", "event:run.succeeded");
        var run = get("/api/v1/runs/" + id);
        assertThat(run.at("/checkpoint/sources").toString()).contains("\"DOCUMENT\"", "\"WEB\"");
        var original = download(id);
        String originalDigest = ContentDigest.sha256(original.body());
        assertThat(original.headers().firstValue("etag").orElseThrow()).isEqualTo('"' + originalDigest + '"');
        try (var ppt = new XMLSlideShow(new ByteArrayInputStream(original.body()))) {
            assertThat(ppt.getSlides().size()).isGreaterThanOrEqualTo(4);
            assertThat(ppt.getSlides().stream().flatMap(slide -> slide.getShapes().stream())
                    .filter(XSLFTextShape.class::isInstance).map(XSLFTextShape.class::cast)
                    .map(XSLFTextShape::getText)).anyMatch(text -> text.contains("引用来源"));
        }
        String revision = create(Map.of("mode", "BRIEFING", "question", "把人工审核放到前面", "parentId", id));
        var revised = finish(revision);
        assertThat(revised.path("parentId").asText()).isEqualTo(id);
        assertThat(revised.at("/checkpoint/sources")).isEqualTo(run.at("/checkpoint/sources"));
        assertThat(download(revision).body()).isNotEqualTo(original.body());
        assertThat(ContentDigest.sha256(download(id).body())).isEqualTo(originalDigest);

        assertThat(send(request("/api/v1/runs/" + id).DELETE().build()).statusCode()).isEqualTo(204);
        assertThat(get("/api/v1/runs").toString()).doesNotContain(id);
        assertThat(get("/api/v1/runs/" + revision).path("parentId").asText()).isEqualTo(id);
    }

    @Test
    void webQuestionUsesOneSearchAndA2aSharesTheSameRunAndArtifactContract() throws Exception {
        var card = deserialize(send(base("/.well-known/agent-card.json").GET().build()));
        assertThat(card.path("skills").size()).isEqualTo(5);
        assertThat(card.path("protocolVersion").asText()).isEqualTo("0.3.0");
        assertThat(card.at("/securitySchemes/workspace/scheme").asText()).isEqualTo("bearer");
        String messageId = UUID.randomUUID().toString();
        var message = Map.of("kind", "message", "role", "user", "messageId", messageId,
                "parts", new Object[]{Map.of("kind", "text", "text", "SSE cursor replay")});
        var params = Map.of("message", message, "metadata", Map.of("mode", "WEB_QA"));
        String id = rpc("message/send", params).at("/result/id").asText();
        assertThat(rpc("message/send", params).at("/result/id").asText()).isEqualTo(id);
        var run = finish(id);
        assertThat(run.path("searches").asInt()).isEqualTo(1);
        var task = rpc("tasks/get", Map.of("id", id)).path("result");
        assertThat(task.at("/status/state").asText()).isEqualTo("completed");
        assertThat(task.at("/artifacts/0/parts/1/data/sources/0/kind").asText()).isEqualTo("WEB");
        assertThat(rpc("tasks/cancel", Map.of("id", id)).at("/error/code").asInt()).isEqualTo(-32002);
        assertThat(rpc("message/stream", params).at("/error/code").asInt()).isEqualTo(-32601);
    }

    @Test
    void presentationConsumesUploadedDocumentWithoutSendingSearchQueries() throws Exception {
        String document = upload("plan.md", "# Checks\nA signed ledger receipt is required before rollout.");
        String id = create(Map.of("mode", "PRESENTATION", "question", "ledger rollout", "documentId", document));
        var run = finish(id);
        assertThat(run.path("searches").asInt()).isZero();
        assertThat(run.at("/checkpoint/sources/0/kind").asText()).isEqualTo("DOCUMENT");
        assertThat(download(id).statusCode()).isEqualTo(200);
    }

    private String upload(String filename, String body) throws Exception {
        return upload(filename, "text/plain", body.getBytes(StandardCharsets.UTF_8));
    }

    private String upload(String filename, String contentType, byte[] bytes) throws Exception {
        String boundary = "deepwork-" + UUID.randomUUID();
        String head = "--" + boundary + "\r\nContent-Disposition: form-data; name=\"file\"; filename=\"" + filename
                + "\"\r\nContent-Type: " + contentType + "\r\n\r\n";
        var multipart = HttpRequest.BodyPublishers.concat(HttpRequest.BodyPublishers.ofString(head),
                HttpRequest.BodyPublishers.ofByteArray(bytes), HttpRequest.BodyPublishers.ofString("\r\n--" + boundary + "--\r\n"));
        var response = send(request("/api/v1/documents").header("Content-Type", "multipart/form-data; boundary=" + boundary)
                .POST(multipart).build());
        assertThat(response.statusCode()).isEqualTo(201);
        return deserialize(response).path("id").asText();
    }

    private String create(Map<String, String> body) throws Exception {
        var response = post("/api/v1/runs", body, UUID.randomUUID().toString());
        assertThat(response.statusCode()).isEqualTo(202);
        return deserialize(response).path("id").asText();
    }

    private JsonNode finish(String id) throws Exception {
        var response = send(request("/api/v1/runs/" + id + "/events").GET().build());
        assertThat(response.body()).contains("event:run.succeeded");
        return get("/api/v1/runs/" + id);
    }

    private HttpResponse<byte[]> download(String id) throws Exception {
        var response = client.send(request("/api/v1/runs/" + id + "/presentation").GET().build(),
                HttpResponse.BodyHandlers.ofByteArray());
        assertThat(response.statusCode()).isEqualTo(200);
        assertThat(response.headers().firstValue("Content-Type").orElseThrow()).isEqualTo(SlideDeckRenderer.MEDIA_TYPE);
        return response;
    }

    private JsonNode rpc(String method, Object params) throws Exception {
        return deserialize(post("/a2a", Map.of("jsonrpc", "2.0", "id", 1, "method", method, "params", params), null));
    }

    private HttpResponse<String> post(String path, Object body, String key) throws Exception {
        var builder = request(path).header("Content-Type", "application/json");
        if (key != null) builder.header("Idempotency-Key", key);
        return send(builder.POST(HttpRequest.BodyPublishers.ofString(json.writeValueAsString(body))).build());
    }

    private JsonNode get(String path) throws Exception {
        var response = send(request(path).GET().build());
        assertThat(response.statusCode()).isEqualTo(200);
        return deserialize(response);
    }

    private JsonNode deserialize(HttpResponse<String> response) throws Exception {
        return json.readTree(response.body());
    }

    private HttpRequest.Builder request(String path) {
        return base(path).header("Authorization", "Bearer test-token");
    }

    private HttpRequest.Builder base(String path) {
        return HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path)).timeout(Duration.ofSeconds(18));
    }

    private HttpResponse<String> send(HttpRequest request) throws Exception {
        return client.send(request, HttpResponse.BodyHandlers.ofString());
    }
}
