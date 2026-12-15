/*
 * Copyright 2024-present Redouble AI, Inc. Authors
 *
 * Licensed under the Apache-2.0 license (https://www.apache.org/licenses/LICENSE-2.0).
 */

package ai.redouble.demo.concepts;

import ai.redouble.nucleo.harness.schema.*;

/**
 * One entry to post to the ledger, numbered within its batch.
 *
 * @author Andrey Santrosyan
 * @since 0.1.6 (2026-11-30)
 */
public class LedgerEntry {
    @LLMDescription("The entry's number within its batch")
    private Long number;

    public LedgerEntry() {
    }

    public LedgerEntry(Long number) {
        this.number = number;
    }

    public Long getNumber() {
        return number;
    }

    public void setNumber(Long number) {
        this.number = number;
    }
}
