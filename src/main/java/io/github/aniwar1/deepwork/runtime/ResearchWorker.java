package io.github.aniwar1.deepwork.runtime;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

final class ResearchWorker implements AutoCloseable {
    private static final Logger LOG = LoggerFactory.getLogger(ResearchWorker.class);

    private final ResearchStore store;
    private final ResearchBackend backend;
    private final WorkflowExecutor workflow;
    private final int workers;
    private final ScheduledExecutorService executor;

    ResearchWorker(ResearchStore store, ResearchBackend backend, WorkflowExecutor workflow, int workers) {
        this.store = store;
        this.backend = backend;
        this.workflow = workflow;
        this.workers = workers;
        executor = Executors.newScheduledThreadPool(workers, Thread.ofPlatform().name("research-worker-", 0).factory());
    }

    void start() {
        for (int index = 0; index < workers; index++) {
            executor.scheduleWithFixedDelay(this::tick, 0, 250, TimeUnit.MILLISECONDS);
        }
    }

    void tick() {
        try {
            store.claim(backend.name()).ifPresent(this::execute);
        } catch (RuntimeException failure) {
            LOG.error("Research worker could not persist its state", failure);
        }
    }

    private void execute(ResearchStore.Claim claim) {
        ResearchRun.StageResult result;
        try {
            result = workflow.execute(claim.run());
        } catch (LiveResearchBackend.ProviderFailure failure) {
            store.fail(claim, failure.getMessage(), failure.retryable);
            return;
        } catch (ResearchRun.InvalidOutput failure) {
            store.fail(claim, failure.getMessage(), true);
            return;
        } catch (RuntimeException failure) {
            LOG.warn("Research stage failed for run {} with {}", claim.run().id(), failure.getClass().getSimpleName());
            store.fail(claim, "STAGE_FAILURE", false);
            return;
        }
        store.complete(claim, result);
    }

    @Override
    public void close() {
        executor.shutdownNow();
        try {
            executor.awaitTermination(5, TimeUnit.SECONDS);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
        }
    }
}
