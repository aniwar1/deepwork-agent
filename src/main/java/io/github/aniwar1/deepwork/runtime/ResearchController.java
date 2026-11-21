package io.github.aniwar1.deepwork.runtime;

import org.springframework.http.CacheControl;
import org.springframework.http.ContentDisposition;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.http.codec.ServerSentEvent;
import org.springframework.web.bind.annotation.*;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

import java.net.URI;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;

@RestController
@RequestMapping({"/api/v1/runs", "/api/v1/research/runs"})
class ResearchController {
    private final ResearchStore store;
    private final ResearchBackend backend;

    ResearchController(ResearchStore store, ResearchBackend backend) {
        this.store = store;
        this.backend = backend;
    }

    record EventPage(List<ResearchStore.Event> events, boolean terminal) {}

    @PostMapping
    ResponseEntity<ResearchRun> create(@RequestHeader(value = "Idempotency-Key", required = false) String key,
                                      @RequestBody RunCommand command) {
        RunCommand normalized = RunCommand.normalize(command.question(), command.mode(), command.documentId(), command.parentId());
        var submission = store.submit(RunCommand.key(key), normalized, backend.name());
        return ResponseEntity.status(submission.replayed() ? 200 : 202)
                .location(URI.create("/api/v1/runs/" + submission.run().id()))
                .cacheControl(CacheControl.noStore()).body(submission.run());
    }

    @GetMapping
    ResponseEntity<List<ResearchStore.Summary>> history(@RequestParam(required = false) String before) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(store.history(before));
    }

    @GetMapping("/{id}")
    ResponseEntity<ResearchRun> get(@PathVariable String id) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(find(id));
    }

    @PostMapping("/{id}/cancel")
    ResponseEntity<ResearchRun> cancel(@PathVariable String id) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(store.cancel(id));
    }

    @DeleteMapping("/{id}")
    ResponseEntity<Void> archive(@PathVariable String id) {
        store.archive(id);
        return ResponseEntity.noContent().build();
    }

    @GetMapping("/{id}/presentation")
    ResponseEntity<byte[]> presentation(@PathVariable String id) {
        ResearchRun run = find(id);
        var artifact = store.artifact(run.id());
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).eTag('"' + artifact.sha256() + '"')
                .contentType(MediaType.parseMediaType(artifact.mediaType()))
                .headers(headers -> headers.setContentDisposition(
                        ContentDisposition.attachment().filename("deepwork-" + run.id() + ".pptx").build()))
                .body(artifact.bytes());
    }

    @GetMapping(value = "/{id}/events", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    ResponseEntity<Flux<ServerSentEvent<ResearchStore.Event>>> events(@PathVariable String id,
            @RequestHeader(value = "Last-Event-ID", required = false) String lastEventId,
            @RequestParam(defaultValue = "0") long after) {
        find(id);
        AtomicLong cursor = new AtomicLong(cursor(lastEventId, after));
        Flux<ServerSentEvent<ResearchStore.Event>> stream = Flux.interval(Duration.ZERO, Duration.ofMillis(300))
                .onBackpressureDrop()
                .concatMap(tick -> Mono.fromCallable(() -> {
                    boolean terminal = find(id).status().terminal();
                    List<ResearchStore.Event> events = store.events(id, cursor.get());
                    if (!events.isEmpty()) {
                        cursor.set(events.getLast().id());
                    }
                    return new EventPage(events, terminal);
                }).subscribeOn(Schedulers.boundedElastic()), 1)
                .takeUntil(page -> page.terminal() && page.events().size() < 100)
                .concatMapIterable(EventPage::events)
                .map(event -> ServerSentEvent.builder(event).id(Long.toString(event.id())).event(event.type()).build())
                .take(Duration.ofSeconds(55));
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).header("X-Accel-Buffering", "no").body(stream);
    }

    private ResearchRun find(String id) {
        return store.get(id).orElseThrow(() -> new HttpProblem(404, "RUN_NOT_FOUND"));
    }

    private long cursor(String header, long after) {
        try {
            long value = header == null ? after : Long.parseLong(header);
            if (value >= 0) {
                return value;
            }
        } catch (NumberFormatException invalidCursor) {
            throw new HttpProblem(400, "INVALID_EVENT_CURSOR");
        }
        throw new HttpProblem(400, "INVALID_EVENT_CURSOR");
    }
}
