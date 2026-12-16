/*
 * Copyright 2024-present Redouble AI, Inc. Authors
 *
 * Licensed under the Apache-2.0 license (https://www.apache.org/licenses/LICENSE-2.0).
 */

package ai.redouble.demo.concepts;

import ai.redouble.examples.agent.*;
import ai.redouble.nucleo.harness.*;

/**
 * The order agent as the benchmark section races it: a run on a given model fails on the first
 * call the model's provider cannot serve, so a model that is down ends its row at once and does
 * not hold the table for minutes of retries. The reference run, which is pinned to no model,
 * keeps the usual retries, since without it no row could be judged.
 *
 * @author Andrey Santrosyan
 * @since 0.1.7 (2026-12-16)
 */
public class RacedOrderAgent extends OrderAgent {
    public RacedOrderAgent(Identifiable parent) {
        super(parent);
    }

    @Override
    public int getUpstreamRetries() {
        return pinnedModel() != null ? 0 : super.getUpstreamRetries();
    }
}
