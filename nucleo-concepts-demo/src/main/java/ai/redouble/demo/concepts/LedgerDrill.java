/*
 * Copyright 2024-present Redouble AI, Inc. Authors
 *
 * Licensed under the Apache-2.0 license (https://www.apache.org/licenses/LICENSE-2.0).
 */

package ai.redouble.demo.concepts;

import ai.redouble.nucleo.harness.*;
import ai.redouble.nucleo.harness.errors.*;
import ai.redouble.nucleo.harness.schema.*;
import ai.redouble.nucleo.tools.*;

import java.util.*;
import java.util.concurrent.*;

/**
 * Submits a whole batch of postings at once and waits for all of them. The doer holds nothing
 * itself; every posting meets admission on its own, takes a ledger connection and a slot of
 * the posting rate together when both are free, and waits holding nothing until they are. No
 * model is involved, so the drill costs nothing and runs with no credential.
 *
 * @author Andrey Santrosyan
 * @since 0.1.6 (2026-11-30)
 */
@ToolName("ledger_drill")
@LLMDescription("Post a batch of ledger entries, all submitted at once")
@Impact(ToolImpact.REVERSIBLE)
public class LedgerDrill extends AbstractDoer<LedgerBatch, LedgerBatch> {
    public LedgerDrill(Identifiable parent) {
        super(parent);
    }

    @Override
    public LedgerBatch execute(JobContext<LedgerBatch> context) throws LLMReadableCheckedException {
        long started = System.nanoTime();
        List<JobHandle<LedgerEntry>> postings = new ArrayList<>();
        for (long number = 1; number <= getInput().getEntries(); number++) {
            PostEntryTool posting = new PostEntryTool(this);
            posting.setInput(new LedgerEntry(number));
            postings.add(submitInStep(posting));
        }
        try {
            for (JobHandle<LedgerEntry> posting : postings) {
                posting.get();
            }
        }
        catch (ExecutionException | InterruptedException e) {
            throw LLMReadableCheckedException.unwrap(e);
        }
        LedgerBatch done = new LedgerBatch();
        done.setEntries(getInput().getEntries());
        done.setPosted((long) postings.size());
        done.setElapsedMs((System.nanoTime() - started) / 1_000_000);
        return done;
    }
}
