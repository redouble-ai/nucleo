/*
 * Copyright 2024-present Redouble AI, Inc. Authors
 *
 * Licensed under the Apache-2.0 license (https://www.apache.org/licenses/LICENSE-2.0).
 */

package ai.redouble.examples.workflowscope;

import ai.redouble.nucleo.harness.schema.*;

import java.util.*;

/**
 * What {@link OrderHistoryTool} returns: the orders of one customer.
 *
 * @author Andrey Santrosyan
 * @since 0.1.6 (2026-11-30)
 */
public class OrderList {
    @LLMDescription("The customer's orders")
    private List<PlacedOrder> orders;

    public List<PlacedOrder> getOrders() {
        return orders;
    }

    public void setOrders(List<PlacedOrder> orders) {
        this.orders = orders;
    }
}
