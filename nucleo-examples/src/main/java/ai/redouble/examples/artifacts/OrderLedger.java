/*
 * Copyright 2024-present Redouble AI, Inc. Authors
 *
 * Licensed under the Apache-2.0 license (https://www.apache.org/licenses/LICENSE-2.0).
 */

package ai.redouble.examples.artifacts;

import java.time.*;
import java.util.*;

/**
 * The orders this example reads: forty orders of customer C-400, built to be hard to copy by
 * hand. The order numbers are long and differ in a digit or two, the promised dates are a day
 * apart, and the notes carry exact quantities, so a model that writes them out again has many
 * chances to change one character and nothing nearby to tell it so. Every fifth order is
 * delayed, which makes eight to pass on.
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
            // one long number per order, differing from its neighbours in the last digits and one middle group
            order.setOrderNumber(String.format("ORD-4471-%04d-2026-%05d", 8830 + (i % 3), 10471 + i * 7));
            order.setPromisedFor(first.plusDays(i).toString());
            int cartons = 12 + (i * 5) % 9;
            int unitsPerCarton = 24;
            if (i % 5 == 3) {
                int held = 1 + i % 4;
                order.setStatus("DELAYED");
                order.setNote((cartons - held) + " of " + cartons + " cartons delivered; " + held + " cartons ("
                        + held * unitsPerCarton + " units) held at the Secaucus depot");
            }
            else if (i < 30) {
                order.setStatus("DELIVERED");
                order.setNote("all " + cartons + " cartons (" + cartons * unitsPerCarton + " units) delivered");
            }
            else {
                order.setStatus("SHIPPED");
                order.setNote(cartons + " cartons (" + cartons * unitsPerCarton + " units) handed to the carrier");
            }
            orders.add(order);
        }
        return orders;
    }
}
