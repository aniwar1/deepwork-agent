package io.github.aniwar1.deepwork.runtime;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;

import java.net.URI;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.Locale;
import java.util.regex.Pattern;

public record ResearchRun(
        String id, String question, String backend, Status status, Stage stage,
        int attempt, int searches, Instant createdAt, Instant updatedAt,
        Checkpoint checkpoint, String errorCode, Mode mode, String documentId, String parentId
) {
    public enum Status {
        QUEUED, RUNNING, SUCCEEDED, FAILED, CANCELLED;

        public boolean terminal() {
            return this == SUCCEEDED || this == FAILED || this == CANCELLED;
        }
    }

    public enum Mode {
        RESEARCH, WEB_QA, FILE_QA, PRESENTATION, BRIEFING;

        public boolean exportsDeck() {
            return this == PRESENTATION || this == BRIEFING;
        }
    }

    public enum Stage {
        PLAN("planner"), DOCUMENT_SEARCH("document-retriever"), COLLECT("web-researcher"),
        SYNTHESIZE("editor"), RENDER("presentation-renderer");

        final String agent;

        Stage(String agent) {
            this.agent = agent;
        }
    }

    public enum SourceKind { WEB, DOCUMENT }

    public record Source(String id, String title, String url, String excerpt, SourceKind kind, String locator) {
        private static final Pattern PDF_LOCATOR = Pattern.compile("PDF 第 ([1-9][0-9]*) 页 · 字符 [0-9]+–[0-9]+");
        private static final Pattern DOCUMENT_CHUNK = Pattern.compile("(/api/v1/documents/[0-9a-f-]{36})/chunks/[1-9][0-9]*");

        // 从已入库的定位信息恢复原页链接，旧任务的引用也可直接回看。
        @JsonInclude(JsonInclude.Include.NON_NULL)
        @JsonProperty(value = "pageUrl", access = JsonProperty.Access.READ_ONLY)
        public String pageUrl() {
            if (kind != SourceKind.DOCUMENT || title == null || !title.toLowerCase(Locale.ROOT).endsWith(".pdf")
                    || locator == null || url == null) {
                return null;
            }
            var page = PDF_LOCATOR.matcher(locator);
            var chunk = DOCUMENT_CHUNK.matcher(url);
            return page.matches() && chunk.matches() ? chunk.group(1) + "/pages/" + page.group(1) : null;
        }

        public Source {
            if (kind == null) {
                kind = SourceKind.WEB;
            }
        }

        public Source(String id, String title, String url, String excerpt) {
            this(id, title, url, excerpt, SourceKind.WEB, null);
        }

        static Source document(String title, String documentId, int ordinal, String locator, String excerpt) {
            return new Source(null, title, "/api/v1/documents/" + documentId + "/chunks/" + ordinal,
                    excerpt, SourceKind.DOCUMENT, locator);
        }
    }

    public record Finding(String text, List<String> sourceIds) {}

    public record Report(List<Finding> findings, List<String> openQuestions) {}

    public record Checkpoint(List<String> queries, int nextQuery, List<Source> sources, Report report) {
        static Checkpoint empty() {
            return new Checkpoint(List.of(), 0, List.of(), null);
        }

        static Checkpoint planned(List<String> queries) {
            if (queries == null || queries.size() > 4 || queries.isEmpty()) {
                throw new InvalidOutput("INVALID_PLAN");
            }
            List<String> normalized = queries.stream().map(query -> bounded(query, 300)).distinct().toList();
            return new Checkpoint(normalized, 0, List.of(), null);
        }

        Checkpoint collected(List<Source> found) {
            return new Checkpoint(queries, nextQuery + 1, mergeSources(found, SourceKind.WEB), null);
        }

        Checkpoint readDocument(List<Source> found) {
            return new Checkpoint(queries, nextQuery, mergeSources(found, SourceKind.DOCUMENT), null);
        }

        private List<Source> mergeSources(List<Source> found, SourceKind expected) {
            if (found == null) {
                throw new InvalidOutput("INVALID_SEARCH_RESULT");
            }
            List<Source> merged = new ArrayList<>(sources);
            Set<String> urls = new HashSet<>(sources.stream().map(Source::url).toList());
            for (Source source : found.stream().limit(4).toList()) {
                if (source == null || source.kind() != expected || !sourceUrl(source) || !urls.add(source.url())) {
                    continue;
                }
                merged.add(new Source("S" + (merged.size() + 1),
                        truncate(source.title(), 220, source.url()), source.url(),
                        truncate(source.excerpt(), 1_200, ""), source.kind(), source.locator()));
            }
            return List.copyOf(merged);
        }

        private static boolean sourceUrl(Source source) {
            if (source.kind() == SourceKind.DOCUMENT) {
                return source.url() != null
                        && Source.DOCUMENT_CHUNK.matcher(source.url()).matches();
            }
            return webUrl(source.url());
        }

        Checkpoint completed(Report draft) {
            if (draft == null || draft.findings() == null || draft.openQuestions() == null
                    || draft.findings().size() > 12 || draft.openQuestions().size() > 8
                    || (draft.findings().isEmpty() && draft.openQuestions().isEmpty())) {
                throw new InvalidOutput("INVALID_REPORT");
            }
            Set<String> knownIds = new HashSet<>(sources.stream().map(Source::id).toList());
            List<Finding> findings = draft.findings().stream().map(finding -> {
                if (finding == null || finding.sourceIds() == null || finding.sourceIds().isEmpty()
                        || finding.sourceIds().size() > 8
                        || finding.sourceIds().stream().anyMatch(id -> !knownIds.contains(id))) {
                    throw new InvalidOutput("INVALID_CITATION");
                }
                return new Finding(bounded(finding.text(), 2_000), finding.sourceIds().stream().distinct().toList());
            }).toList();
            return new Checkpoint(queries, nextQuery, sources,
                    new Report(findings, draft.openQuestions().stream().map(text -> bounded(text, 500)).toList()));
        }

        private static boolean webUrl(String value) {
            if (value == null || value.length() > 2_000) {
                return false;
            }
            try {
                URI uri = URI.create(value);
                return ("https".equalsIgnoreCase(uri.getScheme()) || "http".equalsIgnoreCase(uri.getScheme()))
                        && uri.getHost() != null && uri.getUserInfo() == null;
            } catch (IllegalArgumentException invalidUrl) {
                return false;
            }
        }

        private static String bounded(String value, int limit) {
            if (value == null || value.isBlank() || value.length() > limit) {
                throw new InvalidOutput("INVALID_PROVIDER_TEXT");
            }
            return value.strip();
        }

        static String truncate(String value, int limit, String fallback) {
            String text = value == null || value.isBlank() ? fallback : value.strip();
            int end = Math.min(limit, text.length());
            if (end < text.length() && Character.isHighSurrogate(text.charAt(end - 1))) {
                end--;
            }
            return text.substring(0, end);
        }
    }

    record StageResult(Stage nextStage, Checkpoint checkpoint, byte[] presentation) {
        StageResult(Stage nextStage, Checkpoint checkpoint) {
            this(nextStage, checkpoint, null);
        }
    }

    static final class InvalidOutput extends RuntimeException {
        InvalidOutput(String code) {
            super(code);
        }
    }
}
