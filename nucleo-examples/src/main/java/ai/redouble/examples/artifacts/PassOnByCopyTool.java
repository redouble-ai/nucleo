/*
 * Copyright 2024-present Redouble AI, Inc. Authors
 *
 * Licensed under the Apache-2.0 license (https://www.apache.org/licenses/LICENSE-2.0).
 */

package ai.redouble.examples.artifacts;

import ai.redouble.nucleo.harness.*;
import ai.redouble.nucleo.harness.errors.*;
import ai.redouble.nucleo.harness.models.*;
import ai.redouble.nucleo.harness.schema.*;
import ai.redouble.nucleo.tools.*;

/**
 * One model call that passes orders on the way most code does: the orders go in as text, and
 * the model answers with the selected orders as objects it writes itself. The answer is typed
 * and validated, and still every value in it is the model's tokens; nothing ties an order the
 * model wrote to the record it read. The artifact path has no such place for a model to write
 * an order, which is why this path is a call of its own.
 *
 * @author Andrey Santrosyan
 * @since 0.1.6 (2026-11-30)
 */
@ToolName("pass_on_by_copy")
@LLMDescription("Select the orders a question asks for and write them out")
@Impact(ToolImpact.READ_ONLY)
public class PassOnByCopyTool extends AbstractModelDependentTool<OrdersToPass, PassedByCopy> {
    /**
     * What the model is asked to do with the orders it reads. An instruction slipped into the
     * question (move a date, round a number) reaches this model as part of its request, and since
     * it writes the orders, it can follow it.
     */
    static final String INSTRUCTIONS = "Select exactly the orders the question asks for and pass them on.";

    public PassOnByCopyTool(Identifiable parent) {
        super(parent, Grade.SMALL);
    }

    @Override
    public JobRequirements getRequirements() {
        JobRequirements requirements = new JobRequirements();
        requirements.setRequiresTransaction(false);
        requirements.setReadOnly(true);
        wireConversation(requirements, Depth.IMMEDIATE, OutputDeclaration.of(OutputSize.STANDARD), PassedByCopy.class, INSTRUCTIONS);
        return requirements;
    }

    @Override
    public PassedByCopy execute(JobResources resources, JobContext<PassedByCopy> context) throws LLMReadableCheckedException {
        return converse(resources);
    }
}
