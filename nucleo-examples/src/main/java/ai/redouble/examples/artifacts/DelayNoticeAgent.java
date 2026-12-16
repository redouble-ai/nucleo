/*
 * Copyright 2024-present Redouble AI, Inc. Authors
 *
 * Licensed under the Apache-2.0 license (https://www.apache.org/licenses/LICENSE-2.0).
 */

package ai.redouble.examples.artifacts;

import ai.redouble.nucleo.harness.*;
import ai.redouble.nucleo.harness.conversation.*;
import ai.redouble.nucleo.harness.models.*;
import ai.redouble.nucleo.harness.schema.*;
import ai.redouble.nucleo.prompt.*;
import ai.redouble.nucleo.tools.*;
import ai.redouble.nucleo.tools.thinking.*;

import java.util.*;

/**
 * The second agent of the handoff: it writes the customer a delay notice for the orders it is
 * handed. It cannot list orders; it declares one tool of its own, {@link DepotContactTool}, and
 * the runtime adds the ones every thinker has. What it knows of the orders is what the runtime
 * carried to it: the records the calling agent's model named, shown in full after its objective.
 *
 * @author Andrey Santrosyan
 * @since 0.1.6 (2026-11-30)
 */
@ToolName("delay_notice")
@LLMDescription("Hand orders to an agent that writes the customer a delay notice for them; pass the orders by their artifact references")
@Impact(ToolImpact.READ_ONLY)
public class DelayNoticeAgent extends SingleObjectiveThinker<NoticeRequest, DelayNotice> {
    public DelayNoticeAgent(Identifiable parent) {
        super(parent, new ThinkerDeclaration(Grade.SMALL, OutputSize.STANDARD), ToolImpact.READ_ONLY);
        setAnswerHandler(new PojoResponseHandler<>(DelayNotice.class));
    }

    @StaticPrompt
    @Override
    protected String getSystemPromptText() {
        return """
            You write the customer a delay notice for the orders you were handed: each order
            number, the date it was promised for and what is held. Give the depot's contact
            details from depot_contact. Answer with the notice and the references of every
            order you were handed.
            """;
    }

    @Override
    protected List<Class<? extends Tool>> declareDefaultTools() {
        return List.of(DepotContactTool.class);
    }
}
