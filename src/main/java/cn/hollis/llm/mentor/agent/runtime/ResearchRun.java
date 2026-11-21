package cn.hollis.llm.mentor.agent.runtime;

import java.net.URI;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

public record ResearchRun(
        String id, String question, String backend, Status status, Stage stage,
        int attempt, int searches, Instant createdAt, Instant updatedAt,
        Checkpoint checkpoint, String errorCode
) {
    public enum Status {
        QUEUED, RUNNING, SUCCEEDED, FAILED, CANCELLED;

        public boolean terminal() {
            return this == SUCCEEDED || this == FAILED || this == CANCELLED;
        }
    }

    public enum Stage { PLAN, COLLECT, SYNTHESIZE }

    public record Source(String id, String title, String url, String excerpt) {}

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
            if (found == null) {
                throw new InvalidOutput("INVALID_SEARCH_RESULT");
            }
            List<Source> merged = new ArrayList<>(sources);
            Set<String> urls = new HashSet<>(sources.stream().map(Source::url).toList());
            for (Source source : found.stream().limit(4).toList()) {
                if (source == null || !webUrl(source.url()) || !urls.add(source.url())) {
                    continue;
                }
                merged.add(new Source("S" + (merged.size() + 1),
                        truncate(source.title(), 220, source.url()),
                        source.url(), truncate(source.excerpt(), 1_200, "")));
            }
            return new Checkpoint(queries, nextQuery + 1, List.copyOf(merged), null);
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

        private static String truncate(String value, int limit, String fallback) {
            String text = value == null || value.isBlank() ? fallback : value.strip();
            int end = Math.min(limit, text.length());
            if (end < text.length() && Character.isHighSurrogate(text.charAt(end - 1))) {
                end--;
            }
            return text.substring(0, end);
        }
    }

    record StageResult(Stage nextStage, Checkpoint checkpoint) {
        static StageResult execute(ResearchRun run, ResearchBackend backend) {
            return switch (run.stage()) {
                case PLAN -> new StageResult(Stage.COLLECT, Checkpoint.planned(backend.plan(run.question())));
                case COLLECT -> {
                    Checkpoint saved = run.checkpoint();
                    Checkpoint next = saved.collected(backend.search(saved.queries().get(saved.nextQuery())));
                    yield new StageResult(next.nextQuery() == next.queries().size() ? Stage.SYNTHESIZE : Stage.COLLECT, next);
                }
                case SYNTHESIZE -> {
                    Checkpoint saved = run.checkpoint();
                    Report report = saved.sources().isEmpty()
                            ? new Report(List.of(), List.of("没有可用来源，无法核实该问题。"))
                            : backend.synthesize(run.question(), saved.sources());
                    yield new StageResult(null, saved.completed(report));
                }
            };
        }
    }

    static final class InvalidOutput extends RuntimeException {
        InvalidOutput(String code) {
            super(code);
        }
    }
}
