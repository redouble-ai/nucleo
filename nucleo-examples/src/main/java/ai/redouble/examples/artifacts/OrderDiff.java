/*
 * Copyright 2024-present Redouble AI, Inc. Authors
 *
 * Licensed under the Apache-2.0 license (https://www.apache.org/licenses/LICENSE-2.0).
 */

package ai.redouble.examples.artifacts;

import java.util.*;

/**
 * An order a receiver got, set field by field against the record the tool built: the receiver's
 * order is matched to the record with its order number, so a changed order number matches no
 * record at all.
 *
 * @author Andrey Santrosyan
 * @since 0.1.6 (2026-11-30)
 */
public final class OrderDiff {
    private OrderDiff() {
    }

    /**
     * What differs between the received order and the record the tool built under its number:
     * one line per changed field, or one line saying no record has that number. Empty when the
     * order arrived exactly as built.
     */
    public static List<String> of(OrderCopy received, List<OrderRecord> built) {
        for (OrderRecord record : built) {
            if (record.getOrderNumber().equals(received.getOrderNumber())) {
                List<String> changed = new ArrayList<>();
                compare("status", record.getStatus(), received.getStatus(), changed);
                compare("promisedFor", record.getPromisedFor(), received.getPromisedFor(), changed);
                compare("note", record.getNote(), received.getNote(), changed);
                return changed;
            }
        }
        return List.of("orderNumber " + received.getOrderNumber() + " is no order the tool built");
    }

    private static void compare(String field, String built, String received, List<String> changed) {
        if (!Objects.equals(built, received)) {
            changed.add(field + ": built \"" + built + "\", received \"" + received + "\"");
        }
    }
}
