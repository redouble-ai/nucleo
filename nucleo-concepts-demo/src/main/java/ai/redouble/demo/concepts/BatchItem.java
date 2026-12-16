/*
 * Copyright 2024-present Redouble AI, Inc. Authors
 *
 * Licensed under the Apache-2.0 license (https://www.apache.org/licenses/LICENSE-2.0).
 */

package ai.redouble.demo.concepts;

import ai.redouble.nucleo.harness.schema.*;

/**
 * One piece of work of the admission section: a call to the {@link FakeModel} that costs
 * tokens, or work that needs no model and costs none, such as a database query.
 *
 * @author Andrey Santrosyan
 * @since 0.1.7 (2026-12-16)
 */
public class BatchItem {
    @LLMDescription("The item's number within its batch")
    private Long number;
    @LLMDescription("The model tokens the item costs, 0 when it calls no model")
    private Long tokens;
    @LLMDescription("How long the work takes once it runs, in milliseconds")
    private Long workMs;

    public BatchItem() {
    }

    public BatchItem(Long number, Long tokens, Long workMs) {
        this.number = number;
        this.tokens = tokens;
        this.workMs = workMs;
    }

    public Long getNumber() {
        return number;
    }

    public void setNumber(Long number) {
        this.number = number;
    }

    public Long getTokens() {
        return tokens;
    }

    public void setTokens(Long tokens) {
        this.tokens = tokens;
    }

    public Long getWorkMs() {
        return workMs;
    }

    public void setWorkMs(Long workMs) {
        this.workMs = workMs;
    }
}
