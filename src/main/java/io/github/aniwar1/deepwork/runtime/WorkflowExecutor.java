package io.github.aniwar1.deepwork.runtime;

import java.util.List;
import java.util.stream.Collectors;

import static io.github.aniwar1.deepwork.runtime.ResearchRun.*;

final class WorkflowExecutor {
    private final ResearchBackend backend;
    private final DocumentLibrary documents;
    private final ResearchStore store;
    private final SlideDeckRenderer renderer;

    WorkflowExecutor(ResearchBackend backend, DocumentLibrary documents, ResearchStore store, SlideDeckRenderer renderer) {
        this.backend = backend;
        this.documents = documents;
        this.store = store;
        this.renderer = renderer;
    }

    StageResult execute(ResearchRun run) {
        Checkpoint checkpoint = run.checkpoint();
        return switch (run.stage()) {
            case PLAN -> plan(run);
            case DOCUMENT_SEARCH -> new StageResult(checkpoint.queries().isEmpty() ? Stage.SYNTHESIZE : Stage.COLLECT,
                    checkpoint.readDocument(documents.search(run.documentId(), run.question())));
            case COLLECT -> {
                Checkpoint next = checkpoint.collected(backend.search(checkpoint.queries().get(checkpoint.nextQuery())));
                yield new StageResult(next.nextQuery() == next.queries().size() ? Stage.SYNTHESIZE : Stage.COLLECT, next);
            }
            case SYNTHESIZE -> {
                Report report = checkpoint.sources().isEmpty()
                        ? new Report(List.of(), List.of("没有匹配的证据，无法核实该问题。"))
                        : backend.synthesize(synthesisInput(run), checkpoint.sources());
                yield new StageResult(run.mode().exportsDeck() ? Stage.RENDER : null, checkpoint.completed(report));
            }
            case RENDER -> new StageResult(null, checkpoint, renderer.render(run));
        };
    }

    private StageResult plan(ResearchRun run) {
        if (run.parentId() != null) {
            Checkpoint previous = store.get(run.parentId()).orElseThrow().checkpoint();
            return new StageResult(Stage.SYNTHESIZE, new Checkpoint(List.of(), 0, previous.sources(), null));
        }
        Checkpoint checkpoint = switch (run.mode()) {
            case WEB_QA -> Checkpoint.planned(List.of(Checkpoint.truncate(run.question(), 300, "")));
            case FILE_QA -> Checkpoint.empty();
            case PRESENTATION -> run.documentId() == null
                    ? Checkpoint.planned(backend.plan(run.question())) : Checkpoint.empty();
            case RESEARCH, BRIEFING -> Checkpoint.planned(backend.plan(run.question()));
        };
        return new StageResult(run.documentId() == null ? Stage.COLLECT : Stage.DOCUMENT_SEARCH, checkpoint);
    }

    private String synthesisInput(ResearchRun run) {
        if (run.parentId() == null) {
            return run.question();
        }
        ResearchRun previous = store.get(run.parentId()).orElseThrow();
        String findings = previous.checkpoint().report().findings().stream()
                .map(Finding::text).collect(Collectors.joining("\n"));
        return "原任务：" + previous.question() + "\n原报告结论：\n"
                + Checkpoint.truncate(findings, 4_000, "") + "\n修订要求：" + run.question();
    }
}
