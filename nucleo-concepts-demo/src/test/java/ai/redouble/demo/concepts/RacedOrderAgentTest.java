/*
 * Copyright 2024-present Redouble AI, Inc. Authors
 *
 * Licensed under the Apache-2.0 license (https://www.apache.org/licenses/LICENSE-2.0).
 */

package ai.redouble.demo.concepts;

import ai.redouble.nucleo.harness.*;
import ai.redouble.nucleo.harness.models.*;
import org.junit.jupiter.api.*;

import static org.junit.jupiter.api.Assertions.*;

/**
 * A raced run gives its model one try at every call, and the reference run keeps the usual retries.
 *
 * @author Andrey Santrosyan
 * @since 0.1.7 (2026-12-16)
 */
class RacedOrderAgentTest {
    @Test
    void aRunPinnedToAModelIsNotRetriedAndTheReferenceIs() {
        RacedOrderAgent agent = new RacedOrderAgent(Job.workflow("you", "race"));
        assertEquals(Job.DEFAULT_UPSTREAM_RETRIES, agent.getUpstreamRetries(), "the reference is pinned to no model");
        agent.pinModel(new StandardModelSpec());
        assertEquals(0, agent.getUpstreamRetries(), "a raced run has its model pinned");
    }
}
