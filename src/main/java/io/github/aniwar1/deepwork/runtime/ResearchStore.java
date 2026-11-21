package io.github.aniwar1.deepwork.runtime;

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
import java.util.Objects;
import java.util.UUID;

import static io.github.aniwar1.deepwork.runtime.ResearchRun.*;

final class ResearchStore {
    static final int MAX_ATTEMPTS = 3;
    static final int SEARCH_BUDGET = 8;

    record Submission(ResearchRun run, boolean replayed) {}
    record Claim(ResearchRun run, String token) {}
    record Event(long id, String type, JsonNode data, Instant createdAt) {}
    record Summary(String id, String question, Mode mode, Status status, Instant createdAt) {}
    record Artifact(String mediaType, String sha256, byte[] bytes) {}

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
        return submit(key, new RunCommand(question, Mode.RESEARCH, null, null), backend);
    }

    Submission submit(String key, RunCommand command, String backend) {
        String id = UUID.randomUUID().toString();
        long now = clock.millis();
        Optional<ResearchRun> prior = jdbc.query("SELECT * FROM research_runs WHERE request_key = ?", runs(), key)
                .stream().findFirst();
        if (prior.isPresent()) {
            return replay(prior.get(), command, backend);
        }
        try {
            return tx.execute(ignored -> {
                String documentId = command.documentId();
                if (command.parentId() != null) {
                    ResearchRun parent = get(command.parentId())
                            .orElseThrow(() -> new HttpProblem(404, "PARENT_RUN_NOT_FOUND"));
                    if (parent.mode() != command.mode() || parent.status() != Status.SUCCEEDED) {
                        throw new HttpProblem(409, "PARENT_NOT_REVISABLE");
                    }
                    documentId = parent.documentId();
                }
                if (documentId != null && jdbc.queryForList(
                        "SELECT id FROM documents WHERE id = ? FOR UPDATE", String.class, documentId).isEmpty()) {
                    throw new HttpProblem(404, "DOCUMENT_NOT_FOUND");
                }
                jdbc.update("""
                        INSERT INTO research_runs(id, request_key, question, backend, status, stage, checkpoint,
                                                  available_at, created_at, updated_at, mode, document_id, parent_id)
                        VALUES (?, ?, ?, ?, 'QUEUED', 'PLAN', ?, ?, ?, ?, ?, ?, ?)
                        """, id, key, command.question(), backend, encode(Checkpoint.empty()), now, now, now,
                        command.mode().name(), documentId, command.parentId());
                event(id, "run.queued", Map.of("backend", backend, "mode", command.mode()), now);
                return new Submission(get(id).orElseThrow(), false);
            });
        } catch (DuplicateKeyException duplicate) {
            ResearchRun existing = jdbc.query("SELECT * FROM research_runs WHERE request_key = ?", runs(), key)
                    .stream().findFirst().orElseThrow(() -> duplicate);
            return replay(existing, command, backend);
        }
    }

    private Submission replay(ResearchRun existing, RunCommand command, String backend) {
        String originalDocument = existing.parentId() == null ? existing.documentId() : null;
        if (!existing.question().equals(command.question()) || !existing.backend().equals(backend)
                || existing.mode() != command.mode() || !Objects.equals(originalDocument, command.documentId())
                || !Objects.equals(existing.parentId(), command.parentId())) {
            throw new HttpProblem(409, "IDEMPOTENCY_CONFLICT");
        }
        return new Submission(existing, true);
    }

    List<Summary> history(String before) {
        if (before == null) {
            return jdbc.query("""
                    SELECT id, question, mode, status, created_at FROM research_runs WHERE archived_at IS NULL
                    ORDER BY created_at DESC, id DESC LIMIT 20
                    """, summaries());
        }
        ResearchRun anchor = get(before).orElseThrow(() -> new HttpProblem(404, "RUN_NOT_FOUND"));
        long created = anchor.createdAt().toEpochMilli();
        return jdbc.query("""
                SELECT id, question, mode, status, created_at FROM research_runs WHERE archived_at IS NULL
                AND (created_at < ? OR (created_at = ? AND id < ?))
                ORDER BY created_at DESC, id DESC LIMIT 20
                """, summaries(), created, created, anchor.id());
    }

    void archive(String id) {
        tx.executeWithoutResult(ignored -> {
            long now = clock.millis();
            int updated = jdbc.update("""
                    UPDATE research_runs SET archived_at = ? WHERE id = ? AND archived_at IS NULL
                    AND status IN ('SUCCEEDED', 'FAILED', 'CANCELLED')
                    """, now, id);
            if (updated == 1) {
                event(id, "run.archived", Map.of(), now);
            } else if (!get(id).orElseThrow(() -> new HttpProblem(404, "RUN_NOT_FOUND")).status().terminal()) {
                throw new HttpProblem(409, "RUN_ACTIVE");
            }
        });
    }

    Artifact artifact(String id) {
        return jdbc.query("SELECT media_type, digest, content FROM run_artifacts WHERE run_id = ?",
                        (rs, row) -> new Artifact(rs.getString(1), rs.getString(2), rs.getBytes(3)), id)
                .stream().findFirst().orElseThrow(() -> new HttpProblem(404, "ARTIFACT_NOT_FOUND"));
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
                event(run.id(), "stage.recovered", Map.of("stage", run.stage(), "agent", run.stage().agent), now);
            }
            event(run.id(), "stage.started", Map.of("stage", run.stage(), "attempt", run.attempt() + 1,
                    "searches", searches, "agent", run.stage().agent), now);
            return Optional.of(new Claim(get(run.id()).orElseThrow(), token));
        });
    }

    boolean complete(Claim claim, StageResult result) {
        return Boolean.TRUE.equals(tx.execute(ignored -> {
            long now = clock.millis();
            ResearchRun run = claim.run();
            if ((run.stage() == Stage.RENDER) != (result.presentation() != null)) {
                throw new IllegalStateException("Render stage must own the presentation artifact");
            }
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
            if (result.presentation() != null) {
                byte[] bytes = result.presentation();
                String digest = ContentDigest.sha256(bytes);
                jdbc.update("""
                        INSERT INTO run_artifacts(run_id, media_type, digest, byte_size, content) VALUES (?, ?, ?, ?, ?)
                        """, run.id(), SlideDeckRenderer.MEDIA_TYPE, digest, bytes.length, bytes);
                event(run.id(), "artifact.ready", Map.of("sha256", digest, "bytes", bytes.length), now);
            }
            event(run.id(), "stage.completed", Map.of("stage", run.stage(),
                    "completedQueries", result.checkpoint().nextQuery(), "sources", result.checkpoint().sources().size(),
                    "nextAgent", next == null ? "delivery" : next.agent), now);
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
        return cancel(id, false);
    }

    ResearchRun cancel(String id, boolean strict) {
        return tx.execute(ignored -> {
            long now = clock.millis();
            int updated = jdbc.update("""
                    UPDATE research_runs SET status = 'CANCELLED', lease_token = NULL, updated_at = ?, error_code = NULL
                    WHERE id = ? AND status IN ('QUEUED', 'RUNNING')
                    """, now, id);
            if (updated == 1) {
                event(id, "run.cancelled", Map.of(), now);
            }
            ResearchRun result = get(id).orElseThrow(() -> new HttpProblem(404, "RUN_NOT_FOUND"));
            if (strict && updated == 0) {
                throw new HttpProblem(409, "RUN_NOT_CANCELABLE");
            }
            return result;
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
                decode(rs.getString("checkpoint"), Checkpoint.class), rs.getString("error_code"), Mode.valueOf(rs.getString("mode")),
                rs.getString("document_id"), rs.getString("parent_id"));
    }

    private RowMapper<Summary> summaries() {
        return (rs, row) -> new Summary(rs.getString("id"), rs.getString("question"),
                Mode.valueOf(rs.getString("mode")), Status.valueOf(rs.getString("status")),
                Instant.ofEpochMilli(rs.getLong("created_at")));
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
