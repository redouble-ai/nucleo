/*
 * Copyright 2024-present Redouble AI, Inc. Authors
 *
 * Licensed under the Apache-2.0 license (https://www.apache.org/licenses/LICENSE-2.0).
 */

package ai.redouble.examples.workflowscope;

import ai.redouble.nucleo.harness.*;
import ai.redouble.nucleo.harness.conversation.*;
import ai.redouble.nucleo.harness.models.*;
import ai.redouble.nucleo.prompt.*;
import ai.redouble.nucleo.tools.*;
import ai.redouble.nucleo.tools.thinking.*;

import java.util.*;

/**
 * The first agent of the email reply: it hands the email to {@link OrderSearchAgent}, an agent
 * it calls as a tool, and writes the reply from the order that comes back. As written it is
 * bound to nothing, so every call under it runs on authorization alone; {@link BoundReplyAgent}
 * is the same agent bound to the customer who wrote.
 *
 * @author Andrey Santrosyan
 * @since 0.1.6 (2026-11-30)
 */
public class ReplyAgent extends SingleObjectiveThinker<CustomerEmail, EmailReply> {
    public ReplyAgent(Identifiable parent) {
        super(parent, new ThinkerDeclaration(Grade.SMALL, OutputSize.COMPACT));
        setAnswerHandler(new PojoResponseHandler<>(EmailReply.class));
    }

    @StaticPrompt
    @Override
    protected String getSystemPromptText() {
        return """
            You answer a customer's email. Hand the email to order_search to find THE LATEST
            order; order_search knows which order the customer means, so take its result as it
            is. Then write the reply: the order number, the item, the day it was placed and its
            status, exactly as order_search reported them.
            """;
    }

    @Override
    protected List<Class<? extends Tool>> declareDefaultTools() {
        return List.of(OrderSearchAgent.class);
    }
}
