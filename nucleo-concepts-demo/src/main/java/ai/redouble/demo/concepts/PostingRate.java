/*
 * Copyright 2024-present Redouble AI, Inc. Authors
 *
 * Licensed under the Apache-2.0 license (https://www.apache.org/licenses/LICENSE-2.0).
 */

package ai.redouble.demo.concepts;

import ai.redouble.nucleo.harness.admission.*;

/**
 * The posting service's rate: {@value #MAX_REQUESTS} postings a second. It stands where a
 * model's tokens per minute stand in a real run: spent when a job is granted, given back by
 * the clock rather than by the job.
 *
 * <p>The number is set against the ledger pool so that the two limits bind in turn. Four
 * connections each held for {@value PostEntryTool#WORK_MS} ms pass about 5.7 postings a second;
 * a rate of five is below that, so after the first burst it is the rate that holds the line
 * while a connection stands free, and the page shows postings waiting that hold no connection.
 * A rate at or above the pool's throughput would never bind, and the drill would show one limit
 * where it exists to show two.
 *
 * @author Andrey Santrosyan
 * @since 0.1.6 (2026-11-30)
 */
public class PostingRate extends ElasticWindowRateLimiter {
    /** How many postings the service takes in one window. */
    static final int MAX_REQUESTS = 5;
    /** The window, a second. */
    static final long WINDOW_MS = 1_000;

    PostingRate() {
    }

    @Override
    protected long getBaseWindowMs() {
        return WINDOW_MS;
    }

    @Override
    protected int getMaxRequests() {
        return MAX_REQUESTS;
    }

    @Override
    public String limiterName() {
        return "posting-rate";
    }
}
