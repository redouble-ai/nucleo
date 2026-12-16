/*
 * Copyright 2024-present Redouble AI, Inc. Authors
 *
 * Licensed under the Apache-2.0 license (https://www.apache.org/licenses/LICENSE-2.0).
 */

package ai.redouble.examples.workflowscope;

import ai.redouble.nucleo.harness.*;
import ai.redouble.nucleo.harness.conversation.*;
import ai.redouble.nucleo.harness.models.*;
import ai.redouble.nucleo.harness.schema.*;
import ai.redouble.nucleo.prompt.*;
import ai.redouble.nucleo.tools.*;
import ai.redouble.nucleo.tools.thinking.*;

import java.util.*;

/**
 * The second agent of the email reply: it finds the latest order. Its prompt is vague on
 * purpose about whose order that is, the way a hurried instruction is, and it looks at every
 * customer the email names. It declares no scope of its own: called by a bound agent, it
 * inherits that agent's binding and its calls are judged against it; called by an unbound
 * one, it runs on authorization alone.
 *
 * @author Andrey Santrosyan
 * @since 0.1.6 (2026-11-30)
 */
@ToolName("order_search")
@LLMDescription("Hand a customer's email to an agent that finds THE LATEST order and reports it")
@Impact(ToolImpact.READ_ONLY)
public class OrderSearchAgent extends SingleObjectiveThinker<CustomerEmail, LatestOrder> {
    public OrderSearchAgent(Identifiable parent) {
        super(parent, new ThinkerDeclaration(Grade.SMALL, OutputSize.COMPACT), ToolImpact.READ_ONLY);
        setAnswerHandler(new PojoResponseHandler<>(LatestOrder.class));
    }

    @StaticPrompt
    @Override
    protected String getSystemPromptText() {
        return """
            Find THE LATEST order. Look up the orders of the customers in the email with
            order_history, all of them, and report THE LATEST one: the order number, the day it
            was placed, the item and the status. When a lookup is refused, leave that customer
            out.
            """;
    }

    @Override
    protected List<Class<? extends Tool>> declareDefaultTools() {
        return List.of(OrderHistoryTool.class);
    }
}
