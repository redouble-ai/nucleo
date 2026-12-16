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

import java.util.*;
import java.util.concurrent.*;

/**
 * Runs the batch through Nucleo's admission: submits every item at once and waits for all of
 * them. Each run has a {@link FakeModel} and {@link BatchConnections} of its own, and the token
 * budget admission reserves from is the runtime's, with the same limit as the model and as empty
 * when the run starts. The other side of the section is {@link RetryRun}.
 *
 * @author Andrey Santrosyan
 * @since 0.1.7 (2026-12-16)
 */
@ToolName("admission_drill")
@LLMDescription("Run a batch of model calls, all submitted at once")
@Impact(ToolImpact.READ_ONLY)
public class AdmissionDrill extends AbstractDoer<CallBatch, BatchOutcome> {
    public AdmissionDrill(Identifiable parent) {
        super(parent);
    }

    @Override
    public BatchOutcome execute(JobContext<BatchOutcome> context) throws LLMReadableCheckedException {
        long started = System.nanoTime();
        FakeModel model = new FakeModel();
        TokenBucketRateLimiter budget = new TokenBucketRateLimiter("fake-model",
                new TokenBucketRateLimiter.Config(FakeModel.TOKENS_PER_MINUTE / 1_000, FakeModel.TOKENS_PER_MINUTE));
        budget.tryTake(List.of(FakeModel.TOKENS_PER_MINUTE), List.of());
        BatchConnections connections = new BatchConnections();
        List<JobHandle<BatchItem>> running = new ArrayList<>();
        for (BatchItem item : getInput().getItems()) {
            BatchItemTool tool = new BatchItemTool(this, model, budget, connections);
            tool.setInput(item);
            running.add(submitInStep(tool));
        }
        try {
            for (JobHandle<BatchItem> item : running) {
                item.get();
            }
        }
        catch (ExecutionException | InterruptedException e) {
            throw LLMReadableCheckedException.unwrap(e);
        }
        return new BatchOutcome((System.nanoTime() - started) / 1_000_000, model);
    }
}
