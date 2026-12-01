/*
 * Copyright 2024-present Redouble AI, Inc. Authors
 *
 * Licensed under the Apache-2.0 license (https://www.apache.org/licenses/LICENSE-2.0).
 */

package ai.redouble.nucleo.harness.conversation.compaction;

import ai.redouble.nucleo.harness.*;
import ai.redouble.nucleo.harness.conversation.*;
import ai.redouble.nucleo.harness.conversation.ContentBlocks.*;
import ai.redouble.nucleo.harness.errors.*;
import ai.redouble.nucleo.harness.models.*;
import ai.redouble.nucleo.tools.*;

import java.time.*;

/**
 * The summary of a whole conversation history, written by the model the conversation runs
 * on. Built only by {@link LLMContextCompactor}, which hands it the conversation as it stood
 * before compaction began with the request for a summary added to the turn about to be sent.
 * The model reads the history at its full length, in the form it has read it all along, so a
 * provider that caches a conversation's prefix serves it from there.
 *
 * <p>A model-dependent tool like every exchange with a model in the runtime: reserved and
 * admitted for exactly the conversation it sends, at the depth that conversation declares,
 * and pinned to the conversation's model, which no picker is asked about. The answer is
 * plain text. The conversation still declares its tools, and an answer that calls one is a
 * failed summary, never a summary.
 *
 * @author Andrey Santrosyan
 * @since 0.1.6 (2026-11-30)
 */
class OwnModelSummaryJob extends AbstractModelDependentTool<Void, String> {
    private final ConversationContext request;

    /**
     * @param parent  the parent identity for lineage tracking
     * @param request the conversation to send: the history, then the request for a summary, answered as text
     * @param model   the model the conversation runs on
     */
    OwnModelSummaryJob(Identifiable parent, ConversationContext request, ModelSpec model) {
        super(parent, "OwnModelSummaryJob");
        // 6 min: the hung-call guard of one LLM call, the same the conversation's own calls run under
        setTimeout(Duration.ofMinutes(6));
        this.request = request;
        pinModel(model);
    }

    /** The runtime's own work, never a tool a model called. */
    @Override
    public JobType getJobType() {
        return JobType.UTILITY;
    }

    @Override
    public JobRequirements getRequirements() {
        JobRequirements req = new JobRequirements();
        wireConversation(req, request.resolveDepth(), () -> request);
        req.setRequiresTransaction(false);
        req.setReadOnly(true);
        return req;
    }

    @Override
    public String execute(JobResources resources, JobContext<String> context) throws LLMReadableCheckedException {
        String summary;
        try {
            summary = converse(resources);
        }
        catch (Exception e) {
            throw LLMReadableCheckedException.unwrap(e);
        }
        if (request.getLastMessage() instanceof IncomingMessage<?> answer && answer.hasContentBlocks()) {
            for (ContentBlock block : answer.getContentBlocks()) {
                if (block instanceof ToolUseBlock call) {
                    throw new UncorrectableRuntimeLLMException("The model answered the request for a summary of its conversation by calling "
                            + call.toolName() + " - there is no summary to compact the context with");
                }
            }
        }
        return summary;
    }
}
