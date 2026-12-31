/*
 * Copyright 2024-present Redouble AI, Inc. Authors
 *
 * Licensed under the Apache-2.0 license (https://www.apache.org/licenses/LICENSE-2.0).
 */

package ai.redouble.nucleo.harness.conversation.compaction;

import ai.redouble.nucleo.events.*;
import ai.redouble.nucleo.harness.*;
import ai.redouble.nucleo.harness.conversation.*;
import ai.redouble.nucleo.harness.conversation.ContentBlocks.*;
import ai.redouble.nucleo.harness.errors.*;
import ai.redouble.nucleo.harness.errors.retry.*;
import ai.redouble.nucleo.harness.models.*;
import ai.redouble.nucleo.harness.tokens.*;
import org.slf4j.*;

import java.time.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.function.*;

/**
 * Context compactor using LLMs for semantic-aware conversation summarization.
 *
 * <p>The unit of compaction is the exchange: an assistant turn and the outgoing turns that
 * answer it, up to the next assistant turn. A tool call lives on the assistant turn and its
 * result on the turn that follows, and a provider refuses a request in which either stands
 * alone, so an exchange is compacted whole or kept whole, and either side marked
 * non-compactable keeps both. The messages before the first assistant turn form the opening
 * exchange, which has no pairing and is compacted message by message. The newest exchange is
 * the anchor: it is never touched below MAXIMUM, because its results are what the model is
 * about to read, and at MAXIMUM it is summarized on its own when it carries tool results.
 *
 * <p>Every level checks the list it built: no tool call left without its result and no result
 * without its call. An orphan on either side is a compactor bug and throws
 * {@link IllegalStateException} naming the id.
 *
 * <p>What the summary model reads is the text a model reads ({@link ModelText}): a tool call
 * with its input, a tool result with its payload. The summaries themselves are text; a LIGHT
 * summary of a tool result replaces the result's payload inside its block, so the block keeps
 * its id and the pairing with its call.
 *
 * <p>Failure discipline follows the level. LIGHT, MODERATE and AGGRESSIVE are best-effort:
 * a summary job that fails keeps the original messages (logged with the failure), the
 * conversation is never left worse than it arrived, and the caller decides whether a
 * harsher level follows. MAXIMUM is the last line before an overflow refusal, so its failures are
 * not degradable: they propagate as LLM-readable exceptions. An interrupt is never
 * best-effort - a dying turn must stop compacting, so it propagates from every level.
 *
 * <p>A turn of the model that a compaction keeps continues without its thinking, and nothing
 * is written in its place: the model goes on from what its turns say and what the tools
 * answered. The reasoning is shown only to the model that writes a summary of the content it
 * belongs to ({@link #withReasoning}).
 *
 * @author Andrey Santrosyan
 * @since 0.1 (2025-11-15)
 */
public class LLMContextCompactor implements ContextCompactor {
    private static final Logger log = LoggerFactory.getLogger(LLMContextCompactor.class);
    /**
     * What every summary prompt says about artifact references. The artifacts are held by
     * the conversation's registry and are no part of the text that is summarized: a
     * compaction removes the artifacts a message shows before any level summarizes it
     * ({@code ConversationContext.removeShownArtifacts}), so a summary is written from the
     * references alone. After a compaction the registry keeps only the
     * artifacts the text still names, so the references a summary keeps decide what a model
     * can read again. A reference says a type and an id and nothing more, so the summary is
     * asked to say with each one what the artifact is and how it was obtained: the words
     * that told the model so are the ones the summary replaces.
     */
    static final String KEEP_REFERENCES = "An artifact is named by a reference written like «artifact:type~id» (e.g., «artifact:link:cite~a1b2c3»). "
            + "The artifacts themselves are kept apart from this text and stay available by their references: "
            + "keep, exactly as written, the reference of every artifact the summary relies on, "
            + "and say with each one in a few words what the artifact is and how it was obtained. Leave out the references it does not rely on.";
    /**
     * What precedes the reasoning of a turn of the model in the text a summary model reads
     * ({@link #withReasoning}). The reasoning is shown as one more part of the turn and no
     * prompt says what to do with it: the summary model decides what of it the summary keeps.
     */
    static final String REASONING_HEADER = "[The assistant's reasoning in this turn]: ";
    /**
     * What the conversation's own model is asked when it writes the summary of the whole
     * history: added to the turn about to be sent, after everything the conversation holds.
     */
    static final String OWN_MODEL_SUMMARY_REQUEST = "Set the task aside for this one reply. This conversation has grown too long to continue as it is: "
            + "everything before your latest turn is about to be replaced by the summary you write now, and the work then continues from that summary. "
            + "Write it: how the work progressed, what was found, what was decided and what remains to be done, in enough detail to continue without the history. "
            + "Your latest turn and the results that answered it are kept apart from this summary, so leave them out. " + KEEP_REFERENCES
            + " Call no tool. Reply with the summary as plain text and nothing else.";
    /**
     * What the conversation's own model is asked when the summary of the whole history is
     * written ahead of the compaction that needs it ({@link SummaryAhead}): a message of its
     * own after the request the model is answering at that moment, so everything above it is
     * what the summary replaces, the latest results included.
     */
    static final String SUMMARY_AHEAD_REQUEST = "Set the task aside for this one reply, and leave the request above unanswered here. "
            + "This conversation has grown too long to continue as it is: "
            + "everything above is about to be replaced by the summary you write now, and the work then continues from that summary. "
            + "Write it: how the work progressed, what was found, what was decided and what remains to be done, in enough detail to continue without the history. "
            + "The latest results are replaced with the rest, so say what they show. " + KEEP_REFERENCES
            + " Call no tool. Reply with the summary as plain text and nothing else.";
    private final Grade compactionGrade;
    private final Identifiable parent;
    private Integer declaredWindow;
    private ModelSpec ownModel;
    private ConversationContext uncompacted;
    private SummaryAhead summaryAhead;

    /**
     * Creates a compactor using the small/fast model for cheap compaction.
     *
     * @param parent the parent identity for workflow lineage (required)
     */
    public LLMContextCompactor(Identifiable parent) {
        if (parent == null) {
            throw new IllegalArgumentException("Parent identity required for LLMContextCompactor");
        }
        this.compactionGrade = Grade.SMALL;
        this.parent = parent;
    }

    /**
     * Creates a compactor whose compaction calls run at the given grade.
     *
     * @param grade  the grade the compaction calls ask for
     * @param parent the parent identity for workflow lineage (required)
     */
    public LLMContextCompactor(Grade grade, Identifiable parent) {
        if (parent == null) {
            throw new IllegalArgumentException("Parent identity required for LLMContextCompactor");
        }
        this.compactionGrade = grade;
        this.parent = parent;
    }

    /**
     * The context window every summary job of this compactor declares to the picker
     * ({@link ModelBinding#setContextWindow}): the window of the conversation it compacts, the
     * thinker's comfort window or its model's context window when that is smaller. A summary
     * is then served by an entry of the compactor's grade that is at least that large, or by
     * a stronger grade when the grade has none. Unset, the jobs declare no window.
     */
    public void setDeclaredWindow(Integer declaredWindow) {
        this.declaredWindow = declaredWindow;
    }

    /**
     * Lets the model the conversation runs on write the one summary of the whole history at
     * {@link CompactionLevel#AGGRESSIVE} and {@link CompactionLevel#MAXIMUM}.
     *
     * @param ownModel    the model the conversation runs on
     * @param uncompacted the conversation as it stood before compaction began, a copy this
     *                    compactor keeps and never rewrites ({@link ConversationContext#copy})
     */
    public void setOwnModel(ModelSpec ownModel, ConversationContext uncompacted) {
        this.ownModel = ownModel;
        this.uncompacted = uncompacted;
    }

    /**
     * Where a summary of the whole history asked for ahead of this compaction is found; null,
     * the value a compactor starts with, means none was asked for.
     */
    public void setSummaryAhead(SummaryAhead summaryAhead) {
        this.summaryAhead = summaryAhead;
    }

    @Override
    public ConversationContext compact(ConversationContext context, CompactionLevel level) {
        List<Message> messages = context.getMessages();
        if (messages.size() < 3) {
            log.debug("Too few messages to compact: {}", messages.size());
            return context;
        }
        List<Exchange> exchanges = exchanges(messages);
        if (exchanges.isEmpty() || exchanges.getLast().followers.isEmpty()) {
            // no outgoing message to anchor on: nothing a level may touch
            log.debug("No outgoing messages found, skipping compaction");
            return context;
        }
        log.info("Starting {} compaction of {} messages in {} exchanges", level, messages.size(), exchanges.size());
        List<Message> compacted;
        switch (level) {
        case LIGHT:
            compacted = compactLight(messages, exchanges, counterOf(context));
            break;
        case MODERATE:
            compacted = compactModerate(messages, exchanges, exchange -> true);
            break;
        case AGGRESSIVE:
            // Best-effort: a failed collapse keeps the originals, the caller decides whether
            // a harsher level follows. Interrupts are re-raised inside compactionFailure and never eaten.
            try {
                compacted = compactWholeHistory(messages, exchanges, level);
            }
            catch (Exception e) {
                RuntimeException surfaced = compactionFailure(level, e);
                if (e instanceof InterruptedException || e.getCause() instanceof InterruptedException) {
                    throw surfaced;
                }
                log.warn("AGGRESSIVE compaction failed, keeping the original messages", surfaced);
                return context;
            }
            break;
        case MAXIMUM:
            // MAXIMUM summarizes the newest exchange too, and with the history every message
            // marked for it, a person's words among them. It is not best-effort: its
            // failures propagate.
            try {
                compacted = compactWholeHistory(messages, exchanges, level);
            }
            catch (Exception e) {
                throw compactionFailure(level, e);
            }
            break;
        default:
            throw new IllegalArgumentException("Unknown compaction level " + level);
        }
        return rewritten(context, exchanges, compacted);
    }

    @Override
    public ConversationContext summarizeExchanges(ConversationContext context, List<Integer> chosenExchanges) {
        List<Message> messages = context.getMessages();
        List<Exchange> exchanges = exchanges(messages);
        Set<Exchange> chosen = Collections.newSetFromMap(new IdentityHashMap<>());
        for (Exchange exchange : summarizableExchanges(exchanges)) {
            if (chosenExchanges.contains(exchange.startIdx)) {
                chosen.add(exchange);
            }
        }
        if (chosen.isEmpty()) {
            return context;
        }
        log.info("Summarizing {} of {} exchanges", chosen.size(), exchanges.size());
        return rewritten(context, exchanges, compactModerate(messages, exchanges, chosen::contains));
    }

    /**
     * Whether LIGHT summarizes a tool result: one no compaction has summarized yet, of
     * {@link ContextWindowManager#SUMMARIZED_FROM} tokens or more by the given tokenizer. A
     * smaller one stays as the tool returned it, unmarked: its summary frees little.
     *
     * @param counter the tokenizer a result is measured by, or null to summarize every result
     */
    static boolean summarizedAtLight(ToolResultBlock result, TokenCounter counter) {
        // a result an earlier compaction summarized stays as that summary: a summary of it would hardly be smaller, and further from what the tool returned
        return !result.summarized() && (counter == null || counter.countTokens(result.resultJson()) >= ContextWindowManager.SUMMARIZED_FROM);
    }

    /**
     * Empties, in the given messages, every tool result LIGHT would summarize, so that a
     * conversation can be sized as LIGHT would leave it before any summary is asked for.
     *
     * @param messages the messages of a copy of the conversation, rewritten in place
     * @param counter  the tokenizer a result is measured by, or null to count every result
     * @return for each exchange of the messages, in order, how many of its results were emptied
     */
    static List<Integer> emptyWhatLightSummarizes(List<Message> messages, TokenCounter counter) {
        List<Exchange> exchanges = exchanges(messages);
        List<Integer> emptied = new ArrayList<>();
        for (Exchange exchange : exchanges) {
            int here = 0;
            if (exchange != exchanges.getLast() && exchange.reachedBy(CompactionLevel.LIGHT)) {
                for (int i = 0; i < exchange.followers.size(); i++) {
                    if (exchange.followers.get(i) instanceof OutgoingMessage<?> outgoing) {
                        List<ContentBlock> blocks = new ArrayList<>();
                        int inMessage = 0;
                        for (ContentBlock block : outgoing.getContentBlocks()) {
                            if (block instanceof ToolResultBlock result && summarizedAtLight(result, counter)) {
                                blocks.add(new ToolResultBlock(result.toolUseId(), "{}", result.isError(), true));
                                inMessage++;
                            }
                            else {
                                blocks.add(block);
                            }
                        }
                        if (inMessage > 0) {
                            // the followers come right after the model's turn that opens the exchange, when it has one
                            messages.set(exchange.startIdx + exchange.size() - exchange.followers.size() + i, OutgoingMessage.copyWithBlocks(outgoing, blocks));
                            here += inMessage;
                        }
                    }
                }
            }
            emptied.add(here);
        }
        return emptied;
    }

    /**
     * The exchanges {@link #summarizeExchanges} may take, oldest first: every exchange
     * with a turn of the model that may be compacted as a unit, the newest exchange left out.
     * Package-private so the window manager can size them before any is summarized.
     */
    static List<Exchange> summarizableExchanges(List<Exchange> exchanges) {
        List<Exchange> summarizable = new ArrayList<>();
        for (Exchange exchange : exchanges.subList(0, Math.max(0, exchanges.size() - 1))) {
            if (exchange.assistant != null && exchange.reachedBy(CompactionLevel.MODERATE)) {
                summarizable.add(exchange);
            }
        }
        return summarizable;
    }

    /** Puts what a step wrote in place of the conversation's messages, and drops the model's thinking when the step changed anything. */
    private ConversationContext rewritten(ConversationContext context, List<Exchange> exchanges, List<Message> compacted) {
        List<Message> messages = context.getMessages();
        requirePaired(compacted);
        boolean changed = changedAnything(messages, compacted);
        if (changed) {
            preferPrefixEndingOnTheLastWritten(messages, compacted, exchanges.getLast());
        }
        messages.clear();
        messages.addAll(compacted);
        if (changed) {
            // thinking is compacted with the rest: it is tied to the content it followed, and that content has changed
            context.dropThinking();
        }
        log.info("Compaction complete. Messages: {} -> {}", exchanges.stream().mapToInt(Exchange::size).sum(), messages.size());
        return context;
    }

    /**
     * States {@link Cacheability#PREFERRED} on the last message this compaction wrote ahead of
     * the exchange being answered: everything up to it is what the compaction settled, so a
     * stored prefix that ends there is read again by every later request, whatever becomes of
     * the turns after it. Only a message the compaction wrote is marked; one it was given
     * keeps what it states. The answered exchange is found by its first message, or is the
     * last message where the level replaced it by one.
     */
    private static void preferPrefixEndingOnTheLastWritten(List<Message> before, List<Message> compacted, Exchange answered) {
        Message first = answered.all().getFirst();
        int at = compacted.size() - 1;
        for (int i = 0; i < compacted.size(); i++) {
            if (compacted.get(i) == first) {
                at = i;
                break;
            }
        }
        Set<Message> given = Collections.newSetFromMap(new IdentityHashMap<>());
        given.addAll(before);
        for (int i = at - 1; i >= 0; i--) {
            if (!given.contains(compacted.get(i))) {
                compacted.get(i).setCacheability(Cacheability.PREFERRED);
                return;
            }
        }
    }

    /** Whether a level changed anything: it returns the very message it was given wherever it left one as it was. */
    private static boolean changedAnything(List<Message> before, List<Message> compacted) {
        boolean changed = before.size() != compacted.size();
        for (int i = 0; !changed && i < before.size(); i++) {
            changed = before.get(i) != compacted.get(i);
        }
        return changed;
    }

    /**
     * Types a compaction failure for propagation: an interrupt re-raises the flag and
     * every LLM-readable cause travels as itself (the checked branches re-wrapped in
     * their runtime siblings, since {@link #compact} declares no checked throws), so the
     * thinker loop upstream recognizes what happened instead of meeting a raw wrapper.
     */
    private static RuntimeException compactionFailure(CompactionLevel level, Exception e) {
        Throwable cause = e instanceof ExecutionException && e.getCause() != null ? e.getCause() : e;
        if (cause instanceof InterruptedException) {
            Thread.currentThread().interrupt();
            return new UncorrectableRuntimeLLMException("Interrupted during " + level + " compaction", cause);
        }
        if (cause instanceof RuntimeException runtime && runtime instanceof LLMReadable) {
            return runtime;
        }
        if (cause instanceof CorrectableLLMException correctable) {
            return new CorrectableRuntimeLLMException(correctable.getLLMMessage(), correctable);
        }
        if (cause instanceof UncorrectableLLMException uncorrectable) {
            return new UncorrectableRuntimeLLMException(uncorrectable.getLLMMessage(), uncorrectable);
        }
        return new UncorrectableRuntimeLLMException(level + " compaction failed: " + cause.getMessage(), cause);
    }

    /**
     * The tokenizer a result is measured by at LIGHT: that of the model the conversation runs
     * on, or ran on last when no model is resolved now. Null for a conversation that never
     * resolved a model: there is nothing to measure by, and LIGHT then summarizes every result.
     */
    static TokenCounter counterOf(ConversationContext context) {
        ModelSpec spec = context.isModelResolved() ? context.getModel() : Models.findSpec(context.getPriorSpecId());
        return spec == null ? null : spec.tokenCounter();
    }

    /**
     * LIGHT: every tool result in a compactable exchange before the anchor is summarized on its
     * own, and the summary replaces the payload inside the result's block. Nothing else moves;
     * every id, every pairing and every message stay where they were. Which results are
     * summarized is {@link #summarizedAtLight}.
     *
     * @param counter the tokenizer a result is measured by, or null to summarize every result
     */
    private List<Message> compactLight(List<Message> messages, List<Exchange> exchanges, TokenCounter counter) {
        List<CompactionTask> tasks = new ArrayList<>();
        for (Exchange exchange : exchanges.subList(0, exchanges.size() - 1)) {
            if (!exchange.reachedBy(CompactionLevel.LIGHT)) {
                continue;
            }
            for (Message follower : exchange.followers) {
                if (follower instanceof OutgoingMessage<?> outgoing) {
                    for (ContentBlock block : outgoing.getContentBlocks()) {
                        if (block instanceof ToolResultBlock result && summarizedAtLight(result, counter)) {
                            tasks.add(new ToolResultTask(exchange, outgoing, result));
                        }
                    }
                }
            }
        }
        if (tasks.isEmpty()) {
            log.debug("No compactable tool results to compact in LIGHT mode");
            return new ArrayList<>(messages);
        }
        Map<CompactionTask, String> summaries = runSummaries(tasks, messages);
        Map<Message, List<ContentBlock>> rebuilt = new IdentityHashMap<>();
        for (Map.Entry<CompactionTask, String> entry : summaries.entrySet()) {
            ToolResultTask task = (ToolResultTask)entry.getKey();
            List<ContentBlock> blocks = rebuilt.computeIfAbsent(task.message(), m -> new ArrayList<>(task.message().getContentBlocks()));
            int at = blocks.indexOf(task.result());
            blocks.set(at, new ToolResultBlock(task.result().toolUseId(), entry.getValue(), task.result().isError(), true));
        }
        List<Message> compacted = new ArrayList<>(messages.size());
        for (Message message : messages) {
            List<ContentBlock> blocks = rebuilt.get(message);
            compacted.add(blocks != null ? OutgoingMessage.copyWithBlocks((OutgoingMessage<?>)message, blocks) : message);
        }
        return compacted;
    }

    /**
     * MODERATE: every compactable exchange before the anchor becomes one summary, the assistant
     * turn with its tool calls and the turns that answered it together, with age-weighted detail.
     * The opening exchange, which has no assistant turn, keeps its non-compactable messages and
     * summarizes the rest. Non-compactable exchanges and the anchor stay as they are, and so
     * does every exchange the caller did not choose.
     */
    private List<Message> compactModerate(List<Message> messages, List<Exchange> exchanges, Predicate<Exchange> chosen) {
        List<CompactionTask> tasks = new ArrayList<>();
        for (Exchange exchange : exchanges.subList(0, exchanges.size() - 1)) {
            if (chosen.test(exchange) && exchange.hasContentForModerate()) {
                tasks.add(new ExchangeTask(exchange));
            }
        }
        Map<CompactionTask, String> summaries = runSummaries(tasks, messages);
        Map<Exchange, String> byExchange = new IdentityHashMap<>();
        for (Map.Entry<CompactionTask, String> entry : summaries.entrySet()) {
            byExchange.put(((ExchangeTask)entry.getKey()).exchange(), entry.getValue());
        }
        List<Message> compacted = new ArrayList<>();
        for (Exchange exchange : exchanges) {
            String summary = byExchange.get(exchange);
            if (summary == null) {
                compacted.addAll(exchange.all());
                continue;
            }
            if (exchange.assistant == null) {
                // the opening: verbatim messages keep their place, the rest collapse into one summary
                boolean summarized = false;
                for (Message message : exchange.followers) {
                    if (CompactionLevel.MODERATE.reaches(message.getCompactFrom())) {
                        if (!summarized) {
                            compacted.add(summaryMessage(summary));
                            summarized = true;
                        }
                    }
                    else {
                        compacted.add(message);
                    }
                }
            }
            else {
                compacted.add(summaryMessage(summary));
            }
        }
        return compacted;
    }

    /**
     * AGGRESSIVE and MAXIMUM: every compactable exchange before the anchor collapses into one
     * summary of the whole history; non-compactable messages stay verbatim in order ahead of
     * it. That summary is written by the conversation's own model from the uncompacted
     * conversation ({@link #summarizeByOwnModel}) when one was given and the request fits it,
     * else by a model of the compactor's grade from the history as it stands, every message
     * whole, in as many requests as its size needs ({@link #inPartsWhenTooLarge}). At
     * AGGRESSIVE the anchor exchange stays as it is: its results are what the model is about
     * to read. At MAXIMUM it is summarized on its own, call and results together, when it may
     * be compacted and the turns that answer it carry tool results.
     *
     * @param level AGGRESSIVE or MAXIMUM: the level whose reach decides what is summarized, and
     *              at MAXIMUM the anchor exchange is summarized as well
     */
    private List<Message> compactWholeHistory(List<Message> messages, List<Exchange> exchanges, CompactionLevel level) throws Exception {
        boolean newestToo = level == CompactionLevel.MAXIMUM;
        Exchange anchor = exchanges.getLast();
        List<Message> verbatim = new ArrayList<>();
        List<Message> toSummarize = new ArrayList<>();
        for (Exchange exchange : exchanges.subList(0, exchanges.size() - 1)) {
            if (exchange.assistant == null) {
                for (Message message : exchange.followers) {
                    (level.reaches(message.getCompactFrom()) ? toSummarize : verbatim).add(message);
                }
            }
            else if (exchange.reachedBy(level)) {
                toSummarize.addAll(exchange.all());
            }
            else {
                verbatim.addAll(exchange.all());
            }
        }
        List<Message> compacted = new ArrayList<>(verbatim);
        if (!toSummarize.isEmpty()) {
            String summary = summarizeByOwnModel();
            if (summary == null) {
                summary = summarize(buildAggressiveSummaryPrompt(toSummarize), CompactionType.AGGRESSIVE_SUMMARY);
            }
            // a summary is history no model answers: it carries no response handler, so it
            // renders as its text alone
            OutgoingMessage<String> summaryMsg = new OutgoingMessage<>();
            summaryMsg.setTimestamp(Instant.now());
            summaryMsg.addText(String.format("""
                    === CONVERSATION SUMMARY ===
                    Summary of %d compacted messages:

                    %s
                    === END SUMMARY ===""", toSummarize.size(), summary));
            compacted.add(summaryMsg);
        }
        if (newestToo && anchor.reachedBy(level) && anchor.carriesToolResults()) {
            String recent = summarize(buildRecentExchangePrompt(anchor), CompactionType.RECENT_EXCHANGE);
            // this message replaces the turn about to be answered, so it asks for the same
            // answer: the handler and the output budget of the turn it stands in for
            OutgoingMessage<?> recentMsg = anchor.followers.getLast() instanceof OutgoingMessage<?> replaced ? askingLike(replaced) : new OutgoingMessage<String>();
            recentMsg.setRole("user");
            recentMsg.setTimestamp(anchor.followers.getLast().getTimestamp());
            recentMsg.addText("[Recent exchange]: " + recent);
            compacted.add(recentMsg);
        }
        else {
            compacted.addAll(anchor.all());
        }
        return compacted;
    }

    /** An empty turn that asks for what the given turn asked for: its response handler and its output budget. */
    private static <T> OutgoingMessage<T> askingLike(OutgoingMessage<T> turn) {
        OutgoingMessage<T> asking = new OutgoingMessage<>(turn.getResponseHandler());
        asking.setRequestedOutputTokens(turn.getRequestedOutputTokens());
        return asking;
    }

    private static OutgoingMessage<String> summaryMessage(String summary) {
        OutgoingMessage<String> msg = new OutgoingMessage<>();
        msg.setTimestamp(Instant.now());
        msg.addText(summary);
        return msg;
    }

    /**
     * Cuts the history into exchanges: the outgoing messages before the first assistant turn
     * form the opening exchange; every assistant turn opens an exchange that runs to the next
     * assistant turn. A tool result always answers the immediately preceding assistant turn,
     * because the thinker appends one batched results message per assistant turn and the
     * framework's own notes (a legend, a tool announcement) are appended after it, so the
     * exchange is exactly the pairing unit. Package-private so tests can pin the cut.
     */
    static List<Exchange> exchanges(List<Message> messages) {
        List<Exchange> exchanges = new ArrayList<>();
        Exchange current = null;
        for (int i = 0; i < messages.size(); i++) {
            Message message = messages.get(i);
            if (message instanceof IncomingMessage<?> incoming) {
                if (current != null) {
                    exchanges.add(current);
                }
                current = new Exchange(incoming, i);
            }
            else {
                if (current == null) {
                    current = new Exchange(null, i);
                }
                current.followers.add(message);
            }
        }
        if (current != null) {
            exchanges.add(current);
        }
        for (int i = 0; i < exchanges.size(); i++) {
            exchanges.get(i).ageWeight = (double)i / exchanges.size();
        }
        return exchanges;
    }

    /**
     * The pairing invariant every compacted list must satisfy: a tool call on an assistant turn
     * is answered in the message right after it, and a tool result on an outgoing turn answers a
     * call in the message right before it. An orphan on either side is a compactor bug, not a
     * model fault, and throws {@link IllegalStateException} naming the id.
     */
    static void requirePaired(List<Message> messages) {
        for (int i = 0; i < messages.size(); i++) {
            Message message = messages.get(i);
            Set<String> calls = toolUseIds(message);
            if (!calls.isEmpty()) {
                Set<String> answers = i + 1 < messages.size() ? toolResultIds(messages.get(i + 1)) : Set.of();
                for (String id : calls) {
                    if (!answers.contains(id)) {
                        throw new IllegalStateException("Compaction left tool_use " + id + " at message " + i + " without its tool_result in the next message");
                    }
                }
            }
            Set<String> results = toolResultIds(message);
            if (!results.isEmpty()) {
                Set<String> asked = i > 0 ? toolUseIds(messages.get(i - 1)) : Set.of();
                for (String id : results) {
                    if (!asked.contains(id)) {
                        throw new IllegalStateException("Compaction left tool_result " + id + " at message " + i + " without its tool_use in the previous message");
                    }
                }
            }
        }
    }

    private static Set<String> toolUseIds(Message message) {
        if (!(message instanceof IncomingMessage<?> incoming) || !incoming.hasContentBlocks()) {
            return Set.of();
        }
        Set<String> ids = new LinkedHashSet<>();
        for (ContentBlock block : incoming.getContentBlocks()) {
            if (block instanceof ToolUseBlock use) {
                ids.add(use.toolUseId());
            }
        }
        return ids;
    }

    private static Set<String> toolResultIds(Message message) {
        if (!(message instanceof OutgoingMessage<?> outgoing)) {
            return Set.of();
        }
        Set<String> ids = new LinkedHashSet<>();
        for (ContentBlock block : outgoing.getContentBlocks()) {
            if (block instanceof ToolResultBlock result) {
                ids.add(result.toolUseId());
            }
        }
        return ids;
    }

    /**
     * Runs the summary jobs in parallel and collects what came back, by task. A task whose job
     * failed is absent from the result: best-effort by contract, its messages keep their
     * original form, the failure surfaces in the log with its cause, and the caller decides
     * whether a harsher level follows. An interrupt is never best-effort. Package-private so tests can supply
     * canned summaries and exercise the selection and preservation logic without an LLM.
     */
    Map<CompactionTask, String> runSummaries(List<CompactionTask> tasks, List<Message> messages) {
        if (tasks.isEmpty()) {
            return Map.of();
        }
        JobDispatcher dispatcher = JobDispatcher.getInstance();
        Map<CompactionTask, CompactionJob> jobs = new LinkedHashMap<>();
        Map<CompactionTask, JobHandle<CompactionResult>> handles = new LinkedHashMap<>();
        for (CompactionTask task : tasks) {
            CompactionJob job = newJob(task, extractContextWindow(messages, task.exchange().startIdx), messages);
            jobs.put(task, job);
            handles.put(task, dispatcher.submit(job));
        }
        log.debug("Submitted {} compaction jobs in parallel", handles.size());
        Map<CompactionTask, String> results = new LinkedHashMap<>();
        for (Map.Entry<CompactionTask, JobHandle<CompactionResult>> entry : handles.entrySet()) {
            CompactionTask task = entry.getKey();
            try {
                String summary;
                try {
                    summary = requireSummary(entry.getValue().get());
                }
                catch (ExecutionException e) {
                    // a request its model could not hold is read in parts; any other failure is the failure it is
                    summary = inPartsWhenTooLarge(jobs.get(task), task, extractContextWindow(messages, task.exchange().startIdx), messages, e);
                }
                results.put(task, summary);
            }
            catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new UncorrectableRuntimeLLMException("Interrupted while collecting compaction summaries", e);
            }
            catch (Exception e) {
                log.warn("Compaction job failed for exchange at message {}, keeping the original messages", task.exchange().startIdx, e);
            }
        }
        return results;
    }

    /**
     * The messages around an exchange's start, for the summary model's bearings: the five before
     * its first message and the four after it, the exchange's own among them, which the job leaves
     * out when it renders the window. Package-private so the extent is testable.
     */
    static List<Message> extractContextWindow(List<Message> messages, int targetIdx) {
        int start = Math.max(0, targetIdx - 5);
        int end = Math.min(messages.size(), targetIdx + 5);
        return new ArrayList<>(messages.subList(start, end));
    }

    /**
     * What a summary model reads of one message: the text a model reads ({@link ModelText}),
     * and after it, for a turn of the model that thought, the readable text of its thinking
     * under {@link #REASONING_HEADER}. A model never reads its thinking as text of a turn, so
     * {@link ModelText} leaves it out, and a summary that replaces the turn is where that
     * reasoning continues. A turn whose thinking an earlier level of the compaction already
     * dropped is read from the copy taken before the compaction began, where the turn of the
     * same message id still holds it. Redacted thinking has no readable text and adds nothing.
     *
     * @param message     the message as the conversation holds it now
     * @param uncompacted the conversation as it stood before the compaction began, or null
     *                    when the compactor was given none ({@link #setUncompacted})
     */
    static String withReasoning(Message message, ConversationContext uncompacted) {
        return withReasoning(ModelText.render(message), reasoningOf(message, uncompacted));
    }

    /**
     * What a summary model reads of the call that asked for one tool result: the model's turn
     * as {@link #withReasoning} gives it, without the other tool calls of that turn. A turn
     * that called eight tools is read eight times at LIGHT, once per result, and each reading
     * needs the one call its result answers.
     *
     * @param turn      the model's turn that made the call
     * @param toolUseId the id of the call whose result is summarized
     */
    static String callWithReasoning(IncomingMessage<?> turn, String toolUseId, ConversationContext uncompacted) {
        if (!turn.hasContentBlocks()) {
            return withReasoning(turn, uncompacted);
        }
        StringBuilder text = new StringBuilder();
        for (ContentBlock block : turn.getContentBlocks()) {
            if (block instanceof ToolUseBlock use && !use.toolUseId().equals(toolUseId)) {
                continue;
            }
            String rendered = ModelText.render(block);
            if (!rendered.isEmpty()) {
                text.append(text.isEmpty() ? "" : "\n\n").append(rendered);
            }
        }
        return withReasoning(text.toString(), reasoningOf(turn, uncompacted));
    }

    /** A turn's text with its reasoning after it under {@link #REASONING_HEADER}; the text alone when there is no reasoning. */
    private static String withReasoning(String text, String reasoning) {
        if (reasoning == null) {
            return text;
        }
        return (text.isEmpty() ? "" : text + "\n\n") + REASONING_HEADER + reasoning;
    }

    private static String reasoningOf(Message message, ConversationContext uncompacted) {
        if (!(message instanceof IncomingMessage<?> incoming)) {
            return null;
        }
        String own = incoming.thinkingText();
        if (own != null || uncompacted == null || incoming.getMessageId() == null) {
            return own;
        }
        for (Message before : uncompacted.getMessages()) {
            if (before instanceof IncomingMessage<?> whole && incoming.getMessageId().equals(whole.getMessageId())) {
                return whole.thinkingText();
            }
        }
        return null;
    }

    /**
     * Gives this compactor the conversation as it stood before the compaction began, a copy
     * it keeps and never rewrites ({@link ConversationContext#copy}). A summary prompt reads
     * from it the reasoning of a turn whose thinking an earlier step dropped
     * ({@link #withReasoning}).
     */
    public void setUncompacted(ConversationContext uncompacted) {
        this.uncompacted = uncompacted;
    }

    /** One message as a piece of a summary's material: its role, then what a summary model reads of it ({@link #withReasoning}), whole. */
    static String piece(Message message, ConversationContext uncompacted) {
        return "[" + message.getRole() + "]: " + withReasoning(message, uncompacted) + "\n\n";
    }

    /**
     * Builds the prompt for the one summary of the whole compactable history, each message a
     * piece of the material, whole, as the model read it with the assistant's reasoning
     * ({@link #piece}). Package-private so tests can pin the prompt contract without an LLM.
     */
    SummaryPrompt buildAggressiveSummaryPrompt(List<Message> messages) {
        StringBuilder opening = new StringBuilder();
        opening.append("Create a comprehensive summary of this conversation history.\n");
        opening.append("Capture the key progression, important findings, and decisions made.\n");
        opening.append(KEEP_REFERENCES).append("\n\n");
        opening.append("Conversation:\n");
        opening.repeat("=", 50).append("\n");
        List<String> material = new ArrayList<>(messages.size());
        for (Message msg : messages) {
            material.add(piece(msg, uncompacted));
        }
        return new SummaryPrompt(opening.toString(), material, "=".repeat(50) + "\nProvide a clear, concise summary:");
    }

    /**
     * Builds the prompt for the anchor exchange at AGGRESSIVE: the tool calls the assistant made
     * and the results they returned, summarized together so the model keeps what it just learned.
     * Package-private so tests can pin the prompt contract without an LLM.
     */
    SummaryPrompt buildRecentExchangePrompt(Exchange anchor) {
        List<String> material = new ArrayList<>();
        for (Message msg : anchor.all()) {
            material.add(piece(msg, uncompacted));
        }
        return new SummaryPrompt("Summarize this latest exchange concisely, preserving key findings.\n" + KEEP_REFERENCES + "\n\n", material, "Provide a brief summary:");
    }

    /**
     * One summary of a prompt the compactor composed, through the same door as every summary
     * ({@link #summarize(CompactionTask, List, List)}).
     */
    String summarize(SummaryPrompt prompt, CompactionType type) throws Exception {
        return summarize(new SummaryTask(prompt, type), List.of(), List.of());
    }

    /**
     * One summary, whatever the size of what it is written from. The request is sent whole
     * first, which is all there is to it whenever it fits the model the picker serves it
     * from. A request that model cannot hold is read in parts instead
     * ({@link #inPartsWhenTooLarge}). A summary that comes back empty is a failed compaction,
     * not a summary.
     */
    String summarize(CompactionTask task, List<Message> contextWindow, List<Message> messages) throws Exception {
        CompactionJob whole = newJob(task, contextWindow, messages);
        try {
            return requireSummary(run(whole));
        }
        catch (ExecutionException e) {
            return inPartsWhenTooLarge(whole, task, contextWindow, messages, e);
        }
    }

    /**
     * Runs one summary job: resolved through the picker, reserved, admitted and recorded like
     * every other LLM call. Package-private so tests can answer a job without an LLM.
     */
    CompactionResult run(CompactionJob job) throws Exception {
        return JobDispatcher.getInstance().submit(job).get();
    }

    /** The model a job was served from, or null when it resolved none. Package-private so tests can name the model a job they answered ran on. */
    ModelSpec servedBy(CompactionJob job) {
        return job.model();
    }

    /**
     * The summary of a task whose request failed, read in parts when the failure is the
     * request's size, and the failure itself, rethrown, when it is anything else. The size is
     * judged against the model the request resolved, because only its window and its
     * estimate say so: the request is too large when what it takes of that model's window
     * ({@link CompactionJob#tokensNeeded}) is more than the window, or when the provider
     * refused it as too long although the estimate admitted it.
     *
     * <p>Each part is a run of consecutive pieces of the task's material
     * ({@link SummaryPrompt#material}), sent with the summary of the pieces before it, on
     * the model the first request resolved. A part takes pieces while they fit, each
     * counted by that model's tokenizer; a piece larger than a whole request is cut by
     * {@link TextSplitter}. Every part is then measured as the request it becomes and made
     * smaller until it fits ({@link #shrink}), so no request is sent that the estimate does
     * not admit, and a request the provider still refuses as too long is made smaller the
     * same way and sent again.
     *
     * <p>It ends: every request that is answered consumes at least one character of a finite
     * material, and a request that cannot be made small enough fails the summary in
     * {@link #shrink}.
     */
    String inPartsWhenTooLarge(CompactionJob whole, CompactionTask task, List<Message> contextWindow, List<Message> messages, ExecutionException failure) throws Exception {
        ModelSpec model = servedBy(whole);
        if (model == null || !(whole.tokensNeeded(model) > model.getMaxContextTokens() || refusedAsTooLong(failure))) {
            throw failure;
        }
        Deque<String> remaining = new ArrayDeque<>(whole.prompt().material());
        log.info("A {} summary of {} pieces does not fit {} ({} tokens against a window of {}): reading it in parts", task.type(), remaining.size(), model.getId(),
                whole.tokensNeeded(model), model.getMaxContextTokens());
        String readBefore = null;
        int parts = 0;
        while (!remaining.isEmpty()) {
            List<String> part = leadingPart(remaining, model.getMaxContextTokens() - partJob(task, contextWindow, messages, model, readBefore, List.of(), true).tokensNeeded(model), model);
            while (true) {
                CompactionJob job = partJob(task, contextWindow, messages, model, readBefore, part, !remaining.isEmpty());
                int needed = job.tokensNeeded(model);
                if (needed > model.getMaxContextTokens()) {
                    shrink(part, remaining, model, needed);
                    continue;
                }
                try {
                    readBefore = requireSummary(run(job));
                    break;
                }
                catch (ExecutionException e) {
                    if (!refusedAsTooLong(e)) {
                        throw e;
                    }
                    shrink(part, remaining, model, needed);
                }
            }
            parts++;
        }
        log.info("The {} summary was read in {} parts on {}", task.type(), parts, model.getId());
        return readBefore;
    }

    /**
     * Takes from the head of the remaining pieces the ones that fit the room, each counted
     * by the model's tokenizer. A first piece larger than the room is cut by
     * {@link TextSplitter} and its cuts go back to the head; one that cannot be cut is
     * returned alone, for the measure of the whole request to decide ({@link #shrink}).
     */
    private static List<String> leadingPart(Deque<String> remaining, int room, ModelSpec model) {
        TokenCounter counter = model.tokenCounter();
        List<String> part = new ArrayList<>();
        int used = 0;
        while (!remaining.isEmpty()) {
            int tokens = counter.countTokens(remaining.peekFirst());
            if (used + tokens <= room) {
                part.add(remaining.removeFirst());
                used += tokens;
                continue;
            }
            if (!part.isEmpty()) {
                break;
            }
            String piece = remaining.removeFirst();
            List<String> cuts = room > 0 ? TextSplitter.split(piece, room, counter) : List.of(piece);
            if (cuts.size() < 2) {
                part.add(piece);
                break;
            }
            // the splitter drops the whitespace at a cut, so each cut ends its own line
            for (int i = cuts.size() - 1; i >= 0; i--) {
                remaining.addFirst(cuts.get(i) + "\n");
            }
        }
        return part;
    }

    /**
     * Makes a part smaller: its last piece goes back to the head of the remaining pieces,
     * and a part of one piece gives back the second half of that piece. A part that is one
     * character cannot be made smaller: the model cannot hold the instruction, the summary
     * so far and one character more, and the summary fails with the sizes named.
     */
    private static void shrink(List<String> part, Deque<String> remaining, ModelSpec model, int needed) {
        String last = part.removeLast();
        if (!part.isEmpty()) {
            remaining.addFirst(last);
            return;
        }
        int characters = last.codePointCount(0, last.length());
        if (characters < 2) {
            throw new UncorrectableRuntimeLLMException("A compaction summary cannot be read by " + model.getId() + ": a request with one character of the material needs "
                    + needed + " tokens and the model's context window is " + model.getMaxContextTokens());
        }
        int half = last.offsetByCodePoints(0, characters / 2);
        remaining.addFirst(last.substring(half));
        part.add(last.substring(0, half));
    }

    /** Whether a failed request was refused for its length by the client's pre-flight or by the provider itself. */
    private static boolean refusedAsTooLong(Throwable failure) {
        for (Throwable cause = failure; cause != null; cause = cause.getCause()) {
            if (cause instanceof TokenEstimateExceedsLimitException) {
                return true;
            }
        }
        return false;
    }

    /** One request of a summary read in parts, pinned to the model the parts are cut for. */
    private CompactionJob partJob(CompactionTask task, List<Message> contextWindow, List<Message> messages, ModelSpec model, String readBefore, List<String> pieces, boolean more) {
        CompactionJob job = newJob(task, contextWindow, messages);
        job.pinModel(model);
        job.setPart(readBefore, List.copyOf(pieces), more);
        return job;
    }

    /**
     * The job of one summary, at the compactor's grade and declaring the compactor's window
     * ({@link #setDeclaredWindow}). Package-private so tests can read what a summary asks the
     * picker for.
     */
    CompactionJob newJob(CompactionTask task, List<Message> contextWindow, List<Message> messages) {
        CompactionJob job = new CompactionJob(this.parent, task, contextWindow, messages, compactionGrade);
        job.setDeclaredWindow(declaredWindow);
        job.setUncompacted(uncompacted);
        return job;
    }

    /**
     * The summary of the whole history as the conversation's own model writes it, or null
     * when that model is not to be asked: none was given ({@link #setOwnModel}), or the
     * request does not fit its context window, and the caller then summarizes the shortened
     * history through a model of the compactor's grade.
     *
     * <p>The request is the conversation as it stood before compaction began, with
     * {@link #OWN_MODEL_SUMMARY_REQUEST} added to the turn about to be sent and the answer
     * asked as plain text: the model reads its history at full length, in the form it has
     * read it all along, which is the form a provider's cache holds. It fits when its input
     * under the model's estimate plus the room booked for the answer is within the model's
     * context window. A summary that comes back empty is a failed compaction.
     *
     * <p>A summary asked for ahead of this compaction, when one was written for the
     * conversation as it stood before the model's latest turn ({@link SummaryAhead#summaryFor}),
     * is that summary, and the model is not asked again.
     */
    private String summarizeByOwnModel() throws Exception {
        if (ownModel == null) {
            return null;
        }
        if (summaryAhead != null) {
            String ahead = summaryAhead.summaryFor(uncompacted);
            if (ahead != null) {
                return ahead;
            }
        }
        ConversationContext request = uncompacted.copy();
        request.addText(OWN_MODEL_SUMMARY_REQUEST);
        asksForSummary(request);
        if (!fits(request, ownModel)) {
            log.info("The uncompacted conversation with room for a summary does not fit {}, which holds {}: summarizing the shortened history at grade {}",
                    ownModel.getId(), ownModel.getMaxContextTokens(), compactionGrade);
            return null;
        }
        String summary = askOwnModel(request, ownModel);
        if (summary == null || summary.isBlank()) {
            throw new UncorrectableRuntimeLLMException("The conversation's model returned no summary - cannot compact the context");
        }
        return summary;
    }

    /**
     * The request for a summary of a conversation that is about to be sent to its model, to
     * be made while the model answers: a copy of it, unchanged, and one message after it that
     * carries {@link #SUMMARY_AHEAD_REQUEST} and is answered as plain text. The turn the model
     * answers keeps its response handler, so it renders as it is sent, and the added message
     * is {@link Cacheability#NEVER}: the last stored prefix the request names is the one the
     * call being answered stores, which a provider's cache serves this request from.
     * <p>
     * The artifacts the conversation shows are written into it first
     * ({@link ConversationContext#keepShownArtifacts}). The note that shows a turn's artifacts
     * carries the moment it was written, so a copy taken before that would write a note of its
     * own, and the request would differ from the call at that note.
     *
     * @param sent the conversation, ready to be sent and not yet submitted
     */
    static ConversationContext summaryAheadRequest(ConversationContext sent) {
        sent.keepShownArtifacts();
        ConversationContext request = sent.copy();
        OutgoingMessage<String> asking = new OutgoingMessage<>();
        asking.setRole("user");
        asking.setTimestamp(Instant.now());
        asking.setCacheability(Cacheability.NEVER);
        asking.addText(SUMMARY_AHEAD_REQUEST);
        request.getMessages().add(asking);
        asksForSummary(request);
        return request;
    }

    /** Makes the turn about to be sent one that is answered by a summary: plain text, sized as every compaction summary is, whatever the turn asked for before. */
    private static void asksForSummary(ConversationContext request) {
        request.setResponseHandler(StringResponseHandler.instance);
        request.setRequestedOutputTokens(null);
        request.setOutputDeclaration(OutputDeclaration.of(OutputSize.STANDARD));
    }

    /** Whether the request, with the room booked for its answer, is within the model's context window under the model's estimate. */
    static boolean fits(ConversationContext request, ModelSpec model) {
        return model.estimate(request).inputTokens() + request.outputReserve(model) <= model.getMaxContextTokens();
    }

    /**
     * Sends the request for a summary to the conversation's own model through an
     * {@link OwnModelSummaryJob}, reserved, admitted and recorded like every other LLM call.
     * Package-private so tests can read the request and answer it without an LLM.
     */
    String askOwnModel(ConversationContext request, ModelSpec model) throws Exception {
        return JobDispatcher.getInstance().submit(new OwnModelSummaryJob(this.parent, request, model)).get();
    }

    /**
     * The blank-summary refusal: a summary that comes back empty is a failed compaction, never
     * a summary - inserting it would REPLACE content with nothing. An answer outside the
     * asked-for object never reaches here: the job corrects the model under the shared budget
     * and fails past it, so a summary model that cannot answer in the shape fails the summary
     * and the level decides what that means. Package-private so the check is testable without
     * dispatching a job.
     */
    static String requireSummary(CompactionResult result) {
        if (result.getSummary() == null || result.getSummary().isBlank()) {
            throw new UncorrectableRuntimeLLMException("Compaction LLM returned no summary - cannot compact the context");
        }
        return result.getSummary();
    }

    /**
     * An assistant turn and the outgoing turns that answer it, up to the next assistant turn.
     * The opening exchange has no assistant turn. Package-private so tests can build and
     * inspect exchanges.
     */
    static final class Exchange {
        final IncomingMessage<?> assistant;
        final List<Message> followers = new ArrayList<>();
        final int startIdx;
        double ageWeight;

        Exchange(IncomingMessage<?> assistant, int startIdx) {
            this.assistant = assistant;
            this.startIdx = startIdx;
        }

        /** Every message of the exchange in conversation order. */
        List<Message> all() {
            List<Message> all = new ArrayList<>(followers.size() + 1);
            if (assistant != null) {
                all.add(assistant);
            }
            all.addAll(followers);
            return all;
        }

        int size() {
            return followers.size() + (assistant != null ? 1 : 0);
        }

        /** The mark of the exchange as a unit: the latest among its messages, so either side holds both back. */
        CompactFrom mark() {
            CompactFrom mark = assistant != null ? assistant.getCompactFrom() : CompactFrom.LIGHT;
            for (Message message : followers) {
                mark = CompactFrom.later(mark, message.getCompactFrom());
            }
            return mark;
        }

        /** Whether the level may shorten the exchange as a unit. */
        boolean reachedBy(CompactionLevel level) {
            return level.reaches(mark());
        }

        /** Whether MODERATE has anything to summarize here: an opening with a message it reaches, or an exchange it reaches. */
        boolean hasContentForModerate() {
            if (assistant == null) {
                for (Message message : followers) {
                    if (CompactionLevel.MODERATE.reaches(message.getCompactFrom())) {
                        return true;
                    }
                }
                return false;
            }
            return reachedBy(CompactionLevel.MODERATE);
        }

        /** Whether an outgoing turn of the exchange carries a tool result. */
        boolean carriesToolResults() {
            for (Message message : followers) {
                if (!toolResultIds(message).isEmpty()) {
                    return true;
                }
            }
            return false;
        }

        /** The name of the tool a result answers, from the call on this exchange's assistant turn; null when the call is not here. */
        String toolName(String toolUseId) {
            if (assistant == null || !assistant.hasContentBlocks()) {
                return null;
            }
            for (ContentBlock block : assistant.getContentBlocks()) {
                if (block instanceof ToolUseBlock use && use.toolUseId().equals(toolUseId)) {
                    return use.toolName();
                }
            }
            return null;
        }
    }

    /**
     * What one {@link CompactionJob} compacts: one tool result, one exchange, or a prompt the
     * compactor composed from the whole history.
     */
    sealed interface CompactionTask permits ToolResultTask, ExchangeTask, SummaryTask {
        CompactionType type();

        /** The exchange the task belongs to; a composed summary has none. */
        Exchange exchange();
    }

    /** One tool result of one outgoing message, compacted as {@link CompactionType#TOOL_RESULT}: the summary replaces its payload. */
    record ToolResultTask(Exchange exchange, OutgoingMessage<?> message, ToolResultBlock result) implements CompactionTask {
        @Override
        public CompactionType type() {
            return CompactionType.TOOL_RESULT;
        }
    }

    /** A whole exchange, compacted as {@link CompactionType#EXCHANGE}: one summary replaces every message of it. */
    record ExchangeTask(Exchange exchange) implements CompactionTask {
        @Override
        public CompactionType type() {
            return CompactionType.EXCHANGE;
        }
    }

    /** A prompt already composed, for {@link CompactionType#AGGRESSIVE_SUMMARY} and {@link CompactionType#RECENT_EXCHANGE}. */
    record SummaryTask(SummaryPrompt prompt, CompactionType type) implements CompactionTask {
        @Override
        public Exchange exchange() {
            return null;
        }
    }

    /** Types of compaction. */
    enum CompactionType {
        /** LIGHT: one tool result's payload becomes a summary inside its block. */
        TOOL_RESULT,
        /** MODERATE: an assistant turn and the turns that answered it become one summary. */
        EXCHANGE,
        /** AGGRESSIVE: one narrative of every compactable message before the anchor. */
        AGGRESSIVE_SUMMARY,
        /** AGGRESSIVE: the anchor exchange, call and results together, on its own. */
        RECENT_EXCHANGE
    }
}
