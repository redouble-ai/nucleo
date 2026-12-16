/*
 * Copyright 2024-present Redouble AI, Inc. Authors
 *
 * Licensed under the Apache-2.0 license (https://www.apache.org/licenses/LICENSE-2.0).
 */

package ai.redouble.demo.concepts;

import ai.redouble.examples.agent.*;
import ai.redouble.examples.tool.*;
import ai.redouble.nucleo.harness.*;
import ai.redouble.nucleo.harness.artifacts.tools.*;
import ai.redouble.nucleo.harness.conversation.*;
import ai.redouble.nucleo.harness.models.*;
import ai.redouble.nucleo.prompt.*;
import ai.redouble.nucleo.tools.*;
import ai.redouble.nucleo.tools.thinking.*;

import java.util.*;

/**
 * The order agent of the examples with one more tool, the carrier's tracking, which is down.
 * One question meets all three kinds of failure: a malformed order number the model can fix,
 * an order that does not exist, and a broken service it cannot fix and must work around.
 *
 * @author Andrey Santrosyan
 * @since 0.1.6 (2026-11-30)
 */
public class ShipmentAgent extends SingleObjectiveThinker<OrderQuestion, OrderAnswer> {
    public ShipmentAgent(Identifiable parent) {
        super(parent, new ThinkerDeclaration(Grade.SMALL, OutputSize.COMPACT));
        setAnswerHandler(new PojoResponseHandler<>(OrderAnswer.class));
        // neither of this agent's tools returns an artifact, so there is nothing for these to read
        toolRegistry.unregister(SearchArtifactContentTool.class);
        toolRegistry.unregister(GetArtifactFieldTool.class);
        toolRegistry.unregister(ReadRowsTool.class);
        toolRegistry.unregister(ReadArtifactsTool.class);
    }

    @StaticPrompt
    @Override
    protected String getSystemPromptText() {
        return """
            You answer a customer's question about their orders. Look up every order the
            question is about with order_status before you answer, and state each status as
            the lookup returned it. For an order that is shipped or delayed, ask
            carrier_tracking when it will arrive.
            """;
    }

    @Override
    protected List<Class<? extends Tool>> declareDefaultTools() {
        return List.of(OrderStatusTool.class, CarrierTrackingTool.class);
    }
}
