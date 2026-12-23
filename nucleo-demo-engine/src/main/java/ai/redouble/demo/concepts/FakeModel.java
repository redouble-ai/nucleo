/*
 * Copyright 2024-present Redouble AI, Inc. Authors
 *
 * Licensed under the Apache-2.0 license (https://www.apache.org/licenses/LICENSE-2.0).
 */

package ai.redouble.demo.concepts;

import ai.redouble.nucleo.harness.errors.http.*;

/**
 * A stand-in for a model provider that does one thing as a real one does: it counts tokens
 * against a per-minute limit and refuses a call that does not fit with a 429. The limit refills
 * with the clock, and starts empty, as when the rest of the application has just spent the
 * minute. A refused call costs nothing here; some providers count those against the limit too,
 * which makes retrying cost more than this section shows.
 *
 * @author Andrey Santrosyan
 * @since 0.1.7 (2026-12-16)
 */
public class FakeModel {
    /** The limit, 2,000 tokens a second; {@link CallBatch#demo()} says what that makes of the batch. */
    public static final int TOKENS_PER_MINUTE = 120_000;
    private static final double TOKENS_PER_NANO = TOKENS_PER_MINUTE / 60e9;
    private double available;
    private long refilledAt = System.nanoTime();
    private long requests;
    private long refused;

    /** Serves the item, taking its tokens and its time, or refuses it at once. */
    public void call(BatchItem item) throws Http429Exception, InterruptedException {
        synchronized (this) {
            requests++;
            long now = System.nanoTime();
            available = Math.min(TOKENS_PER_MINUTE, available + (now - refilledAt) * TOKENS_PER_NANO);
            refilledAt = now;
            if (available < item.getTokens()) {
                refused++;
                throw new Http429Exception("fake model", "/v1/messages", "tokens per minute exceeded");
            }
            available -= item.getTokens();
        }
        Thread.sleep(item.getWorkMs());
    }

    public synchronized long getRequests() {
        return requests;
    }

    public synchronized long getRefused() {
        return refused;
    }
}
