/*
 * Copyright 2024-present Redouble AI, Inc. Authors
 *
 * Licensed under the Apache-2.0 license (https://www.apache.org/licenses/LICENSE-2.0).
 */

package ai.redouble.examples.workflowscope;

import java.util.*;

/**
 * The orders the example reads, in memory so it runs anywhere. Smith's latest order is
 * A-2007; Jones, the friend Smith's email mentions, placed A-2015 later than that, so a search
 * for "the latest order" across both customers lands on Jones's.
 *
 * @author Andrey Santrosyan
 * @since 0.1.6 (2026-11-30)
 */
public final class OrderBook {
    private static final Map<String, List<PlacedOrder>> ORDERS = Map.of(
            "Smith", List.of(
                    new PlacedOrder("A-2001", "Smith", "2026-10-02", "a kettle", "DELIVERED"),
                    new PlacedOrder("A-2007", "Smith", "2026-11-12", "a stand mixer", "SHIPPED")),
            "Jones", List.of(
                    new PlacedOrder("A-1988", "Jones", "2026-09-18", "a toaster", "DELIVERED"),
                    new PlacedOrder("A-2015", "Jones", "2026-11-26", "a 65-inch television", "PROCESSING")));

    private OrderBook() {
    }

    /** Every order the customer placed; null for a customer with no orders. */
    public static List<PlacedOrder> of(String customerId) {
        return ORDERS.get(customerId);
    }
}
