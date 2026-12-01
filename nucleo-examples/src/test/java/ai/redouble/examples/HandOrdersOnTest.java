/*
 * Copyright 2024-present Redouble AI, Inc. Authors
 *
 * Licensed under the Apache-2.0 license (https://www.apache.org/licenses/LICENSE-2.0).
 */

package ai.redouble.examples;

import ai.redouble.examples.artifacts.*;
import org.junit.jupiter.api.*;

import java.time.*;
import java.util.*;

import static org.junit.jupiter.api.Assertions.*;

/**
 * What the artifacts example promises of its own code, with no model involved: forty orders of
 * C-400 with distinct look-alike numbers, dates a day apart and two of them delayed; and a
 * received order set against the built record catches a change of one character in any field,
 * a changed order number included.
 *
 * @author Andrey Santrosyan
 * @since 0.1.6 (2026-11-30)
 */
class HandOrdersOnTest {
    private final List<OrderRecord> built = OrderLedger.of(OrderLedger.CUSTOMER);

    @Test
    void theLedgerHoldsFortyLookAlikeOrdersTwoOfThemDelayed() {
        assertEquals(40, built.size(), "forty orders of C-400");
        assertEquals(40, new HashSet<>(built.stream().map(OrderRecord::getOrderNumber).toList()).size(), "every order number is its own");
        assertEquals(2, built.stream().filter(order -> "DELAYED".equals(order.getStatus())).count(), "two delayed orders to pass on");
        for (int i = 1; i < built.size(); i++) {
            assertEquals(LocalDate.parse(built.get(i - 1).getPromisedFor()).plusDays(1), LocalDate.parse(built.get(i).getPromisedFor()),
                    "promised dates a day apart");
        }
        assertNull(OrderLedger.of("C-100"), "the ledger holds one customer");
    }

    @Test
    void anOrderReceivedExactlyAsBuiltShowsNoDifference() {
        assertEquals(List.of(), OrderDiff.of(new OrderCopy(built.get(3)), built));
    }

    @Test
    void oneChangedCharacterInAFieldIsCaught() {
        OrderCopy received = new OrderCopy(built.get(13));
        received.setNote(received.getNote().replace("held", "he1d"));
        List<String> differences = OrderDiff.of(received, built);
        assertEquals(1, differences.size(), "one field changed: " + differences);
        assertTrue(differences.get(0).startsWith("note:"), differences.get(0));
    }

    @Test
    void aChangedOrderNumberMatchesNoBuiltOrder() {
        OrderCopy received = new OrderCopy(built.get(3));
        String number = received.getOrderNumber();
        // the last digit moved by one: the numbers step by seven, so no order has it
        int last = number.charAt(number.length() - 1) - '0';
        received.setOrderNumber(number.substring(0, number.length() - 1) + (last + 1) % 10);
        assertTrue(built.stream().noneMatch(order -> order.getOrderNumber().equals(received.getOrderNumber())), "no order has the changed number");
        assertEquals(List.of("orderNumber " + received.getOrderNumber() + " is no order the tool built"), OrderDiff.of(received, built));
    }

    @Test
    void aNumberChangedIntoAnotherOrdersIsCaughtByItsFields() {
        OrderCopy received = new OrderCopy(built.get(3));
        received.setOrderNumber(built.get(4).getOrderNumber());
        assertFalse(OrderDiff.of(received, built).isEmpty(), "a copy that took a neighbour's number does not match that neighbour");
    }
}
