/*
 * Copyright 2024-present Redouble AI, Inc. Authors
 *
 * Licensed under the Apache-2.0 license (https://www.apache.org/licenses/LICENSE-2.0).
 */

package ai.redouble.demo.concepts;

import ai.redouble.nucleo.harness.schema.*;

/**
 * What running a {@link CallBatch} took, the same numbers for both sides of the admission section.
 *
 * @author Andrey Santrosyan
 * @since 0.1.7 (2026-12-16)
 */
public class BatchOutcome {
    @LLMDescription("How long the whole batch took, in milliseconds")
    private Long elapsedMs;
    @LLMDescription("How many requests the model received")
    private Long requests;
    @LLMDescription("How many of them the model refused with a 429")
    private Long refused;

    public BatchOutcome() {
    }

    public BatchOutcome(Long elapsedMs, FakeModel model) {
        this.elapsedMs = elapsedMs;
        this.requests = model.getRequests();
        this.refused = model.getRefused();
    }

    public Long getElapsedMs() {
        return elapsedMs;
    }

    public void setElapsedMs(Long elapsedMs) {
        this.elapsedMs = elapsedMs;
    }

    public Long getRequests() {
        return requests;
    }

    public void setRequests(Long requests) {
        this.requests = requests;
    }

    public Long getRefused() {
        return refused;
    }

    public void setRefused(Long refused) {
        this.refused = refused;
    }
}
