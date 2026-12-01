/*
 * Copyright 2024-present Redouble AI, Inc. Authors
 *
 * Licensed under the Apache-2.0 license (https://www.apache.org/licenses/LICENSE-2.0).
 */

package ai.redouble.examples.artifacts;

import ai.redouble.nucleo.harness.schema.*;

/**
 * A question about one customer's orders, with the customer named for code to look them up.
 *
 * @author Andrey Santrosyan
 * @since 0.1.6 (2026-11-30)
 */
public class CustomerQuestion {
    @LLMDescription("The customer, like C-400")
    private String customerId;
    @LLMDescription("The question about the customer's orders")
    private String question;

    public CustomerQuestion() {
    }

    public CustomerQuestion(String customerId, String question) {
        this.customerId = customerId;
        this.question = question;
    }

    public String getCustomerId() {
        return customerId;
    }

    public void setCustomerId(String customerId) {
        this.customerId = customerId;
    }

    public String getQuestion() {
        return question;
    }

    public void setQuestion(String question) {
        this.question = question;
    }
}
