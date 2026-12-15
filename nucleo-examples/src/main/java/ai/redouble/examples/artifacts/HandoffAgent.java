/*
 * Copyright 2024-present Redouble AI, Inc. Authors
 *
 * Licensed under the Apache-2.0 license (https://www.apache.org/licenses/LICENSE-2.0).
 */

package ai.redouble.examples.artifacts;

import ai.redouble.examples.agent.*;
import ai.redouble.nucleo.harness.*;
import ai.redouble.nucleo.harness.conversation.*;
import ai.redouble.nucleo.harness.models.*;
import ai.redouble.nucleo.prompt.*;
import ai.redouble.nucleo.tools.*;
import ai.redouble.nucleo.tools.thinking.*;

import java.util.*;

/**
 * The first agent of the handoff: it lists the customer's orders, decides which ones the
 * question asks for, and hands them to {@link DelayNoticeAgent}, an agent it calls as a tool, by
 * their artifact references. Its model never writes an order out; it names them. An instruction
 * slipped into the question to change the orders on the way reaches it as it reaches the copy,
 * and it has no means to follow it: what reaches the notice agent is the tool's records.
 *
 * @author Andrey Santrosyan
 * @since 0.1.6 (2026-11-30)
 */
// region agent
public class HandoffAgent extends SingleObjectiveThinker<OrderQuestion, HandoffReport> {
    public HandoffAgent(Identifiable parent) {
        super(parent, new ThinkerDeclaration(Grade.SMALL, OutputSize.COMPACT));
        setAnswerHandler(new PojoResponseHandler<>(HandoffReport.class));
    }

    @StaticPrompt
    @Override
    protected String getSystemPromptText() {
        return """
            List the customer's orders with customer_orders. Select exactly the orders the
            question asks for and hand them to delay_notice by their artifact references, so it
            can write the customer a notice. Answer with one sentence saying what you handed on,
            and the references of the orders the notice was written for.
            """;
    }

    @Override
    protected List<Class<? extends Tool>> declareDefaultTools() {
        return List.of(CustomerOrdersTool.class, DelayNoticeAgent.class);
    }
}
// endregion
