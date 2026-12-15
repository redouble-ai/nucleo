/*
 * Copyright 2024-present Redouble AI, Inc. Authors
 *
 * Licensed under the Apache-2.0 license (https://www.apache.org/licenses/LICENSE-2.0).
 */

package ai.redouble.examples.workflowscope;

import ai.redouble.nucleo.tools.thinking.*;

/**
 * An email from a customer, as it arrived.
 *
 * @author Andrey Santrosyan
 * @since 0.1.6 (2026-11-30)
 */
public class CustomerEmail extends ThinkerInput {
    public CustomerEmail() {
    }

    public CustomerEmail(String email) {
        setQuery(email);
    }
}
