/*
 * Copyright 2024-present Redouble AI, Inc. Authors
 *
 * Licensed under the Apache-2.0 license (https://www.apache.org/licenses/LICENSE-2.0).
 */

package ai.redouble.demo;

import ai.redouble.nucleo.harness.*;
import ai.redouble.nucleo.harness.observability.*;

import java.time.*;

/**
 * A run streamed to the page: an observer on the runtime's message bus that writes the run's
 * lines and ends the stream from the run's own terminal event. {@link RunStream} submits the
 * run under it and watches the handle for the one case the observer cannot see, a run that
 * settled without its terminal event reaching the stream.
 *
 * @author Andrey Santrosyan
 * @since 0.1.6 (2026-11-30)
 */
public interface StreamedRun extends JobObserver<JobEvent> {
    /** Whether the stream ended within the wait: the run's own terminal event came through and wrote the last line. */
    boolean awaitEnd(Duration wait) throws InterruptedException;

    /** Writes the failure as the last line and ends the stream; nothing when the stream already ended. */
    void fail(Throwable failure);
}
