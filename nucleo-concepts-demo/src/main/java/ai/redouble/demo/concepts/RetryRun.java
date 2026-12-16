/*
 * Copyright 2024-present Redouble AI, Inc. Authors
 *
 * Licensed under the Apache-2.0 license (https://www.apache.org/licenses/LICENSE-2.0).
 */

package ai.redouble.demo.concepts;

import ai.redouble.nucleo.harness.errors.http.*;
import org.slf4j.*;

import java.io.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.function.*;

/**
 * Runs the batch the usual way, with no part of the runtime: an executor, and a call that is
 * refused with a 429 waits and tries again. The wait is the random exponential backoff that
 * providers recommend, at random between one second and a ceiling that doubles with every
 * refusal, up to a minute; a call is retried until it is served. Each item runs in one
 * transaction, as a method marked transactional does, so it takes one of
 * {@link BatchConnections#CAPACITY} connections first and gives it back when it is done. While a
 * call sleeps, it keeps its thread and its connection. The other side of the section is
 * {@link AdmissionDrill}.
 *
 * <p>Every change of an item is one line: {@code {type: "item", number, state, refusals}}, with
 * {@code state} one of {@code waiting} (for a connection, reported only when none is free),
 * {@code running}, {@code asleep} and {@code done}. The last line is
 * {@code workflow_complete} with the {@link BatchOutcome}, or {@code workflow_failed} with the
 * message, as on every other run of the page.
 *
 * @author Andrey Santrosyan
 * @since 0.1.7 (2026-12-16)
 */
public class RetryRun {
    private static final Logger log = LoggerFactory.getLogger(RetryRun.class);
    private static final long FIRST_WAIT_MS = 1_000;
    private static final long LONGEST_WAIT_MS = 60_000;
    private final CallBatch batch;
    private final Integer workers;
    private final Consumer<Map<String, Object>> line;
    private final Runnable onEnd;
    private final FakeModel model = new FakeModel();
    private final Semaphore connections = new Semaphore(BatchConnections.CAPACITY, true);
    private boolean closed;

    /**
     * @param workers the size of the thread pool the items run on; null runs each on a virtual thread of its own
     * @param line    where a line goes
     * @param onEnd   closes the stream, called once after the last line
     */
    public RetryRun(CallBatch batch, Integer workers, Consumer<Map<String, Object>> line, Runnable onEnd) {
        this.batch = batch;
        this.workers = workers;
        this.line = line;
        this.onEnd = onEnd;
    }

    /** Starts the run and returns; the lines come from the run's own threads. */
    public void start() {
        Thread.ofVirtual().name("retry-run").start(this::run);
    }

    private void run() {
        long started = System.nanoTime();
        try (ExecutorService executor = workers != null ? Executors.newFixedThreadPool(workers) : Executors.newVirtualThreadPerTaskExecutor()) {
            List<Future<?>> running = new ArrayList<>();
            for (BatchItem item : batch.getItems()) {
                running.add(executor.submit(() -> {
                    inTransaction(item);
                    return null;
                }));
            }
            for (Future<?> item : running) {
                item.get();
            }
            write(Map.of("type", "workflow_complete", "answer", new BatchOutcome((System.nanoTime() - started) / 1_000_000, model)));
        }
        catch (ExecutionException | InterruptedException e) {
            log.error("The retry run failed", e);
            write(Map.of("type", "workflow_failed", "message", String.valueOf(e.getMessage())));
        }
        finally {
            onEnd.run();
        }
    }

    private void inTransaction(BatchItem item) throws InterruptedException {
        if (!connections.tryAcquire(0, TimeUnit.SECONDS)) {
            report(item, "waiting", 0);
            connections.acquire();
        }
        try {
            int refusals = work(item);
            // reported before the connection goes back, so the lines never show more items holding one than there are
            report(item, "done", refusals);
        }
        finally {
            connections.release();
        }
    }

    /** Does the item's work, however many attempts it takes, and returns how many of them were refused. */
    private int work(BatchItem item) throws InterruptedException {
        int refusals = 0;
        while (true) {
            report(item, "running", refusals);
            try {
                if (item.getTokens() > 0) {
                    model.call(item);
                }
                else {
                    Thread.sleep(item.getWorkMs());
                }
                return refusals;
            }
            catch (Http429Exception refused) {
                refusals++;
                report(item, "asleep", refusals);
                Thread.sleep(backoffMs(refusals));
            }
        }
    }

    /** The wait after the n-th refusal: at random between one second and 2^(n-1) seconds, a minute at most. */
    static long backoffMs(int refusals) {
        // six doublings pass the longest wait, so the shift never needs to go further
        long ceiling = Math.min(LONGEST_WAIT_MS, FIRST_WAIT_MS << Math.min(refusals - 1, 6));
        return ThreadLocalRandom.current().nextLong(FIRST_WAIT_MS, ceiling + 1);
    }

    private void report(BatchItem item, String state, int refusals) {
        write(Map.of("type", "item", "number", item.getNumber(), "state", state, "refusals", refusals));
    }

    private synchronized void write(Map<String, Object> values) {
        if (closed) {
            return;
        }
        try {
            line.accept(values);
        }
        catch (UncheckedIOException | IllegalStateException gone) {
            // the browser left: the run ends by itself, nobody is reading the lines
            closed = true;
            log.info("The retry run lost its reader ({}); it runs to its end unwatched", gone.getMessage());
        }
    }
}
