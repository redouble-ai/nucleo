/*
 * Copyright 2024-present Redouble AI, Inc. Authors
 *
 * Licensed under the Apache-2.0 license (https://www.apache.org/licenses/LICENSE-2.0).
 */

package ai.redouble.examples.artifacts;

import ai.redouble.nucleo.harness.schema.*;

import java.util.*;

/**
 * What {@link PassOnByCopyTool}'s model answers: the selected orders, written out in full by
 * the model itself.
 *
 * @author Andrey Santrosyan
 * @since 0.1.6 (2026-11-30)
 */
public class PassedByCopy {
    @LLMRequired
    @LLMDescription("Each order the question asks for, written out in full with every field as given")
    private List<OrderCopy> orders;

    public List<OrderCopy> getOrders() {
        return orders;
    }

    public void setOrders(List<OrderCopy> orders) {
        this.orders = orders;
    }
}
