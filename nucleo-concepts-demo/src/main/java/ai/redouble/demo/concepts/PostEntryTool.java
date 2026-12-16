/*
 * Copyright 2024-present Redouble AI, Inc. Authors
 *
 * Licensed under the Apache-2.0 license (https://www.apache.org/licenses/LICENSE-2.0).
 */

package ai.redouble.demo.concepts;

import ai.redouble.nucleo.harness.*;
import ai.redouble.nucleo.harness.admission.*;
import ai.redouble.nucleo.harness.errors.*;
import ai.redouble.nucleo.harness.schema.*;
import ai.redouble.nucleo.tools.*;

/**
 * Posts one entry: it needs a ledger connection and a slot of the posting rate at the same
 * time, declares both, and holds them for {@value #WORK_MS} ms of work. Admission grants the
 * two together or neither, so a job waiting for the rate holds no connection.
 *
 * @author Andrey Santrosyan
 * @since 0.1.6 (2026-11-30)
 */
@ToolName("post_entry")
@LLMDescription("Post one entry to the ledger")
@Impact(ToolImpact.REVERSIBLE)
public class PostEntryTool extends AbstractTool<LedgerEntry, LedgerEntry> {
    /**
     * How long one posting holds what it was granted. The work is a pause, since the drill is
     * about the waiting and not the writing; 700 ms keeps a granted cell lit long enough to be
     * seen, and sets the pool's throughput {@link PostingRate} is measured against.
     */
    static final long WORK_MS = 700;
    private static final LedgerConnections LEDGER = RateLimiterFactory.getInstance().getRateLimiter(LedgerConnections.class);
    private static final PostingRate RATE = RateLimiterFactory.getInstance().getRateLimiter(PostingRate.class);

    public PostEntryTool(Identifiable parent) {
        super(parent);
    }

    // region requirements
    @Override
    public JobRequirements getRequirements() {
        JobRequirements requirements = new JobRequirements();
        requirements.setRequiresTransaction(false);
        requirements.requireRateLimiter(LEDGER, null);
        requirements.requireRateLimiter(RATE, null);
        return requirements;
    }
    // endregion

    @Override
    public LedgerEntry execute(JobResources resources, JobContext<LedgerEntry> context) throws LLMReadableCheckedException {
        try {
            Thread.sleep(WORK_MS);
        }
        catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw LLMReadableCheckedException.unwrap(e);
        }
        return getInput();
    }
}
