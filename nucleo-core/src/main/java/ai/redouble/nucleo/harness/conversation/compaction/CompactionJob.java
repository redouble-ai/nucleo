/*
 * Copyright 2024-present Redouble AI, Inc. Authors
 *
 * Licensed under the Apache-2.0 license (https://www.apache.org/licenses/LICENSE-2.0).
 */

package ai.redouble.nucleo.harness.conversation.compaction;

import ai.redouble.nucleo.harness.*;
import ai.redouble.nucleo.harness.conversation.*;
import ai.redouble.nucleo.harness.errors.*;
import ai.redouble.nucleo.harness.models.*;
import ai.redouble.nucleo.harness.tokens.*;
import ai.redouble.nucleo.tools.*;

import java.time.*;
import java.util.*;

/**
 * One request of a compaction summary as a job: one tool result, one exchange, or what the
 * compactor composed from the whole history, summarized by a model, whole or one part of it
 * ({@link #setPart}). Built only by {@link LLMContextCompactor}, whose tasks it takes.
 * What the summary model reads is the text a model reads ({@link ModelText}), never the
 * placeholder form, and no message it summarizes is cut.
 *
 * <p>A model-dependent tool like every exchange with a model in the runtime: resolved
 * through the picker at the compactor's grade, from an entry as large as the window the
 * compactor declares ({@link #setDeclaredWindow}), or on the entry it is pinned to, reserved
 * and admitted for exactly the conversation it sends, and corrected when the model answers
 * outside the required shape, under the shared {@link ResponseCorrection} budget. Past that
 * budget the summary fails; prose that is not the asked-for object never replaces content.
 *
 * @author Andrey Santrosyan
 * @since 0.1 (2025-11-19)
 */
class CompactionJob extends AbstractModelDependentTool<Void, CompactionResult> {
    private final LLMContextCompactor.CompactionTask task;
    private final List<Message> contextWindow;
    private final List<Message> allMessages;
    private ConversationContext uncompacted;
    private Integer declaredWindow;
    private ModelBinding binding;
    private String readBefore;
    private List<String> pieces;
    private boolean more;

    /**
     * Creates a compaction job.
     *
     * @param parent the parent identity for lineage tracking
     * @param task the compaction task
     * @param contextWindow surrounding messages for context
     * @param allMessages all messages in the conversation (for reference)
     * @param grade the grade the compaction call asks for
     */
    CompactionJob(Identifiable parent,
                  LLMContextCompactor.CompactionTask task,
                  List<Message> contextWindow,
                  List<Message> allMessages,
                  Grade grade) {
        super(parent, "CompactionJob", grade);
        // 6 min: hung-call guard for one LLM call - compacting a large context can run far past the
        // typical few seconds. A ceiling, not expected latency (matches LLMCall).
        setTimeout(Duration.ofMinutes(6));
        this.task = task;
        this.contextWindow = contextWindow;
        this.allMessages = allMessages;
    }

    /**
     * Gives this job the conversation as it stood before the compaction began, from which a
     * tool result's prompt and an exchange's read the reasoning of a turn whose thinking an earlier step dropped
     * ({@link LLMContextCompactor#withReasoning}).
     */
    void setUncompacted(ConversationContext uncompacted) {
        this.uncompacted = uncompacted;
    }

    /**
     * Makes this job one request of a summary read in parts ({@link SummaryPrompt#part}).
     * Set before the job is submitted: its conversation is built once.
     *
     * @param readBefore the summary of the pieces before these, or null for the first part
     * @param pieces     the consecutive pieces of the task's material this request reads
     * @param more       whether pieces remain after these
     */
    void setPart(String readBefore, List<String> pieces, boolean more) {
        this.readBefore = readBefore;
        this.pieces = pieces;
        this.more = more;
    }

    /** The runtime's own work, never a tool a model called. */
    @Override
    public JobType getJobType() {
        return JobType.UTILITY;
    }

    /**
     * Wires the one conversation this job sends at {@link Depth#STANDARD}, built once and
     * given a fresh binding per attempt: the prompt exists at construction, so the wired form
     * prices the exact input under the resolved tokenizer, and the retained conversation lets
     * the client's truncation escalation and the correction turns reach the re-run.
     */
    @Override
    public JobRequirements getRequirements() {
        JobRequirements req = new JobRequirements();
        binding = wireConversation(req, Depth.STANDARD, this::buildConversation);
        if (declaredWindow != null) {
            binding.setContextWindow(declaredWindow);
        }
        req.setRequiresTransaction(false);
        return req;
    }

    /**
     * The context window this summary declares to the picker
     * ({@link ModelBinding#setContextWindow}): the window of the conversation being compacted,
     * since what a summary reads out of that conversation can be as large as the conversation
     * is allowed to grow. Unset, the job declares none and is served by its grade's first
     * entry.
     */
    void setDeclaredWindow(Integer declaredWindow) {
        this.declaredWindow = declaredWindow;
    }

    /**
     * The model this job resolved, by whose window and tokenizer the compactor cuts a summary
     * that did not fit it; null while the seat is unresolved, as it is when the job never
     * reached resolution.
     */
    ModelSpec model() {
        return binding != null && binding.isResolved() ? binding.getModel() : null;
    }

    /**
     * What this job's request takes of the given model's context window: its input by that
     * model's estimate plus the room the call books for its answer, the sum the binding's
     * pricing and the client's pre-flight hold against the window.
     */
    int tokensNeeded(ModelSpec model) {
        ConversationContext request = buildConversation();
        return model.estimate(request).inputTokens() + request.outputReserve(model);
    }

    /** A compaction summary distils an arbitrarily large exchange or tool result into structured prose: the typical structured answer. */
    private ConversationContext buildConversation() {
        ConversationContext built = new ConversationContext();
        built.setGrade(pinnedModel() != null ? pinnedModel().getGrade() : getGrade());
        built.setDepth(Depth.STANDARD);
        built.setOutputDeclaration(OutputDeclaration.of(OutputSize.STANDARD));
        built.addText(buildPrompt());
        built.setResponseHandler(new PojoResponseHandler<>(CompactionResult.class));
        return built;
    }

    @Override
    public CompactionResult execute(JobResources resources, JobContext<CompactionResult> context) throws LLMReadableCheckedException {
        try {
            return converse(resources);
        }
        catch (Exception e) {
            throw LLMReadableCheckedException.unwrap(e);
        }
    }

    /**
     * The prompt this job sends: the whole of {@link #prompt()}, or the part it was made
     * ({@link #setPart}). Package-private so tests can pin the prompt contract without an LLM.
     */
    String buildPrompt() {
        return pieces == null ? prompt().whole() : prompt().part(readBefore, pieces, more);
    }

    /**
     * What this job's task is asked with, the material apart from the instruction: a summary
     * task carries one the compactor composed from the whole conversation; a tool result's or
     * an exchange's is composed here from the task and its surrounding window.
     */
    SummaryPrompt prompt() {
        return switch (task) {
            case LLMContextCompactor.SummaryTask summary -> summary.prompt();
            case LLMContextCompactor.ToolResultTask toolResult -> buildToolResultPrompt(toolResult);
            case LLMContextCompactor.ExchangeTask exchangeTask -> buildExchangePrompt(exchangeTask.exchange());
        };
    }

    /**
     * The surrounding messages, each clipped, so the summary model knows where the exchange
     * sits. They are orientation and no part of what is summarized, so their size is fixed.
     */
    private StringBuilder withContext(LLMContextCompactor.Exchange exchange) {
        StringBuilder prompt = new StringBuilder();
        if (contextWindow.isEmpty()) {
            return prompt;
        }
        Set<Message> own = Collections.newSetFromMap(new IdentityHashMap<>());
        own.addAll(exchange.all());
        prompt.append("Previous conversation context:\n");
        prompt.repeat("-", 50).append("\n");
        for (Message msg : contextWindow) {
            if (!own.contains(msg)) {
                prompt.append("[").append(msg.getRole()).append("]: ").append(truncate(ModelText.render(msg), 300)).append("\n");
            }
        }
        prompt.repeat("-", 50).append("\n\n");
        return prompt;
    }

    /**
     * Builds the prompt for one tool result (LIGHT): the call that asked for it, with the
     * text and the reasoning of its turn and none of the turn's other calls
     * ({@link LLMContextCompactor#callWithReasoning}), and the payload it returned, both
     * material, each whole.
     */
    private SummaryPrompt buildToolResultPrompt(LLMContextCompactor.ToolResultTask task) {
        LLMContextCompactor.Exchange exchange = task.exchange();
        String toolName = exchange.toolName(task.result().toolUseId());
        StringBuilder opening = withContext(exchange);
        opening.append("A tool was called and returned a result.\n\n");
        List<String> material = new ArrayList<>();
        if (exchange.assistant != null) {
            material.add("The call:\n" + LLMContextCompactor.callWithReasoning(exchange.assistant, task.result().toolUseId(), uncompacted) + "\n\n");
        }
        material.add("The result to summarize" + (toolName != null ? " (" + toolName + ")" : "") + ":\n" + "=".repeat(50) + "\n" + task.result().resultJson() + "\n");
        StringBuilder closing = new StringBuilder();
        closing.repeat("=", 50).append("\n\n");
        appendAgeInstructions(closing, exchange);
        closing.append("Instructions:\n");
        closing.append("- Create a concise summary of what this tool found\n");
        closing.append("- ").append(LLMContextCompactor.KEEP_REFERENCES).append("\n");
        closing.append("- Focus on the key findings\n\n");
        closing.append("Return your response as JSON with a 'summary' field containing the compacted tool result.");
        return new SummaryPrompt(opening.toString(), material, closing.toString());
    }

    /**
     * Builds the prompt for one exchange (MODERATE): the assistant's turn with the calls it made,
     * then every turn that answered it, each as the model read it, each one piece of the material.
     */
    private SummaryPrompt buildExchangePrompt(LLMContextCompactor.Exchange exchange) {
        StringBuilder opening = withContext(exchange);
        opening.append("Summarize this conversation exchange.\n\n");
        opening.append("Messages in this exchange:\n");
        opening.repeat("=", 50).append("\n");
        List<String> material = new ArrayList<>();
        for (Message msg : exchange.all()) {
            if (msg instanceof OutgoingMessage<?> outgoing && !exchange.reachedBy(CompactionLevel.MODERATE)) {
                // the opening: only the messages the level reaches are summarized
                if (!CompactionLevel.MODERATE.reaches(outgoing.getCompactFrom())) {
                    continue;
                }
            }
            material.add(LLMContextCompactor.piece(msg, uncompacted));
        }
        StringBuilder closing = new StringBuilder();
        closing.repeat("=", 50).append("\n\n");
        appendAgeInstructions(closing, exchange);
        closing.append("Instructions:\n");
        closing.append("- Create a single coherent summary of this entire exchange\n");
        closing.append("- Keep what the tool calls found and what the assistant concluded from it\n");
        closing.append("- ").append(LLMContextCompactor.KEEP_REFERENCES).append("\n");
        closing.append("- Be concise but preserve key information\n\n");
        closing.append("Return your response as JSON with a 'summary' field containing the exchange summary.");
        return new SummaryPrompt(opening.toString(), material, closing.toString());
    }

    /** Appends the terseness instruction for the exchange's age: the older, the shorter. */
    private void appendAgeInstructions(StringBuilder prompt, LLMContextCompactor.Exchange exchange) {
        double age = exchange.ageWeight;
        if (age < 0.25) {
            prompt.append("This is in the OLDEST 25% of the conversation - be VERY concise (1-2 lines max).\n\n");
        }
        else if (age < 0.5) {
            prompt.append("This is in the older half of the conversation - be concise (2-3 lines).\n\n");
        }
        else if (age < 0.75) {
            prompt.append("This is relatively recent - moderate detail (3-5 lines).\n\n");
        }
        else {
            prompt.append("This is recent - preserve most details.\n\n");
        }
    }

    private String truncate(String text, int maxLength) {
        if (text.length() <= maxLength) {
            return text;
        }
        return text.substring(0, maxLength) + "...";
    }
}
