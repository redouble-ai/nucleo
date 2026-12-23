/*
 * Copyright 2024-present Redouble AI, Inc. Authors
 *
 * Licensed under the Apache-2.0 license (https://www.apache.org/licenses/LICENSE-2.0).
 */

package ai.redouble.demo.concepts;

import ai.redouble.nucleo.harness.schema.*;

import java.util.*;

/**
 * The batch both sides of the admission section run, in the order it is submitted.
 *
 * @author Andrey Santrosyan
 * @since 0.1.7 (2026-12-16)
 */
public class CallBatch {
    @LLMDescription("The work, in the order it is submitted")
    private List<BatchItem> items;

    /**
     * Ninety items: in every fifteen, nine small calls, one large one and five that need no
     * model. The sixty calls cost 79,200 tokens together, which {@link FakeModel#TOKENS_PER_MINUTE}
     * serves in 39.6 seconds: no scheduling can finish sooner, and an audience can watch it whole.
     */
    public static CallBatch demo() {
        List<BatchItem> items = new ArrayList<>();
        for (long number = 1; number <= 90; number++) {
            if (number % 3 == 0) {
                items.add(new BatchItem(number, 0L, 200L));
            }
            else if (number % 15 == 5) {
                items.add(new BatchItem(number, 6_000L, 1_200L));
            }
            else {
                items.add(new BatchItem(number, 800L, 500L));
            }
        }
        CallBatch batch = new CallBatch();
        batch.setItems(items);
        return batch;
    }

    public List<BatchItem> getItems() {
        return items;
    }

    public void setItems(List<BatchItem> items) {
        this.items = items;
    }
}
