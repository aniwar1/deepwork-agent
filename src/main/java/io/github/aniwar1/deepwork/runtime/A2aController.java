package io.github.aniwar1.deepwork.runtime;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.NullNode;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.MediaType;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.servlet.support.ServletUriComponentsBuilder;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

@RestController
class A2aController {
    private static final List<String> OUTPUTS = List.of("text/plain", SlideDeckRenderer.MEDIA_TYPE);

    private final ResearchStore store;
    private final ResearchBackend backend;
    private final WorkspaceAuth auth;
    private final String publicUrl;

    A2aController(ResearchStore store, ResearchBackend backend, WorkspaceAuth auth,
                  @Value("${deepwork.public-url:}") String publicUrl) {
        this.store = store;
        this.backend = backend;
        this.auth = auth;
        this.publicUrl = publicUrl.replaceFirst("/+$", "");
    }

    @GetMapping({"/.well-known/agent-card.json", "/.well-known/agent.json"})
    Map<String, Object> card() {
        Map<String, Object> card = new LinkedHashMap<>();
        card.put("protocolVersion", "0.3.0");
        card.put("name", "Deepwork");
        card.put("version", "2.0.0");
        card.put("description", "Evidence-linked research, document analysis and presentation generation.");
        card.put("url", baseUrl() + "/a2a");
        card.put("preferredTransport", "JSONRPC");
        card.put("capabilities", Map.of("streaming", false, "pushNotifications", false));
        card.put("defaultInputModes", List.of("text/plain"));
        card.put("defaultOutputModes", OUTPUTS);
        card.put("skills", List.of(
                skill("RESEARCH", "Deep research", "Plan and synthesize a report from web sources."),
                skill("WEB_QA", "Web question answering", "Find public evidence for a focused question."),
                skill("FILE_QA", "Document question answering", "Retrieve evidence from a workspace document."),
                skill("PRESENTATION", "Presentation", "Create a cited PowerPoint presentation."),
                skill("BRIEFING", "Research briefing", "Combine document and web evidence into a report and deck.")));
        if (auth.enabled()) {
            card.put("securitySchemes", Map.of("workspace", Map.of("type", "http", "scheme", "bearer")));
            card.put("security", List.of(Map.of("workspace", List.of())));
        }
        return card;
    }

    @PostMapping(value = "/a2a", consumes = MediaType.APPLICATION_JSON_VALUE, produces = MediaType.APPLICATION_JSON_VALUE)
    Map<String, Object> invoke(@RequestBody JsonNode request) {
        JsonNode id = request.path("id");
        if (!request.isObject() || (!id.isTextual() && !id.isIntegralNumber())
                || !"2.0".equals(request.path("jsonrpc").asText()) || !request.path("method").isTextual()) {
            return error(NullNode.getInstance(), -32600, "INVALID_REQUEST");
        }
        JsonNode params = request.path("params");
        try {
            Object result = switch (request.path("method").asText()) {
                case "message/send" -> submit(params);
                case "tasks/get" -> task(store.get(requiredText(params, "id"))
                        .orElseThrow(() -> new RpcProblem(-32001, "TASK_NOT_FOUND")));
                case "tasks/cancel" -> task(store.cancel(requiredText(params, "id"), true));
                default -> throw new RpcProblem(-32601, "METHOD_NOT_FOUND");
            };
            return Map.of("jsonrpc", "2.0", "id", id, "result", result);
        } catch (RpcProblem failure) {
            return error(id, failure.code, failure.getMessage());
        } catch (HttpProblem failure) {
            int code = switch (failure.getMessage()) {
                case "RUN_NOT_FOUND" -> -32001;
                case "RUN_NOT_CANCELABLE" -> -32002;
                case "IDEMPOTENCY_CONFLICT" -> -32010;
                default -> -32602;
            };
            return error(id, code, failure.getMessage());
        }
    }

    @ExceptionHandler(HttpMessageNotReadableException.class)
    Map<String, Object> parseError() {
        return error(NullNode.getInstance(), -32700, "PARSE_ERROR");
    }

    private Map<String, Object> submit(JsonNode params) {
        JsonNode message = params.path("message");
        String messageId = requiredText(message, "messageId");
        if (messageId.length() > 160 || !"user".equals(message.path("role").asText())
                || !"message".equals(message.path("kind").asText())) {
            throw new RpcProblem(-32602, "INVALID_MESSAGE");
        }
        if (message.hasNonNull("taskId") || message.hasNonNull("contextId")
                || params.path("configuration").path("blocking").asBoolean()) {
            throw new RpcProblem(-32004, "NEW_ASYNC_TASKS_ONLY");
        }
        if (params.path("configuration").hasNonNull("pushNotificationConfig")) {
            throw new RpcProblem(-32003, "PUSH_NOT_SUPPORTED");
        }
        JsonNode parts = message.path("parts");
        if (!parts.isArray() || parts.isEmpty() || parts.size() > 8) {
            throw new RpcProblem(-32602, "INVALID_PARTS");
        }
        List<String> text = new ArrayList<>();
        for (JsonNode part : parts) {
            if (!"text".equals(part.path("kind").asText())) {
                throw new RpcProblem(-32005, "TEXT_PARTS_ONLY");
            }
            text.add(requiredText(part, "text"));
        }
        JsonNode metadata = params.path("metadata");
        ResearchRun.Mode mode = mode(metadata.path("mode").asText("RESEARCH"));
        RunCommand command = RunCommand.normalize(String.join("\n", text), mode,
                metadata.path("documentId").asText(null), metadata.path("parentId").asText(null));
        String key = "a2a:" + ContentDigest.sha256(messageId.getBytes(StandardCharsets.UTF_8));
        return task(store.submit(key, command, backend.name()).run());
    }

    private Map<String, Object> task(ResearchRun run) {
        Map<String, Object> task = new LinkedHashMap<>();
        task.put("kind", "task");
        task.put("id", run.id());
        task.put("contextId", run.id());
        task.put("status", Map.of("state", switch (run.status()) {
            case QUEUED -> "submitted";
            case RUNNING -> "working";
            case SUCCEEDED -> "completed";
            case FAILED -> "failed";
            case CANCELLED -> "canceled";
        }, "timestamp", run.updatedAt().toString()));
        task.put("metadata", run.errorCode() == null ? Map.of("mode", run.mode())
                : Map.of("mode", run.mode(), "errorCode", run.errorCode()));
        if (run.status() == ResearchRun.Status.SUCCEEDED) {
            List<Map<String, Object>> parts = new ArrayList<>();
            var report = run.checkpoint().report();
            String findings = report.findings().stream()
                    .map(finding -> finding.text() + " [" + String.join(", ", finding.sourceIds()) + "]")
                    .collect(java.util.stream.Collectors.joining("\n"));
            if (!report.openQuestions().isEmpty()) {
                findings += "\n待核实\n" + String.join("\n", report.openQuestions());
            }
            parts.add(Map.of("kind", "text", "text", findings.strip()));
            parts.add(Map.of("kind", "data", "data", Map.of("report", report, "sources", run.checkpoint().sources())));
            if (run.mode().exportsDeck()) {
                parts.add(Map.of("kind", "file", "file", Map.of("name", "deepwork.pptx",
                        "mimeType", SlideDeckRenderer.MEDIA_TYPE, "uri", baseUrl() + "/api/v1/runs/" + run.id() + "/presentation")));
            }
            task.put("artifacts", List.of(Map.of("artifactId", run.id(), "name", "Evidence report", "parts", parts)));
        }
        return task;
    }

    private String baseUrl() {
        return publicUrl.isEmpty() ? ServletUriComponentsBuilder.fromCurrentContextPath().build().toUriString() : publicUrl;
    }

    private static String requiredText(JsonNode container, String field) {
        JsonNode value = container.path(field);
        if (!value.isTextual() || value.textValue().isBlank()) {
            throw new RpcProblem(-32602, "MISSING_" + field.toUpperCase(java.util.Locale.ROOT));
        }
        return value.textValue();
    }

    private static ResearchRun.Mode mode(String value) {
        try {
            return ResearchRun.Mode.valueOf(value);
        } catch (IllegalArgumentException invalid) {
            throw new RpcProblem(-32602, "UNKNOWN_MODE");
        }
    }

    private static Map<String, Object> skill(String id, String name, String description) {
        return Map.of("id", id, "name", name, "description", description, "tags", List.of("research", "evidence"));
    }

    private static Map<String, Object> error(JsonNode id, int code, String message) {
        return Map.of("jsonrpc", "2.0", "id", id, "error", Map.of("code", code, "message", message));
    }

    private static final class RpcProblem extends RuntimeException {
        private final int code;

        RpcProblem(int code, String message) {
            super(message);
            this.code = code;
        }
    }
}
