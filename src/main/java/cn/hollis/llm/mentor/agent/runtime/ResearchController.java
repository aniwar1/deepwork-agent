package cn.hollis.llm.mentor.agent.runtime;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.CacheControl;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.http.codec.ServerSentEvent;
import org.springframework.web.bind.annotation.*;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;

@RestController
@RequestMapping("/api/v1/research/runs")
class ResearchController {
    private final ResearchStore store;
    private final ResearchBackend backend;
    private final String token;

    ResearchController(ResearchStore store, ResearchBackend backend, @Value("${deepwork.access-token:}") String token) {
        this.store = store;
        this.backend = backend;
        this.token = token;
    }

    record StartRequest(String question) {}
    record EventPage(List<ResearchStore.Event> events, boolean terminal) {}

    @PostMapping
    ResponseEntity<ResearchRun> create(@RequestHeader(value = "Idempotency-Key", required = false) String key,
                                      @RequestHeader(value = "Authorization", required = false) String authorization,
                                      @RequestBody StartRequest body) {
        authorize(authorization);
        if (key == null || !key.matches("[A-Za-z0-9._:-]{1,128}")) {
            throw new HttpProblem(400, "INVALID_IDEMPOTENCY_KEY");
        }
        if (body.question() == null || body.question().isBlank() || body.question().length() > 2_000) {
            throw new HttpProblem(400, "INVALID_QUESTION");
        }
        var submission = store.submit(key, body.question().strip(), backend.name());
        return ResponseEntity.status(submission.replayed() ? 200 : 202)
                .location(URI.create("/api/v1/research/runs/" + submission.run().id()))
                .cacheControl(CacheControl.noStore()).body(submission.run());
    }

    @GetMapping("/{id}")
    ResponseEntity<ResearchRun> get(@PathVariable String id,
                                   @RequestHeader(value = "Authorization", required = false) String authorization) {
        authorize(authorization);
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(find(id));
    }

    @PostMapping("/{id}/cancel")
    ResponseEntity<ResearchRun> cancel(@PathVariable String id,
                                      @RequestHeader(value = "Authorization", required = false) String authorization) {
        authorize(authorization);
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(store.cancel(id));
    }

    @GetMapping(value = "/{id}/events", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    ResponseEntity<Flux<ServerSentEvent<ResearchStore.Event>>> events(@PathVariable String id,
            @RequestHeader(value = "Authorization", required = false) String authorization,
            @RequestHeader(value = "Last-Event-ID", required = false) String lastEventId,
            @RequestParam(defaultValue = "0") long after) {
        authorize(authorization);
        find(id);
        long start = cursor(lastEventId, after);
        AtomicLong cursor = new AtomicLong(start);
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

    @ExceptionHandler(HttpProblem.class)
    ResponseEntity<Map<String, String>> problem(HttpProblem error) {
        return ResponseEntity.status(error.status).cacheControl(CacheControl.noStore())
                .body(Map.of("code", error.getMessage()));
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

    private void authorize(String authorization) {
        if (token.isEmpty()) {
            return;
        }
        if (authorization == null || !MessageDigest.isEqual(("Bearer " + token).getBytes(StandardCharsets.UTF_8),
                authorization.getBytes(StandardCharsets.UTF_8))) {
            throw new HttpProblem(401, "UNAUTHORIZED");
        }
    }
}
