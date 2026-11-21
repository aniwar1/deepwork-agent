package io.github.aniwar1.deepwork.runtime;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.core.io.ClassPathResource;
import org.springframework.core.io.ByteArrayResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.init.DatabasePopulatorUtils;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import org.springframework.transaction.support.TransactionTemplate;

import java.nio.file.Path;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;

import static io.github.aniwar1.deepwork.runtime.ResearchRun.*;
import static org.assertj.core.api.Assertions.*;

class ResearchStoreTest {
    private ResearchStore store;
    private JdbcTemplate jdbc;
    private MutableClock clock;
    private final ResearchBackend backend = new ResearchBackend.Demo();

    @BeforeEach
    void prepare() {
        clock = new MutableClock();
        store = newStore("jdbc:h2:mem:" + UUID.randomUUID() + ";DB_CLOSE_DELAY=-1");
    }

    @Test
    void concurrentIdenticalPostsReturnOneRunAndOneQueuedEvent() throws Exception {
        CountDownLatch start = new CountDownLatch(1);
        Callable<ResearchStore.Submission> submit = () -> {
            start.await();
            return store.submit("same-key", "研究事件重放", backend.name());
        };
        try (var threads = Executors.newFixedThreadPool(2)) {
            var first = threads.submit(submit);
            var second = threads.submit(submit);
            start.countDown();
            var results = List.of(first.get(), second.get());
            assertThat(results).extracting(ResearchStore.Submission::replayed).containsExactlyInAnyOrder(false, true);
            assertThat(results).extracting(item -> item.run().id()).containsOnly(results.getFirst().run().id());
            assertThat(store.events(results.getFirst().run().id(), 0)).extracting(ResearchStore.Event::type)
                    .containsExactly("run.queued");
        }
        assertThatThrownBy(() -> store.submit("same-key", "另一个问题", backend.name()))
                .isInstanceOf(HttpProblem.class).hasMessage("IDEMPOTENCY_CONFLICT");
    }

    @Test
    void reclaimedStageRejectsWritesByTheWorkerWithAnExpiredLease() {
        String id = create();
        var first = claim();
        assertThat(store.claim(backend.name())).isEmpty();
        clock.advance(11);
        assertThat(store.complete(first, workflow().execute(first.run()))).isFalse();

        var second = claim();
        assertThat(second.token()).isNotEqualTo(first.token());
        assertThat(second.run().attempt()).isEqualTo(2);
        store.fail(first, "STALE", false);
        assertThat(store.complete(second, workflow().execute(second.run()))).isTrue();
        assertThat(store.get(id).orElseThrow().stage()).isEqualTo(Stage.COLLECT);
        assertThat(store.events(id, 0)).extracting(ResearchStore.Event::type)
                .containsExactly("run.queued", "stage.started", "stage.recovered", "stage.started", "stage.completed");
    }

    @Test
    void aNewStoreRecoversFromFileWithoutRepeatingACompletedSearch(@org.junit.jupiter.api.io.TempDir Path path) {
        String url = "jdbc:h2:file:" + path.resolve("runs");
        store = newStore(url);
        String id = create();
        finish(claim());
        finish(claim());
        var interrupted = claim();
        assertThat(interrupted.run().checkpoint().nextQuery()).isEqualTo(1);
        long cursor = store.events(id, 0).getLast().id();

        store = newStore(url);
        clock.advance(11);
        var recovered = claim();
        assertThat(recovered.run().checkpoint().nextQuery()).isEqualTo(1);
        assertThat(recovered.run().searches()).isEqualTo(3);
        finish(recovered);
        finish(claim());
        var finished = store.get(id).orElseThrow();
        assertThat(finished.status()).isEqualTo(Status.SUCCEEDED);
        assertThat(finished.checkpoint().sources()).extracting(Source::id).containsExactly("S1", "S2");
        assertThat(store.events(id, cursor)).extracting(ResearchStore.Event::type).containsExactly(
                "stage.recovered", "stage.started", "stage.completed", "stage.started", "stage.completed", "run.succeeded");
    }

    @Test
    void cancellationWinsAgainstAWorkerThatAlreadyClaimedTheStage() {
        String id = create();
        var inFlight = claim();
        assertThat(store.cancel(id).status()).isEqualTo(Status.CANCELLED);
        assertThat(store.complete(inFlight, workflow().execute(inFlight.run()))).isFalse();
        store.fail(inFlight, "STALE", true);
        assertThat(store.cancel(id).status()).isEqualTo(Status.CANCELLED);
        assertThat(store.events(id, 0)).extracting(ResearchStore.Event::type)
                .containsExactly("run.queued", "stage.started", "run.cancelled");
    }

    @Test
    void retryRespectsBackoffAndStopsAfterThreeAttempts() {
        String id = create();
        store.fail(claim(), "PROVIDER_UNAVAILABLE", true);
        assertThat(store.claim(backend.name())).isEmpty();
        clock.advance(1);
        store.fail(claim(), "PROVIDER_UNAVAILABLE", true);
        clock.advance(1);
        assertThat(store.claim(backend.name())).isEmpty();
        clock.advance(1);
        store.fail(claim(), "PROVIDER_UNAVAILABLE", true);
        assertThat(store.get(id).orElseThrow().status()).isEqualTo(Status.FAILED);
        assertThat(store.claim(backend.name())).isEmpty();
    }

    @Test
    void countIncludesFailedSearchAttemptsAndBudgetStopsFurtherCalls() {
        String id = create();
        var plan = claim();
        assertThat(store.complete(plan, new StageResult(Stage.COLLECT,
                Checkpoint.planned(List.of("q1", "q2", "q3", "q4"))))).isTrue();
        for (int index = 0; index < 3; index++) {
            store.fail(claim(), "PROVIDER_UNAVAILABLE", true);
            clock.advance(1);
            store.fail(claim(), "PROVIDER_UNAVAILABLE", true);
            clock.advance(2);
            if (index < 2) {
                var search = claim();
                assertThat(store.complete(search, new StageResult(Stage.COLLECT,
                        search.run().checkpoint().collected(List.of())))).isTrue();
            }
        }
        var run = store.get(id).orElseThrow();
        assertThat(run.searches()).isEqualTo(8);
        assertThat(run.status()).isEqualTo(Status.FAILED);
        assertThat(store.claim(backend.name())).isEmpty();
    }

    @Test
    void citationsMustResolveToPersistedWebSources() {
        Checkpoint checkpoint = Checkpoint.planned(List.of("query")).collected(List.of(
                new Source(null, "Paper", "https://example.org/a", "excerpt"),
                new Source(null, "Duplicate", "https://example.org/a", "other"),
                new Source(null, "Unsafe", "javascript:alert(1)", "ignored")));
        assertThat(checkpoint.sources()).extracting(Source::id).containsExactly("S1");
        assertThatThrownBy(() -> checkpoint.completed(new Report(List.of(new Finding("Unverified", List.of("S9"))), List.of())))
                .isInstanceOf(InvalidOutput.class).hasMessage("INVALID_CITATION");
    }

    @Test
    void presentationWriteFailureRollsBackTerminalStateAndDeliveryEvent() {
        String id = store.submit("deck", RunCommand.normalize("可靠任务", Mode.PRESENTATION, null, null),
                backend.name()).run().id();
        var next = claim();
        while (next.run().stage() != Stage.RENDER) {
            finish(next);
            next = claim();
        }
        var render = next;
        var result = workflow().execute(render.run());
        jdbc.execute("ALTER TABLE run_artifacts ADD CONSTRAINT deny_artifact CHECK (byte_size < 0)");

        assertThatThrownBy(() -> store.complete(render, result))
                .isInstanceOf(org.springframework.dao.DataIntegrityViolationException.class);
        assertThat(store.get(id).orElseThrow().status()).isEqualTo(Status.RUNNING);
        assertThat(store.events(id, 0)).extracting(ResearchStore.Event::type)
                .doesNotContain("artifact.ready", "run.succeeded");

        jdbc.execute("ALTER TABLE run_artifacts DROP CONSTRAINT deny_artifact");
        assertThat(store.complete(render, result)).isTrue();
        assertThat(store.get(id).orElseThrow().status()).isEqualTo(Status.SUCCEEDED);
        assertThat(store.artifact(id).sha256()).isEqualTo(ContentDigest.sha256(result.presentation()));
    }

    @Test
    void previousH2RowsRetainTheirReportEventsAndIdempotencyAfterUpgrade() throws Exception {
        String url = "jdbc:h2:mem:" + UUID.randomUUID() + ";DB_CLOSE_DELAY=-1";
        JdbcDataSource db = new JdbcDataSource();
        db.setURL(url);
        var schema = new ClassPathResource("runtime/schema.sql");
        String sql = schema.getContentAsString(StandardCharsets.UTF_8);
        String originalSchema = sql.substring(0, sql.indexOf("CREATE TABLE IF NOT EXISTS documents"));
        DatabasePopulatorUtils.execute(new ResourceDatabasePopulator(
                new ByteArrayResource(originalSchema.getBytes(StandardCharsets.UTF_8))), db);
        var original = new JdbcTemplate(db);
        original.update("""
                INSERT INTO research_runs(id, request_key, question, backend, status, stage, checkpoint,
                                          available_at, created_at, updated_at)
                VALUES ('old', 'old-key', '历史任务', 'demo', 'SUCCEEDED', 'SYNTHESIZE', ?, 1, 1, 1)
                """, """
                {"queries":["legacy"],"nextQuery":1,
                 "sources":[{"id":"S1","title":"Spec","url":"https://example.org","excerpt":"source"}],
                 "report":{"findings":[{"text":"Existing report","sourceIds":["S1"]}],"openQuestions":[]}}
                """);
        original.update("INSERT INTO research_events(run_id, event_type, payload, created_at) VALUES ('old', 'run.succeeded', '{}', 1)");

        store = newStore(url);
        var replay = store.submit("old-key", "历史任务", backend.name());
        assertThat(replay.replayed()).isTrue();
        assertThat(replay.run().mode()).isEqualTo(Mode.RESEARCH);
        assertThat(replay.run().checkpoint().sources().getFirst().kind()).isEqualTo(SourceKind.WEB);
        assertThat(replay.run().checkpoint().report().findings().getFirst().text()).isEqualTo("Existing report");
        assertThat(store.events("old", 0)).extracting(ResearchStore.Event::type).containsExactly("run.succeeded");
    }

    private String create() {
        return store.submit("new-run", "如何可靠地恢复执行？", backend.name()).run().id();
    }

    private ResearchStore.Claim claim() {
        return store.claim(backend.name()).orElseThrow();
    }

    private void finish(ResearchStore.Claim claim) {
        assertThat(store.complete(claim, workflow().execute(claim.run()))).isTrue();
    }

    private WorkflowExecutor workflow() {
        return new WorkflowExecutor(backend, null, store, new SlideDeckRenderer());
    }

    private ResearchStore newStore(String url) {
        JdbcDataSource db = new JdbcDataSource();
        db.setURL(url);
        DatabasePopulatorUtils.execute(new ResourceDatabasePopulator(new ClassPathResource("runtime/schema.sql")), db);
        jdbc = new JdbcTemplate(db);
        return new ResearchStore(jdbc, new TransactionTemplate(new DataSourceTransactionManager(db)),
                new ObjectMapper(), clock, Duration.ofSeconds(10));
    }

    private static final class MutableClock extends Clock {
        private Instant time = Instant.parse("2026-01-01T00:00:00Z");
        void advance(long seconds) { time = time.plusSeconds(seconds); }
        @Override public Instant instant() { return time; }
        @Override public ZoneId getZone() { return ZoneOffset.UTC; }
        @Override public Clock withZone(ZoneId zone) { throw new UnsupportedOperationException(); }
    }
}
