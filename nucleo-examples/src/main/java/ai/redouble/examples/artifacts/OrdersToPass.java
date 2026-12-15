/*
 * Copyright 2024-present Redouble AI, Inc. Authors
 *
 * Licensed under the Apache-2.0 license (https://www.apache.org/licenses/LICENSE-2.0).
 */

package ai.redouble.examples.artifacts;

import ai.redouble.nucleo.harness.schema.*;

import java.util.*;

/**
 * The input of {@link PassOnByCopyTool}: the question, and every order of the customer as plain
 * text for the model to read.
 *
 * @author Andrey Santrosyan
 * @since 0.1.6 (2026-11-30)
 */
public class OrdersToPass {
    @LLMDescription("Which orders to pass on")
    private String question;
    @LLMDescription("Every order of the customer")
    private List<OrderCopy> orders;

    public String getQuestion() {
        return question;
    }

    public void setQuestion(String question) {
        this.question = question;
    }

    public List<OrderCopy> getOrders() {
        return orders;
    }

    public void setOrders(List<OrderCopy> orders) {
        this.orders = orders;
    }
}
