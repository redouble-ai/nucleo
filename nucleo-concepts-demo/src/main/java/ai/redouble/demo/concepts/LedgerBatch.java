/*
 * Copyright 2024-present Redouble AI, Inc. Authors
 *
 * Licensed under the Apache-2.0 license (https://www.apache.org/licenses/LICENSE-2.0).
 */

package ai.redouble.demo.concepts;

import ai.redouble.nucleo.harness.schema.*;

/**
 * A batch of entries to post, by count: the input of {@link LedgerDrill}, and its answer with
 * how many were posted and how long the batch took.
 *
 * @author Andrey Santrosyan
 * @since 0.1.6 (2026-11-30)
 */
public class LedgerBatch {
    @LLMDescription("How many entries the batch holds")
    private Long entries;
    @LLMDescription("How many entries were posted")
    private Long posted;
    @LLMDescription("How long the whole batch took, in milliseconds")
    private Long elapsedMs;

    public Long getEntries() {
        return entries;
    }

    public void setEntries(Long entries) {
        this.entries = entries;
    }

    public Long getPosted() {
        return posted;
    }

    public void setPosted(Long posted) {
        this.posted = posted;
    }

    public Long getElapsedMs() {
        return elapsedMs;
    }

    public void setElapsedMs(Long elapsedMs) {
        this.elapsedMs = elapsedMs;
    }
}
