package io.github.aniwar1.deepwork.runtime;

import java.util.UUID;

import static io.github.aniwar1.deepwork.runtime.ResearchRun.Mode;

record RunCommand(String question, Mode mode, String documentId, String parentId) {
    static RunCommand normalize(String question, Mode mode, String documentId, String parentId) {
        if (question == null || question.isBlank() || question.length() > 2_000) {
            throw new HttpProblem(400, "INVALID_QUESTION");
        }
        Mode selected = mode == null ? Mode.RESEARCH : mode;
        if (parentId != null && (!selected.exportsDeck() || documentId != null)) {
            throw new HttpProblem(400, "INVALID_REVISION");
        }
        if ((selected == Mode.FILE_QA || selected == Mode.BRIEFING) && documentId == null && parentId == null) {
            throw new HttpProblem(400, "DOCUMENT_REQUIRED");
        }
        if (documentId != null && (selected == Mode.RESEARCH || selected == Mode.WEB_QA)) {
            throw new HttpProblem(400, "DOCUMENT_NOT_ALLOWED");
        }
        return new RunCommand(question.strip(), selected, uuid(documentId), uuid(parentId));
    }

    static String key(String key) {
        if (key == null || key.startsWith("a2a:") || !key.matches("[A-Za-z0-9._:-]{1,128}")) {
            throw new HttpProblem(400, "INVALID_IDEMPOTENCY_KEY");
        }
        return key;
    }

    private static String uuid(String value) {
        if (value == null) {
            return null;
        }
        try {
            UUID id = UUID.fromString(value);
            if (id.toString().equalsIgnoreCase(value)) {
                return id.toString();
            }
        } catch (IllegalArgumentException invalid) {
            throw new HttpProblem(400, "INVALID_RESOURCE_ID");
        }
        throw new HttpProblem(400, "INVALID_RESOURCE_ID");
    }
}
