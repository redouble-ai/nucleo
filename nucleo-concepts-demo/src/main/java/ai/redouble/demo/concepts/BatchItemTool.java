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
 * Runs one item of the batch as a job, in a transaction of its own, so it declares a database
 * connection. A call to the model declares the tokens it needs as well, and admission grants the
 * two together or neither: a call starts only when the model has room for it, and until then
 * holds no connection.
 *
 * <p>A real model call never writes this declaration: {@code requireModel} makes it, with the
 * catalog entry's own limits. The model here is a fake one, which no catalog lists, so the tool
 * declares its budget itself.
 *
 * @author Andrey Santrosyan
 * @since 0.1.7 (2026-12-16)
 */
@ToolName("batch_item")
@LLMDescription("Run one item of the batch")
@Impact(ToolImpact.READ_ONLY)
public class BatchItemTool extends AbstractTool<BatchItem, BatchItem> {
    private final FakeModel model;
    private final TokenBucketRateLimiter budget;
    private final BatchConnections connections;

    public BatchItemTool(Identifiable parent, FakeModel model, TokenBucketRateLimiter budget, BatchConnections connections) {
        super(parent);
        this.model = model;
        this.budget = budget;
        this.connections = connections;
    }

    // region requirements
    @Override
    public JobRequirements getRequirements() {
        JobRequirements requirements = new JobRequirements();
        requirements.setRequiresTransaction(false);
        requirements.setReadOnly(true);
        requirements.requireRateLimiter(connections, null);
        if (getInput().getTokens() > 0) {
            requirements.requireRateLimiter(budget, getInput().getTokens().intValue());
        }
        return requirements;
    }
    // endregion

    @Override
    public BatchItem execute(JobResources resources, JobContext<BatchItem> context) throws LLMReadableCheckedException {
        try {
            if (getInput().getTokens() > 0) {
                model.call(getInput());
            }
            else {
                Thread.sleep(getInput().getWorkMs());
            }
        }
        catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw LLMReadableCheckedException.unwrap(e);
        }
        return getInput();
    }
}
