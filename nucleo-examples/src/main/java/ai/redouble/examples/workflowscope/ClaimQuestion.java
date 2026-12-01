/*
 * Copyright 2024-present Redouble AI, Inc. Authors
 *
 * Licensed under the Apache-2.0 license (https://www.apache.org/licenses/LICENSE-2.0).
 */

package ai.redouble.examples.workflowscope;

import ai.redouble.nucleo.tools.thinking.*;

/**
 * The question a claim review answers, in plain words.
 *
 * @author Andrey Santrosyan
 * @since 0.1.6 (2026-11-30)
 */
public class ClaimQuestion extends ThinkerInput {
    public ClaimQuestion() {
    }

    public ClaimQuestion(String question) {
        setQuery(question);
    }
}
