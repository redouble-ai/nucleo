/*
 * Copyright 2024-present Redouble AI, Inc. Authors
 *
 * Licensed under the Apache-2.0 license (https://www.apache.org/licenses/LICENSE-2.0).
 */

package ai.redouble.demo.concepts;

import ai.redouble.nucleo.harness.admission.*;

/**
 * The ledger database's connection pool, as admission sees it: {@value #CAPACITY} connections,
 * each held by one job for its work and given back when the job ends.
 *
 * <p>The number is the demo's, chosen to be seen: the page draws every posting as a cell, and a
 * pool of four against a batch of dozens forms a line in the first second that a room can
 * follow by eye. {@link PostingRate} is set against it so the two limits bind in turn.
 *
 * @author Andrey Santrosyan
 * @since 0.1.6 (2026-11-30)
 */
public class LedgerConnections extends CountingGate {
    /** How many jobs may hold a ledger connection at once. */
    static final int CAPACITY = 4;

    LedgerConnections() {
        super(CAPACITY);
    }

    @Override
    public String limiterName() {
        return "ledger-db";
    }
}
