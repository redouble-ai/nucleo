/*
 * Copyright 2024-present Redouble AI, Inc. Authors
 *
 * Licensed under the Apache-2.0 license (https://www.apache.org/licenses/LICENSE-2.0).
 */

package ai.redouble.nucleo.harness.conversation.compaction;

import ai.redouble.nucleo.harness.*;
import ai.redouble.nucleo.harness.conversation.*;
import ai.redouble.nucleo.harness.models.*;
import ai.redouble.nucleo.harness.tokens.*;
import ai.redouble.nucleo.util.*;
import org.slf4j.*;
import java.util.*;

/**
 * Manages context window limits and triggers compaction when needed.
 *
 * <p>Two numbers govern it, each resolved from three levels and documented here because
 * neither is derivable from the provider's limits:
 * <ul>
 *   <li><b>The comfort window</b> - the prompt size past which a model's answers are observed
 *       to degrade, well below its hard {@code max_context_tokens}. An empirical number we
 *       own. Resolution: the thinker's override, else the catalog entry's
 *       {@code comfort_context_tokens}, else {@link #DEFAULT_COMFORT_CONTEXT_TOKENS}, which
 *       is the point past which Anthropic models were seen to misbehave when the number was
 *       set and stands until an entry says otherwise. The effective limit is the smaller of
 *       the comfort window and the model's hard context.
 *   <li><b>The compaction trigger</b> - the fraction of the model's hard context past which
 *       a conversation is compacted whatever else holds: the margin for an estimate that
 *       runs low, kept where a request too long fails. A ratio with no model in it, so it
 *       has no catalog level. Resolution: the thinker's override, else
 *       {@link #DEFAULT_COMPACTION_TRIGGER}.
 * </ul>
 * Every decision reads one {@link TokenLedger}, the model's estimate of the conversation
 * ({@link ModelSpec#estimate}), and reads its input alone: compaction shrinks input and
 * nothing else, so the room a call needs for its answer is no part of its arithmetic. The
 * absolute fit check compares the input to the model's hard context, and only that failure
 * is an overflow. A caller that already holds the estimate passes it in, so one estimate
 * serves one decision.
 *
 * <p>A compaction is a measure of the history: the turns of the conversation
 * ({@link #history}), which are all a compaction shortens. The system content and the tool
 * definitions are no part of it, so a thinker given a long prompt or many tools has the
 * room of any other ({@link #historyLimit}). The newest exchange, the model's latest turn
 * and what answers it, is no part of it either: the model has not read those results, and
 * no step before MAXIMUM shortens them. A compaction starts when the history before the
 * newest exchange is over its room ({@link #needsCompaction}), and it aims to leave that
 * history at a fifth of the room ({@link #AIM_FRACTION}), so that the calls after it are not
 * each compacted in turn ({@link #ensureFits}). Whether the next call compacts is therefore
 * known when a conversation is sent: everything sent is before the newest exchange by then.
 *
 * @author Andrey Santrosyan
 * @since 0.1 (2025-11-15)
 */
public class ContextWindowManager {
    private static final Logger log = LoggerFactory.getLogger(ContextWindowManager.class);
    /** Framework comfort window, applied when neither the thinker nor the catalog entry declares one. */
    public static final int DEFAULT_COMFORT_CONTEXT_TOKENS = 128_000;
    /** Framework compaction trigger, applied when the thinker declares none. */
    public static final double DEFAULT_COMPACTION_TRIGGER = 0.92;
    /**
     * What a summary not yet written is counted as when a compaction is planned
     * ({@link #plan}). It is the output a provider bills for one: 944 tokens on average over
     * 9,066 summaries of a text of 2,000 tokens or more. That output counts the thinking of
     * the model that wrote the summary, so the figure is an upper one: on sixteen recorded
     * runs compacted again, 252 summaries of a tool result averaged 366 tokens as they stand
     * in the conversation, and 154 summaries of an exchange or of a history 603. A plan
     * therefore expects more than a level leaves, and never less.
     */
    public static final int SUMMARY_TOKENS = 1_000;
    /**
     * The size from which a tool result, or an exchange, is summarized by itself: twice what
     * its summary is counted as, so that a summary is asked for only where it is expected to
     * free at least as much as it leaves. A smaller text is left as it is and counted at its
     * own size.
     */
    public static final int SUMMARIZED_FROM = 2 * SUMMARY_TOKENS;
    /**
     * What a compaction aims to leave of the history before the newest exchange, a fraction
     * of the room the history has. A compaction starts when that history is over the room,
     * so a fifth leaves four fifths of the room to grow into before the next one.
     * Measured on four recorded runs of 44 to 200 calls, replayed at the default comfort
     * window: at a half the longest was compacted before 73 of its 200 calls, at a fifth
     * before 49, with the same number of summaries asked for within 3% (1,691 and 1,732).
     */
    static final double AIM_FRACTION = 0.2;
    private final ModelSpec model;
    private final Identifiable parent;
    private final int comfortContextTokens;
    private final double compactionTrigger;
    private CatalogReleaser catalogReleaser;
    private SummaryAhead summaryAhead;

    /**
     * @param model          the spec accounting runs under
     * @param parent          lineage for the compaction jobs
     * @param comfortOverride the thinker's comfort window, or null to resolve through the entry and the default
     * @param triggerOverride the thinker's compaction trigger in (0, 1], or null for the default
     */
    public ContextWindowManager(ModelSpec model, Identifiable parent, Integer comfortOverride, Double triggerOverride) {
        if (comfortOverride != null && comfortOverride < 1) {
            throw new IllegalArgumentException("A comfort context window must be at least 1 token, got " + comfortOverride);
        }
        if (triggerOverride != null && (triggerOverride <= 0.0 || triggerOverride > 1.0)) {
            throw new IllegalArgumentException("A compaction trigger is a fraction in (0, 1], got " + triggerOverride);
        }
        this.model = model;
        this.parent = parent;
        Integer entryComfort = model.getComfortContextTokens();
        this.comfortContextTokens = comfortOverride != null ? comfortOverride
                : entryComfort != null ? entryComfort : DEFAULT_COMFORT_CONTEXT_TOKENS;
        this.compactionTrigger = triggerOverride != null ? triggerOverride : DEFAULT_COMPACTION_TRIGGER;
    }

    /**
     * Who gives up tools and skills after a compaction replaced the history with one summary; null,
     * the value a manager starts with, releases none.
     */
    public void setCatalogReleaser(CatalogReleaser catalogReleaser) {
        this.catalogReleaser = catalogReleaser;
    }

    /**
     * Where a summary of the whole history asked for ahead of a compaction is found; null, the
     * value a manager starts with, means none is. See {@link #ensureFits}.
     */
    public void setSummaryAhead(SummaryAhead summaryAhead) {
        this.summaryAhead = summaryAhead;
    }

    /** Lets the releaser, when there is one, give up the tools and skills the conversation can do without. */
    private void releaseFromCatalog(ConversationContext current) {
        if (catalogReleaser != null) {
            catalogReleaser.release(current);
        }
    }

    /** The smaller of the resolved comfort window and the model's hard context. */
    public int effectiveLimit() {
        return Math.min(comfortContextTokens, model.getMaxContextTokens());
    }

    /** The model's estimate of the conversation as it stands. */
    public TokenLedger estimate(ConversationContext context) {
        return model.estimate(context);
    }

    /**
     * The history of the conversation in the estimate: its turns ({@link ContextPart#MESSAGES}),
     * the one part a compaction shortens. The system content and the tool definitions are
     * what the thinker was given to work with and are the same at every call.
     */
    static int history(TokenLedger estimate) {
        return estimate.inputByPart().get(ContextPart.MESSAGES);
    }

    /**
     * The room the history has: the comfort window, or what the model's hard context leaves
     * after the system content and the tool definitions when that is less. The comfort window
     * is a measure of the history alone, so a thinker with a long system prompt or many tools
     * works in the same room as one with few, and is not compacted the more often for them.
     */
    int historyLimit(TokenLedger estimate) {
        int fixed = estimate.inputTokens() - history(estimate);
        return Math.min(effectiveLimit(), model.getMaxContextTokens() - fixed);
    }

    /**
     * What a compaction aims to leave of the history before the newest exchange, which is
     * what its levels before MAXIMUM may shorten: {@link #AIM_FRACTION} of the room of the
     * history ({@link #historyLimit}). The newest
     * exchange is counted on top of it by {@link #ensureFits}.
     *
     * @param estimate the model's estimate of the conversation, which says how much of it is no history
     */
    public int aim(TokenLedger estimate) {
        return (int)(historyLimit(estimate) * AIM_FRACTION);
    }

    /**
     * Whether the conversation needs compaction: compactable, and its history before the
     * newest exchange ({@link #history} less {@link #newestExchangeTokens}) above the room it
     * has ({@link #historyLimit}), or its whole estimated input above the model's hard
     * context times the trigger. The newest exchange is not counted against the room,
     * whatever its size: the model has not read it, and it is shortened the round after,
     * when it is history. The trigger is a margin for an estimate that runs low, so it
     * applies where a request too long fails, at the model's hard context and on the whole
     * request, and nowhere else.
     *
     * @param context  the conversation
     * @param estimate the model's estimate of it, as the caller holds it
     */
    public boolean needsCompaction(ConversationContext context, TokenLedger estimate) {
        if (!context.isCompactable()) {
            return false;
        }
        if (pastHardContext(estimate)) {
            return true;
        }
        // a history within its room is within it without its newest exchange too, so that exchange is measured only for one that is over
        return history(estimate) > historyLimit(estimate) && history(estimate) - newestExchangeTokens(context, estimate) > historyLimit(estimate);
    }

    /** Whether the whole request is over the model's hard context times the trigger, where no size of any part is left alone. */
    private boolean pastHardContext(TokenLedger estimate) {
        return estimate.inputTokens() > model.getMaxContextTokens() * compactionTrigger;
    }

    /**
     * What a compaction does, decided before any summary is asked for.
     *
     * @param level     LIGHT, MODERATE or AGGRESSIVE: the mildest that is expected to leave the history before the newest exchange at the aim; null when it is there as it stands, and no level is run
     * @param exchanges at MODERATE, the place in the message list of the model's turn that opens each exchange to summarize, oldest first; empty at the other levels
     * @param expected  the history before the newest exchange the level is expected to leave; at AGGRESSIVE no size is expected of its one summary, and this is what the milder levels would have left at their most, or the whole history when a summary asked ahead decided the level
     * @param aim       what that history is aimed at ({@link #aim})
     */
    record Plan(CompactionLevel level, List<Integer> exchanges, int expected, int aim) {
    }

    /**
     * Plans the compaction of a conversation from the sizes of what it holds, with no call
     * to a model: the mildest level that leaves the history before the newest exchange at
     * the aim ({@link #aim}), and the whole request within the model's hard context times
     * the trigger. A summary that exists is counted as it is; one not yet written is counted
     * as {@link #SUMMARY_TOKENS}; a tool result or an exchange under
     * {@link #SUMMARIZED_FROM} is left as it is and counted as it is.
     * <ol>
     *   <li>LIGHT, when the history fits with every tool result LIGHT summarizes
     *       ({@link LLMContextCompactor#summarizedAtLight}) counted as one summary.
     *   <li>MODERATE, when it fits with exchanges counted as one summary each as well, taken
     *       from the oldest and only as many as it needs. The exchanges are those that may
     *       be summarized as a unit ({@link LLMContextCompactor#summarizableExchanges}) and
     *       are of {@link #SUMMARIZED_FROM} or more as LIGHT leaves them.
     *   <li>AGGRESSIVE otherwise: one summary of everything before the newest exchange,
     *       whose size is not estimated, since nothing milder is left to choose.
     * </ol>
     * Because the plan reads sizes alone, the same question can be asked of a conversation
     * about to be sent ({@link #wholeHistorySummaryExpected}) and gets the answer the
     * compaction of the next call acts on.
     *
     * @param prepared the conversation with its declarations moved to the head and the artifacts shown before its newest exchange removed
     * @param measured the model's estimate of it
     */
    Plan plan(ConversationContext prepared, TokenLedger measured) {
        int newest = newestExchangeTokens(prepared, measured);
        int aim = aim(measured);
        // what is sent whatever a compaction does: the system content, the tool definitions and the newest exchange
        int kept = measured.inputTokens() - history(measured) + newest;
        if (fits(history(measured) - newest, aim, kept)) {
            return new Plan(null, List.of(), history(measured) - newest, aim);
        }
        ConversationContext light = prepared.copy();
        List<Integer> emptied = LLMContextCompactor.emptyWhatLightSummarizes(light.getMessages(), LLMContextCompactor.counterOf(prepared));
        int earlier = history(estimate(light)) - newest;
        int expected = earlier + emptied.stream().mapToInt(Integer::intValue).sum() * SUMMARY_TOKENS;
        if (fits(expected, aim, kept)) {
            return new Plan(CompactionLevel.LIGHT, List.of(), expected, aim);
        }
        List<LLMContextCompactor.Exchange> exchanges = LLMContextCompactor.exchanges(light.getMessages());
        List<Integer> chosen = new ArrayList<>();
        int removed = 0;
        for (LLMContextCompactor.Exchange exchange : LLMContextCompactor.summarizableExchanges(exchanges)) {
            // the exchange as LIGHT leaves it: what the history loses without it, and one summary for each result emptied in it
            light.getMessages().subList(exchange.startIdx - removed, exchange.startIdx - removed + exchange.size()).clear();
            removed += exchange.size();
            int without = history(estimate(light)) - newest;
            int size = earlier - without + emptied.get(exchanges.indexOf(exchange)) * SUMMARY_TOKENS;
            earlier = without;
            if (size >= SUMMARIZED_FROM) {
                chosen.add(exchange.startIdx);
                expected -= size - SUMMARY_TOKENS;
                if (fits(expected, aim, kept)) {
                    return new Plan(CompactionLevel.MODERATE, chosen, expected, aim);
                }
            }
        }
        return new Plan(CompactionLevel.AGGRESSIVE, List.of(), expected, aim);
    }

    /** Whether a history before the newest exchange of the given size is at the aim, and the request with it within the model's hard context times the trigger. */
    private boolean fits(int earlier, int aim, int kept) {
        return earlier <= aim && kept + earlier <= model.getMaxContextTokens() * compactionTrigger;
    }

    /**
     * Ensures the conversation fits within acceptable limits, compacting if needed, and aims
     * to leave its history before the newest exchange at a fifth of the room it has
     * ({@link #aim}), so that the calls after it are not each compacted in turn. The
     * newest exchange is no part of the aim, because no level before MAXIMUM shortens it.
     * <ol>
     *   <li>What the turns carry of the head is moved into it: the tools, skills and reply
     *       formats declared since the first call
     *       ({@link ConversationContext#moveDeclarationsToHead}).
     *   <li>The artifacts shown by every message before the model's latest turn are removed
     *       ({@link ConversationContext#removeShownArtifactsBeforeNewestExchange}). A
     *       conversation that is then at its aim is left there.
     *   <li>The level is planned from the sizes of what the conversation holds, before any
     *       summary is asked for ({@link #plan}), and that level alone is run: LIGHT
     *       summarizes the tool results not yet summarized; MODERATE does the same and then
     *       makes one summary of each exchange the plan chose
     *       ({@link ContextCompactor#summarizeExchanges}), the later exchanges staying as
     *       LIGHT left them; AGGRESSIVE makes one summary of everything before the newest
     *       exchange, which stays as it is with the artifacts it shows, and the tools and
     *       skills the model can ask for again are then released ({@link CatalogReleaser}).
     * </ol>
     * What the planned level leaves is measured once and accepted when no compaction would
     * be started for it ({@link #needsCompaction}), whether or not it is at the aim: a level
     * that left more than was expected brings the next compaction sooner, and is not followed
     * by a harsher one. Only a conversation a compaction would still be started for goes on:
     * to AGGRESSIVE when a milder level was run, then to the removal of the newest
     * exchange's artifacts ({@link ConversationContext#removeShownArtifacts}) and MAXIMUM,
     * which summarizes that exchange. LIGHT, the summaries of exchanges and AGGRESSIVE are
     * best-effort (a failed summary keeps the originals); the failures of MAXIMUM
     * propagate. The summaries of LIGHT and of exchanges come from a model of the
     * compactor's grade whose context window is at least {@link #effectiveLimit()}; the one
     * summary of the whole history at AGGRESSIVE and MAXIMUM comes from this manager's
     * model, read from a copy of the conversation taken before the artifacts were removed.
     *
     * <p>When a summary of everything before the newest exchange was asked for a round ago
     * ({@link #setSummaryAhead}, {@link SummaryAhead#covers}), the level is AGGRESSIVE, which
     * takes that summary: it was asked for because the plan of this conversation, made when
     * it was sent, was AGGRESSIVE.
     *
     * <p>The overflow refusal below is left for a conversation in which what no compaction
     * touches exceeds the hard limit by itself: the system part and the tool definitions,
     * messages the application marked {@link CompactFrom#NEVER}, and a newest exchange
     * without tool results.
     *
     * @param context  the conversation to check and potentially compact
     * @param estimate the model's estimate of it, as the caller holds it
     * @return the original conversation if it fits, or a compacted version
     * @throws ContextOverflowException if the conversation cannot be made to fit
     */
    public ConversationContext ensureFits(ConversationContext context, TokenLedger estimate) throws ContextOverflowException {
        if (!needsCompaction(context, estimate)) {
            return context;
        }
        ConversationContext current = context;
        // Kept as it stands, before anything is shortened: AGGRESSIVE and MAXIMUM ask the conversation's
        // own model for the summary of the whole history, and it reads this
        ConversationContext uncompacted = context.copy();
        // What the turns carry of the head goes into it first: the tools, skills and reply
        // formats declared since the first call. The cache past the head is lost to this
        // compaction anyway, and from here on they are counted as what they are, no history
        current.moveDeclarationsToHead();
        // The artifacts go first: the registry holds them, a model reads them by reference,
        // and no summary is written from them. The results the model has not answered yet
        // keep theirs: it is about to read them.
        current.removeShownArtifactsBeforeNewestExchange();
        ContextCompactor compactor = newCompactor(uncompacted);
        TokenLedger measured = estimate(current);
        // A summary of everything before the newest exchange asked for a round ago was asked
        // for because the plan of this conversation, made when it was sent, was AGGRESSIVE
        Plan plan = summaryAhead != null && summaryAhead.covers(context) ? new Plan(CompactionLevel.AGGRESSIVE, List.of(), history(measured), aim(measured)) : plan(current, measured);
        if (plan.level() == null) {
            log.info("Context fits without the artifacts its earlier messages showed: {} tokens", measured.inputTokens());
            return current;
        }
        if (plan.level() == CompactionLevel.AGGRESSIVE) {
            log.info("Context needs compaction: {} tokens, {} of them history; the history before the newest exchange is aimed at {} tokens, which nothing milder than AGGRESSIVE is expected to reach",
                    measured.inputTokens(), history(measured), plan.aim());
        }
        else {
            log.info("Context needs compaction: {} tokens, {} of them history; the history before the newest exchange is aimed at {} tokens and expected at {} with {}",
                    measured.inputTokens(), history(measured), plan.aim(), plan.expected(), plan.level());
        }
        if (plan.level() != CompactionLevel.AGGRESSIVE) {
            current = compactor.compact(current, CompactionLevel.LIGHT);
            if (!plan.exchanges().isEmpty()) {
                // LIGHT rewrites results inside their messages, so every exchange is where the plan found it
                current = compactor.summarizeExchanges(current, plan.exchanges());
            }
            // the artifacts the compacted text no longer names leave with the text that showed them
            current.releaseUnnamedArtifacts();
            measured = estimate(current);
            // what the plan expected beside what the level left, for whoever reads why the next compaction came when it did
            log.info("Context compacted with {} to {} tokens, {} exchange(s) summarized: the history before the newest exchange was expected at {} tokens and is left at {}",
                    plan.level(), measured.inputTokens(), plan.exchanges().size(), plan.expected(), history(measured) - newestExchangeTokens(current, measured));
            // No harsher level follows a level that missed the aim: the next compaction comes
            // sooner. Only a conversation a compaction would still be started for goes on
            if (!needsCompaction(current, measured)) {
                return current;
            }
            log.info("After {} compaction a compaction would still be started", plan.level());
        }
        // Everything before the newest exchange becomes one summary
        current = compactor.compact(current, CompactionLevel.AGGRESSIVE);
        current.releaseUnnamedArtifacts();
        // the history is one summary now: the tools and skills the model can ask for again leave the request
        releaseFromCatalog(current);
        measured = estimate(current);
        // What is left is the newest exchange, which the model has not read. It is given up only
        // for a conversation a compaction would be started for
        if (!needsCompaction(current, measured)) {
            log.info("Context compacted with AGGRESSIVE to {} tokens", measured.inputTokens());
            return current;
        }
        log.info("After AGGRESSIVE compaction: {} tokens (still too large)", measured.inputTokens());
        // MAXIMUM summarizes the newest exchange too, and no summary is written from an artifact
        current.removeShownArtifacts();
        measured = estimate(current);
        if (!needsCompaction(current, measured)) {
            log.info("Context fits without the artifacts its newest exchange showed: {} tokens", measured.inputTokens());
            return current;
        }
        current = compactor.compact(current, CompactionLevel.MAXIMUM);
        current.releaseUnnamedArtifacts();
        // the newest exchange is a summary too, so the tools it called can go as well
        releaseFromCatalog(current);
        measured = estimate(current);
        if (!needsCompaction(current, measured)) {
            log.info("Context compacted with MAXIMUM to {} tokens", measured.inputTokens());
            return current;
        }
        log.info("After MAXIMUM compaction: {} tokens (still too large)", measured.inputTokens());
        // Above the comfort window even now: acceptable as long as the input fits the model's
        // hard context. Whether the call's answer also fits is the pre-flight's question.
        int absoluteLimit = model.getMaxContextTokens();
        if (measured.inputTokens() <= absoluteLimit) {
            log.warn("Context of {} tokens is over the comfort window after every level and within the model's context: sent as it is", measured.inputTokens());
            return current;
        }
        throw new ContextOverflowException(
                "Cannot fit context even with maximum compaction. Size: " + Formats.compactNumber(measured.inputTokens())
                + ", limit: " + Formats.compactNumber(absoluteLimit) + "; by part: " + measured.inputByPart());
    }

    /**
     * The tokens of the newest exchange: the model's latest turn and what answers it, which
     * no level before MAXIMUM shortens. Measured as what the history loses without it.
     */
    int newestExchangeTokens(ConversationContext current, TokenLedger estimate) {
        LLMContextCompactor.Exchange newest = LLMContextCompactor.exchanges(current.getMessages()).getLast();
        ConversationContext earlier = current.copy();
        earlier.getMessages().subList(newest.startIdx, newest.startIdx + newest.size()).clear();
        return history(estimate) - history(estimate(earlier));
    }

    /**
     * Whether the next call compacts and that compaction makes one summary of the whole
     * history, said of a conversation about to be sent, so that the summary can be asked for
     * while the model answers ({@link SummaryAhead}). It is when both hold:
     * <ul>
     *   <li>the history is over its room ({@link #historyLimit}): all of it is before the
     *       newest exchange at the next call, which therefore starts a compaction
     *       ({@link #needsCompaction}), whatever the model's reply adds;
     *   <li>the plan of that compaction is AGGRESSIVE ({@link #plan}).
     * </ul>
     * The plan is made of the conversation as that compaction will find it: its declarations
     * moved to the head, the artifacts its messages show removed, and everything in it
     * before the newest exchange, which the model's reply opens. It reads sizes alone, and
     * those are the sizes the compaction will read.
     *
     * @param context  the conversation about to be sent
     * @param estimate the model's estimate of it, as the caller holds it
     */
    public boolean wholeHistorySummaryExpected(ConversationContext context, TokenLedger estimate) {
        if (!context.isCompactable() || history(estimate) <= historyLimit(estimate)) {
            return false;
        }
        ConversationContext next = context.copy();
        next.moveDeclarationsToHead();
        next.removeShownArtifacts();
        // the reply the model is about to write, which opens the newest exchange of the next round
        IncomingMessage<String> reply = new IncomingMessage<>(StringResponseHandler.instance);
        reply.overwriteRawContent("");
        next.getMessages().add(reply);
        return plan(next, estimate(next)).level() == CompactionLevel.AGGRESSIVE;
    }

    /**
     * The compactor a compaction runs its levels with: its summary jobs declare {@link #effectiveLimit()} as the
     * context window they need, and the summary of the whole history is the model's own,
     * written from the conversation as it stood before compaction began. A subclass that
     * returns a compactor of its own runs the levels this manager plans with it, which is how
     * a compaction is replayed or tested with no call to a model.
     *
     * @param uncompacted a copy of the conversation taken before anything was shortened
     */
    protected ContextCompactor newCompactor(ConversationContext uncompacted) {
        LLMContextCompactor compactor = new LLMContextCompactor(parent);
        compactor.setDeclaredWindow(effectiveLimit());
        compactor.setOwnModel(model, uncompacted);
        compactor.setSummaryAhead(summaryAhead);
        return compactor;
    }

    /**
     * The estimated input as a share of the effective limit.
     *
     * @param estimate the model's estimate of the conversation
     * @return usage percentage (0.0 to 1.0+)
     */
    public double getUsagePercentage(TokenLedger estimate) {
        return estimate.inputTokens() / (double)effectiveLimit();
    }
}
