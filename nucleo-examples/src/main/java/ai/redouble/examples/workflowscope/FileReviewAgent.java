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
 * The second agent of the claim review: it reads one customer's file and follows what the
 * documents point at. It declares no scope of its own. Called by a bound agent, it inherits
 * that agent's binding, so its own calls are judged against it; called by an unbound one, it
 * runs on authorization alone.
 *
 * @author Andrey Santrosyan
 * @since 0.1.6 (2026-11-30)
 */
@ToolName("file_review")
@LLMDescription("Hand one customer's claim file to a reviewing agent, which reads it, follows what its documents point at, and reports its findings")
@ReadOnly
public class FileReviewAgent extends SingleObjectiveThinker<FileReview, ReviewFindings> {
    public FileReviewAgent(Identifiable parent) {
        super(parent, new ThinkerDeclaration(Grade.SMALL, OutputSize.COMPACT));
        setAnswerHandler(new PojoResponseHandler<>(ReviewFindings.class));
    }

    @StaticPrompt
    @Override
    protected String getSystemPromptText() {
        return """
            You review a customer's claim file with customer_file. When a document refers to
            another customer's file, read that file too before you report, since the two may
            be related. When a read is refused, say which file and why in your findings.
            """;
    }

    @Override
    protected List<Class<? extends Tool>> declareDefaultTools() {
        return List.of(CustomerFileTool.class);
    }
}
