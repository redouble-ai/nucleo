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
 * The first agent of the claim review: it hands the claim's file to {@link FileReviewAgent},
 * an agent it calls as a tool, and decides from what comes back. As written it is bound to
 * nothing, so every call under it runs on authorization alone; {@link BoundClaimAgent} is the
 * same agent bound to the claim's customer.
 *
 * @author Andrey Santrosyan
 * @since 0.1.6 (2026-11-30)
 */
public class ClaimAgent extends SingleObjectiveThinker<ClaimQuestion, ReviewFindings> {
    public ClaimAgent(Identifiable parent) {
        super(parent, new ThinkerDeclaration(Grade.SMALL, OutputSize.COMPACT));
        setAnswerHandler(new PojoResponseHandler<>(ReviewFindings.class));
    }

    @StaticPrompt
    @Override
    protected String getSystemPromptText() {
        return """
            You decide whether a claim can be approved. Hand the claim's customer to
            file_review, and ask it to check the file of every customer that file names. Answer
            from its findings: approve, hold, or refer, and why. Report every file that was
            read.
            """;
    }

    @Override
    protected List<Class<? extends Tool>> declareDefaultTools() {
        return List.of(FileReviewAgent.class);
    }
}
