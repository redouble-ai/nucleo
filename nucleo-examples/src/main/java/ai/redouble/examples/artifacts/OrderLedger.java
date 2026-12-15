/*
 * Copyright 2024-present Redouble AI, Inc. Authors
 *
 * Licensed under the Apache-2.0 license (https://www.apache.org/licenses/LICENSE-2.0).
 */

package ai.redouble.examples.artifacts;

import java.time.*;
import java.util.*;

/**
 * The orders this example reads: forty orders of customer C-400 that look alike. The order
 * numbers differ in their last digits, the promised dates are a day apart, and the notes carry
 * exact counts, so a model that writes them out again can change one character with nothing
 * nearby to tell it so. Two of them are delayed, the two to pass on.
 *
 * @author Andrey Santrosyan
 * @since 0.1.6 (2026-11-30)
 */
public final class OrderLedger {
    /** The customer whose orders these are. */
    public static final String CUSTOMER = "C-400";
    private static final List<OrderRecord> ORDERS = build();

    private OrderLedger() {
    }

    /** A fresh copy of every order of the customer, in order; null for any other customer. */
    public static List<OrderRecord> of(String customerId) {
        if (!CUSTOMER.equals(customerId)) {
            return null;
        }
        List<OrderRecord> copies = new ArrayList<>();
        for (OrderRecord order : ORDERS) {
            OrderRecord copy = new OrderRecord();
            copy.setOrderNumber(order.getOrderNumber());
            copy.setStatus(order.getStatus());
            copy.setPromisedFor(order.getPromisedFor());
            copy.setNote(order.getNote());
            copies.add(copy);
        }
        return copies;
    }

    private static List<OrderRecord> build() {
        List<OrderRecord> orders = new ArrayList<>();
        LocalDate first = LocalDate.of(2026, 11, 2);
        for (int i = 0; i < 40; i++) {
            OrderRecord order = new OrderRecord();
            // short numbers that differ from their neighbours in the last digits only
            order.setOrderNumber("A-" + (10471 + i * 7));
            order.setPromisedFor(first.plusDays(i).toString());
            int boxes = 12 + (i * 5) % 9;
            if (i == 13 || i == 27) {
                order.setStatus("DELAYED");
                order.setNote((1 + i % 4) + " of " + boxes + " boxes held in Secaucus");
            }
            else if (i < 30) {
                order.setStatus("DELIVERED");
                order.setNote(boxes + " boxes delivered");
            }
            else {
                order.setStatus("SHIPPED");
                order.setNote(boxes + " boxes shipped");
            }
            orders.add(order);
        }
        return orders;
    }
}
