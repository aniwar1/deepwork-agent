package cn.hollis.llm.mentor.agent.runtime;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import static cn.hollis.llm.mentor.agent.runtime.ResearchRun.*;

final class ResearchStore {
    static final int MAX_ATTEMPTS = 3;
    static final int SEARCH_BUDGET = 8;

    record Submission(ResearchRun run, boolean replayed) {}
    record Claim(ResearchRun run, String token) {}
    record Event(long id, String type, JsonNode data, Instant createdAt) {}

    private final JdbcTemplate jdbc;
    private final TransactionTemplate tx;
    private final ObjectMapper json;
    private final Clock clock;
    private final Duration lease;

    ResearchStore(JdbcTemplate jdbc, TransactionTemplate tx, ObjectMapper json, Clock clock, Duration lease) {
        this.jdbc = jdbc;
        this.tx = tx;
        this.json = json;
        this.clock = clock;
        this.lease = lease;
    }

    Submission submit(String key, String question, String backend) {
        String id = UUID.randomUUID().toString();
        long now = clock.millis();
        try {
            return tx.execute(ignored -> {
                jdbc.update("""
                        INSERT INTO research_runs(id, request_key, question, backend, status, stage, checkpoint,
                                                  available_at, created_at, updated_at)
                        VALUES (?, ?, ?, ?, 'QUEUED', 'PLAN', ?, ?, ?, ?)
                        """, id, key, question, backend, encode(Checkpoint.empty()), now, now, now);
                event(id, "run.queued", Map.of("backend", backend), now);
                return new Submission(get(id).orElseThrow(), false);
            });
        } catch (DuplicateKeyException duplicate) {
            ResearchRun existing = jdbc.query("SELECT * FROM research_runs WHERE request_key = ?", runs(), key)
                    .stream().findFirst().orElseThrow(() -> duplicate);
            if (!existing.question().equals(question) || !existing.backend().equals(backend)) {
                throw new HttpProblem(409, "IDEMPOTENCY_CONFLICT");
            }
            return new Submission(existing, true);
        }
    }

    Optional<ResearchRun> get(String id) {
        return jdbc.query("SELECT * FROM research_runs WHERE id = ?", runs(), id).stream().findFirst();
    }

    List<Event> events(String runId, long after) {
        return jdbc.query("""
                SELECT id, event_type, payload, created_at FROM research_events
                WHERE run_id = ? AND id > ? ORDER BY id LIMIT 100
                """, (rs, row) -> new Event(rs.getLong(1), rs.getString(2),
                decode(rs.getString(3), JsonNode.class), Instant.ofEpochMilli(rs.getLong(4))), runId, after);
    }

    Optional<Claim> claim(String backend) {
        return tx.execute(ignored -> {
            long now = clock.millis();
            Optional<ResearchRun> found = jdbc.query("""
                    SELECT * FROM research_runs WHERE backend = ? AND status IN ('QUEUED', 'RUNNING')
                      AND available_at <= ? ORDER BY available_at, id FETCH FIRST ROW ONLY FOR UPDATE SKIP LOCKED
                    """, runs(), backend, now).stream().findFirst();
            if (found.isEmpty()) {
                return Optional.empty();
            }
            ResearchRun run = found.get();
            if (run.attempt() >= MAX_ATTEMPTS || (run.stage() == Stage.COLLECT && run.searches() >= SEARCH_BUDGET)) {
                terminal(run.id(), Status.FAILED,
                        run.attempt() >= MAX_ATTEMPTS ? "ATTEMPTS_EXHAUSTED" : "SEARCH_BUDGET_EXHAUSTED", now);
                return Optional.empty();
            }
            String token = UUID.randomUUID().toString();
            int searches = run.searches() + (run.stage() == Stage.COLLECT ? 1 : 0);
            jdbc.update("""
                    UPDATE research_runs SET status = 'RUNNING', attempt = attempt + 1, searches = ?,
                      lease_token = ?, available_at = ?, updated_at = ? WHERE id = ?
                    """, searches, token, now + lease.toMillis(), now, run.id());
            if (run.status() == Status.RUNNING) {
                event(run.id(), "stage.recovered", Map.of("stage", run.stage()), now);
            }
            event(run.id(), "stage.started", Map.of("stage", run.stage(), "attempt", run.attempt() + 1,
                    "searches", searches), now);
            return Optional.of(new Claim(get(run.id()).orElseThrow(), token));
        });
    }

    boolean complete(Claim claim, StageResult result) {
        return Boolean.TRUE.equals(tx.execute(ignored -> {
            long now = clock.millis();
            ResearchRun run = claim.run();
            Stage next = result.nextStage();
            Status status = next == null ? Status.SUCCEEDED : Status.QUEUED;
            int updated = jdbc.update("""
                    UPDATE research_runs SET status = ?, stage = ?, checkpoint = ?, attempt = 0,
                      updated_at = ?, available_at = ?, lease_token = NULL, error_code = NULL
                    WHERE id = ? AND status = 'RUNNING' AND lease_token = ? AND available_at > ?
                    """, status.name(), next == null ? run.stage().name() : next.name(), encode(result.checkpoint()),
                    now, now, run.id(), claim.token(), now);
            if (updated == 0) {
                return false;
            }
            event(run.id(), "stage.completed", Map.of("stage", run.stage(),
                    "completedQueries", result.checkpoint().nextQuery(), "sources", result.checkpoint().sources().size()), now);
            if (status.terminal()) {
                event(run.id(), "run.succeeded", Map.of("findings", result.checkpoint().report().findings().size()), now);
            }
            return true;
        }));
    }

    void fail(Claim claim, String code, boolean retryable) {
        tx.executeWithoutResult(ignored -> {
            long now = clock.millis();
            ResearchRun run = claim.run();
            boolean retry = retryable && run.attempt() < MAX_ATTEMPTS
                    && (run.stage() != Stage.COLLECT || run.searches() < SEARCH_BUDGET);
            int updated = jdbc.update("""
                    UPDATE research_runs SET status = ?, error_code = ?, lease_token = NULL,
                      available_at = ?, updated_at = ?
                    WHERE id = ? AND status = 'RUNNING' AND lease_token = ? AND available_at > ?
                    """, retry ? "QUEUED" : "FAILED", code, retry ? now + (1_000L << (run.attempt() - 1)) : now,
                    now, run.id(), claim.token(), now);
            if (updated == 1) {
                event(run.id(), retry ? "stage.retry_scheduled" : "run.failed",
                        Map.of("stage", run.stage(), "code", code), now);
            }
        });
    }

    ResearchRun cancel(String id) {
        return tx.execute(ignored -> {
            long now = clock.millis();
            int updated = jdbc.update("""
                    UPDATE research_runs SET status = 'CANCELLED', lease_token = NULL, updated_at = ?, error_code = NULL
                    WHERE id = ? AND status IN ('QUEUED', 'RUNNING')
                    """, now, id);
            if (updated == 1) {
                event(id, "run.cancelled", Map.of(), now);
            }
            return get(id).orElseThrow(() -> new HttpProblem(404, "RUN_NOT_FOUND"));
        });
    }

    private void terminal(String id, Status status, String code, long now) {
        jdbc.update("UPDATE research_runs SET status = ?, error_code = ?, lease_token = NULL, updated_at = ? WHERE id = ?",
                status.name(), code, now, id);
        event(id, "run.failed", Map.of("code", code), now);
    }

    private void event(String id, String type, Map<String, ?> data, long now) {
        jdbc.update("INSERT INTO research_events(run_id, event_type, payload, created_at) VALUES (?, ?, ?, ?)",
                id, type, encode(data), now);
    }

    private RowMapper<ResearchRun> runs() {
        return (rs, row) -> new ResearchRun(rs.getString("id"), rs.getString("question"), rs.getString("backend"),
                Status.valueOf(rs.getString("status")), Stage.valueOf(rs.getString("stage")),
                rs.getInt("attempt"), rs.getInt("searches"),
                Instant.ofEpochMilli(rs.getLong("created_at")), Instant.ofEpochMilli(rs.getLong("updated_at")),
                decode(rs.getString("checkpoint"), Checkpoint.class), rs.getString("error_code"));
    }

    private String encode(Object value) {
        try {
            return json.writeValueAsString(value);
        } catch (JsonProcessingException exception) {
            throw new IllegalStateException("Research data could not be encoded", exception);
        }
    }

    private <T> T decode(String value, Class<T> type) {
        try {
            return json.readValue(value, type);
        } catch (JsonProcessingException exception) {
            throw new IllegalStateException("Research data could not be decoded", exception);
        }
    }
}
