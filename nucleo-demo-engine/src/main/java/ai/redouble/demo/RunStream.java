/*
 * Copyright 2024-present Redouble AI, Inc. Authors
 *
 * Licensed under the Apache-2.0 license (https://www.apache.org/licenses/LICENSE-2.0).
 */

package ai.redouble.demo;

import ai.redouble.nucleo.events.*;
import ai.redouble.nucleo.harness.*;

import java.time.*;
import java.util.concurrent.*;

/**
 * Starts a run whose lines a {@link StreamedRun} writes to the page, the same way for every
 * streamed endpoint of every host. The observer is subscribed before the job is submitted, so
 * the first scheduling events are already on the wire. The stream ends from the run's own
 * terminal event, written by the observer after every line before it, since the dispatcher
 * publishes that event before it settles the handle and the bus delivers in order. A watcher
 * on a virtual thread waits for the handle and then for that end, and ends the stream itself
 * only when the run settled without its terminal event ever arriving; it unsubscribes the
 * observer either way.
 *
 * @author Andrey Santrosyan
 * @since 0.1.6 (2026-11-30)
 */
public final class RunStream {
    /**
     * How long the watcher waits for the run's own terminal event to end the stream once the
     * handle settled. The dispatcher publishes the event before it settles the handle and the
     * bus delivers in order, so the wait covers the bus's delivery alone.
     */
    public static final Duration TERMINAL_EVENT_WAIT = Duration.ofSeconds(5);

    private RunStream() {
    }

    /**
     * Subscribes the observer, submits the run's root job and starts the watcher.
     *
     * @param name what the watcher thread is named after, with the root job's id appended
     */
    public static void start(JobDispatcher dispatcher, Job<?> root, StreamedRun run, String name) {
        MessageBus.Subscription subscription = dispatcher.subscribe(run, JobEvent.class);
        JobHandle<?> handle = dispatcher.submit(root);
        Thread.ofVirtual().name(name + "-" + root.getId()).start(() -> {
            try {
                Throwable settled = null;
                try {
                    handle.get();
                }
                catch (ExecutionException e) {
                    settled = e.getCause() != null ? e.getCause() : e;
                }
                if (!run.awaitEnd(TERMINAL_EVENT_WAIT)) {
                    run.fail(settled != null ? settled
                            : new IllegalStateException("The run settled without its terminal event reaching the stream"));
                }
            }
            catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                run.fail(e);
            }
            finally {
                subscription.unsubscribe();
            }
        });
    }
}
