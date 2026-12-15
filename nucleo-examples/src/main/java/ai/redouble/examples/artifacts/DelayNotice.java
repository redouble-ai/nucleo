/*
 * Copyright 2024-present Redouble AI, Inc. Authors
 *
 * Licensed under the Apache-2.0 license (https://www.apache.org/licenses/LICENSE-2.0).
 */

package ai.redouble.examples.artifacts;

import ai.redouble.nucleo.harness.schema.*;
import ai.redouble.nucleo.tools.thinking.*;

/**
 * What {@link DelayNoticeAgent} answers: the notice in its model's words, and in
 * {@code artifact_refs} the orders it was handed, which reach the caller as the tool's objects.
 *
 * @author Andrey Santrosyan
 * @since 0.1.6 (2026-11-30)
 */
public class DelayNotice extends ThinkerOutput<SimpleReasoning> {
    @LLMRequired
    @LLMDescription("The delay notice to the customer")
    private String notice;

    public DelayNotice() {
        setReasoning(new SimpleReasoning());
    }

    public String getNotice() {
        return notice;
    }

    public void setNotice(String notice) {
        this.notice = notice;
    }
}
