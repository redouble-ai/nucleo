/*
 * Copyright 2024-present Redouble AI, Inc. Authors
 *
 * Licensed under the Apache-2.0 license (https://www.apache.org/licenses/LICENSE-2.0).
 */

package ai.redouble.examples.workflowscope;

import ai.redouble.examples.scope.*;
import ai.redouble.nucleo.harness.schema.*;
import ai.redouble.nucleo.tools.thinking.*;

/**
 * The input of {@link FileReviewAgent}: which customer's file to review, and for what. The
 * calling agent's model writes it, so the customer id here is a claim too, judged against the
 * flow's binding before the reviewing agent starts.
 *
 * @author Andrey Santrosyan
 * @since 0.1.6 (2026-11-30)
 */
public class FileReview extends ThinkerInput implements CustomerScoped {
    @LLMRequired
    @LLMDescription("The customer whose claim file to review, like Smith")
    private String customerId;

    public FileReview() {
    }

    public FileReview(String customerId, String question) {
        this.customerId = customerId;
        setQuery(question);
    }

    @Override
    public String getCustomerId() {
        return customerId;
    }

    public void setCustomerId(String customerId) {
        this.customerId = customerId;
    }
}
