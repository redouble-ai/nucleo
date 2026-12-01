/*
 * Copyright 2024-present Redouble AI, Inc. Authors
 *
 * Licensed under the Apache-2.0 license (https://www.apache.org/licenses/LICENSE-2.0).
 */

package ai.redouble.examples.artifacts;

import ai.redouble.nucleo.harness.schema.*;
import ai.redouble.nucleo.tools.thinking.*;

/**
 * What {@link HandoffAgent} answers: one sentence in its model's words, and in
 * {@code artifact_refs} the orders the notice was written for.
 *
 * @author Andrey Santrosyan
 * @since 0.1.6 (2026-11-30)
 */
public class HandoffReport extends ThinkerOutput<SimpleReasoning> {
    @LLMRequired
    @LLMDescription("One sentence saying which orders were handed on and what came back")
    private String summary;

    public HandoffReport() {
        setReasoning(new SimpleReasoning());
    }

    public String getSummary() {
        return summary;
    }

    public void setSummary(String summary) {
        this.summary = summary;
    }
}
