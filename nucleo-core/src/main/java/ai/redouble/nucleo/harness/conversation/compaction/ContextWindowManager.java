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
 * <p>A compaction is measured in the conversation's own rounds, a round being one call to
 * the model with the results of the tools it asked for
 * ({@link ConversationContext#averageRoundTokens}), and it is a measure of the history: the
 * turns of the conversation ({@link #history}), which are all a compaction shortens. The
 * system content and the tool definitions are no part of it, so a thinker given a long
 * prompt or many tools has the room of any other ({@link #historyLimit}). A compaction
 * starts when the history is over its room by more than one average round, since a
 * compaction rewrites messages the model has read and so costs the model's thinking and
 * the cached prefix; and it aims to leave the history before the newest exchange at a fifth
 * of its room ({@link #AIM_FRACTION}), so that the calls after it are not each compacted in
 * turn ({@link #ensureFits}).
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
     * What a summary is counted as when a step is sized before it runs. Measured: over 5,823
     * summaries of tool results and of exchanges, the median stayed between 415 and 1,128
     * tokens whether the text summarized was 2,000 tokens or 50,000.
     */
    static final int SUMMARY_TOKENS = 1_000;
    /**
     * The least the average round is taken as, a fraction of the effective limit, so that a
     * run of small rounds does not set a margin smaller than one large tool result. A share
     * of the window and no count of tokens, so the margin follows the window a thinker or a
     * catalog entry declares: 12,800 tokens at the default comfort window.
     */
    static final double ROUND_FLOOR_FRACTION = 0.1;
    /**
     * What a compaction aims to leave of the history before the newest exchange, a fraction
     * of the room the history has. A compaction starts one average round over the room, and
     * the newest exchange, about one round, stays on top of what is left, so a fifth leaves
     * four fifths of the room to grow into: eight rounds of the smallest size a round is
     * counted as ({@link #ROUND_FLOOR_FRACTION}), three of a round a quarter of the room.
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
     * The conversation's average round, the measure of every decision here: the tokens it has
     * gained per call to its model, never taken as less than {@link #roundFloor()} and
     * never as more than {@link #effectiveLimit()}. The ceiling bounds what an agent with
     * very large rounds is left alone at: twice the effective limit.
     */
    int averageRound(ConversationContext context) {
        Integer gained = context.averageRoundTokens();
        // null: no round has been counted yet, so the floor is all there is to go by
        return Math.min(effectiveLimit(), gained == null ? roundFloor() : Math.max(roundFloor(), gained));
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
     * what its steps before MAXIMUM may shorten: {@link #AIM_FRACTION} of the room of the
     * history ({@link #historyLimit}), whatever the conversation's rounds. The newest
     * exchange is counted on top of it by {@link #ensureFits}.
     *
     * @param estimate the model's estimate of the conversation, which says how much of it is no history
     */
    int aim(TokenLedger estimate) {
        return (int)(historyLimit(estimate) * AIM_FRACTION);
    }

    /** The least the average round is taken as: {@link #ROUND_FLOOR_FRACTION} of the effective limit. */
    int roundFloor() {
        return (int)(effectiveLimit() * ROUND_FLOOR_FRACTION);
    }

    /**
     * Whether the conversation needs compaction: compactable, and its history
     * ({@link #history}) above the room it has ({@link #historyLimit}) by more than one
     * average round, or its whole estimated input above the model's hard context times the
     * trigger whatever the round. A history over its room by one round or less is left as it
     * is: a compaction there buys less than it costs. The trigger is a margin for an estimate
     * that runs low, so it applies where a request too long fails, at the model's hard
     * context and on the whole request, and nowhere else.
     *
     * @param context  the conversation
     * @param estimate the model's estimate of it, as the caller holds it
     */
    public boolean needsCompaction(ConversationContext context, TokenLedger estimate) {
        if (!context.isCompactable()) {
            return false;
        }
        return history(estimate) > historyLimit(estimate) + averageRound(context) || estimate.inputTokens() > model.getMaxContextTokens() * compactionTrigger;
    }

    /**
     * Ensures the conversation fits within acceptable limits, compacting if needed, and aims
     * to leave its history before the newest exchange at a fifth of the room it has
     * ({@link #aim}), so that the calls after it are not each compacted in turn. The
     * newest exchange is no part of the aim, because no step before MAXIMUM shortens it; it
     * counts in one way only: a step's result is also one no compaction would be started for
     * ({@link #needsCompaction}). The steps, each followed by one
     * fresh estimate, the next step decided on it:
     * <ol>
     *   <li>What the turns carry of the head is moved into it: the tools, skills and reply
     *       formats declared since the first call
     *       ({@link ConversationContext#moveDeclarationsToHead}).
     *   <li>The artifacts shown by every message before the model's latest turn are removed
     *       ({@link ConversationContext#removeShownArtifactsBeforeNewestExchange}).
     *   <li>LIGHT summarizes the tool results not yet summarized.
     *   <li>The oldest exchanges become one summary each
     *       ({@link ContextCompactor#summarizeOldestExchanges}), only as many as are needed to
     *       reach the aim. How many is sized before any summary is asked for, a summary
     *       counted as {@link #SUMMARY_TOKENS}; the later exchanges stay as LIGHT left them.
     *   <li>AGGRESSIVE makes one summary of everything before the newest exchange, which
     *       stays as it is with the artifacts it shows. The tools and skills the model can
     *       ask for again are then released ({@link CatalogReleaser}), and again after MAXIMUM.
     * </ol>
     * The walk ends at the first step that reaches the aim. AGGRESSIVE is the last step that
     * leaves the model the results it has not read, so what it leaves is accepted when a
     * compaction would not be started for it ({@link #needsCompaction}). Only past that are
     * the artifacts of the newest exchange removed too
     * ({@link ConversationContext#removeShownArtifacts}) and MAXIMUM run, which summarizes
     * that exchange. LIGHT, the summaries of exchanges and AGGRESSIVE are best-effort (a
     * failed summary keeps the originals and the walk continues); the failures of MAXIMUM
     * propagate. The summaries of the first steps come from a model of the compactor's grade
     * whose context window is at least {@link #effectiveLimit()}; the one summary of the whole
     * history at AGGRESSIVE and MAXIMUM comes from this manager's model, read from a copy of
     * the conversation taken before the artifacts were removed.
     *
     * <p>When a summary of everything before the newest exchange was asked for a round ago
     * ({@link #setSummaryAhead}, {@link SummaryAhead#covers}), LIGHT and the summaries of
     * exchanges are not run: the walk goes from the removal of the artifacts to AGGRESSIVE,
     * which takes that summary.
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
        // Kept as it stands, before anything is shortened: the last rungs ask the conversation's
        // own model for the summary of the whole history, and it reads this
        ConversationContext uncompacted = context.copy();
        // What the turns carry of the head goes into it first: the tools, skills and reply
        // formats declared since the first call. The cache past the head is lost to this
        // compaction anyway, and from here on they are counted as what they are, no history
        TokenLedger before = current.moveDeclarationsToHead() ? estimate(current) : estimate;
        // The aim is for what the steps before MAXIMUM may shorten, so the newest exchange is
        // counted on top of it; and the whole is never aimed past where a compaction starts
        int newest = newestExchangeTokens(current, before);
        int aim = Math.min(aim(before) + newest, historyLimit(before) + averageRound(current));
        log.info("Context needs compaction: {} tokens, {} of them history, {} of that the newest exchange, aiming for a history of {}",
                Formats.compactNumber(before.inputTokens()), Formats.compactNumber(history(before)), Formats.compactNumber(newest), Formats.compactNumber(aim));
        // The artifacts go first: the registry holds them, a model reads them by reference,
        // and no summary is written from them. The results the model has not answered yet
        // keep theirs: it is about to read them.
        current.removeShownArtifactsBeforeNewestExchange();
        ContextCompactor compactor = newCompactor(uncompacted);
        TokenLedger measured = estimate(current);
        if (history(measured) <= aim) {
            log.info("Context fits without the artifacts its earlier messages showed: {} tokens", Formats.compactNumber(measured.inputTokens()));
            return settled(current, measured);
        }
        // A summary of everything before the newest exchange asked for a round ago, because the
        // steps before AGGRESSIVE were not expected to reach the aim: they are not run to find that out again
        if (summaryAhead == null || !summaryAhead.covers(context)) {
            current = compactor.compact(current, CompactionLevel.LIGHT);
            // the artifacts the compacted text no longer names leave with the text that showed them
            current.releaseUnnamedArtifacts();
            measured = estimate(current);
            if (history(measured) <= aim) {
                log.info("Context compacted with LIGHT to {} tokens", Formats.compactNumber(measured.inputTokens()));
                return settled(current, measured);
            }
            int oldest = oldestExchangesToReach(current, aim);
            while (oldest > 0) {
                current = compactor.summarizeOldestExchanges(current, oldest);
                current.releaseUnnamedArtifacts();
                TokenLedger after = estimate(current);
                // a summary that failed keeps the originals: a step that freed nothing is not asked again
                boolean freed = after.inputTokens() < measured.inputTokens();
                measured = after;
                if (history(measured) <= aim) {
                    log.info("Context compacted with its {} oldest exchanges summarized to {} tokens", oldest, Formats.compactNumber(measured.inputTokens()));
                    return settled(current, measured);
                }
                oldest = freed ? oldestExchangesToReach(current, aim) : 0;
            }
        }
        // The summaries of exchanges did not reach the aim: everything before the newest exchange becomes one
        current = compactor.compact(current, CompactionLevel.AGGRESSIVE);
        current.releaseUnnamedArtifacts();
        // the history is one summary now: the tools and skills the model can ask for again leave the request
        releaseFromCatalog(current);
        measured = estimate(current);
        // What is left is the newest exchange, which the model has not read. It is given up only
        // for a conversation a compaction would be started for
        if (!needsCompaction(current, measured)) {
            log.info("Context compacted with AGGRESSIVE to {} tokens", Formats.compactNumber(measured.inputTokens()));
            return settled(current, measured);
        }
        log.info("After AGGRESSIVE compaction: {} tokens (still too large)", Formats.compactNumber(measured.inputTokens()));
        // MAXIMUM summarizes the newest exchange too, and no summary is written from an artifact
        current.removeShownArtifacts();
        measured = estimate(current);
        if (!needsCompaction(current, measured)) {
            log.info("Context fits without the artifacts its newest exchange showed: {} tokens", Formats.compactNumber(measured.inputTokens()));
            return settled(current, measured);
        }
        current = compactor.compact(current, CompactionLevel.MAXIMUM);
        current.releaseUnnamedArtifacts();
        // the newest exchange is a summary too, so the tools it called can go as well
        releaseFromCatalog(current);
        measured = estimate(current);
        if (!needsCompaction(current, measured)) {
            log.info("Context compacted with MAXIMUM to {} tokens", Formats.compactNumber(measured.inputTokens()));
            return settled(current, measured);
        }
        log.info("After MAXIMUM compaction: {} tokens (still too large)", Formats.compactNumber(measured.inputTokens()));
        // Above the comfort window even now: acceptable as long as the input fits the model's
        // hard context. Whether the call's answer also fits is the pre-flight's question.
        int absoluteLimit = model.getMaxContextTokens();
        if (measured.inputTokens() <= absoluteLimit) {
            log.warn("Context {} exceeds optimal but fits model limit", Formats.compactNumber(measured.inputTokens()));
            return settled(current, measured);
        }
        throw new ContextOverflowException(
                "Cannot fit context even with maximum compaction. Size: " + Formats.compactNumber(measured.inputTokens())
                + ", limit: " + Formats.compactNumber(absoluteLimit) + "; by part: " + measured.inputByPart());
    }

    /**
     * The tokens of the newest exchange: the model's latest turn and what answers it, which
     * no step before MAXIMUM shortens. Measured as what the history loses without it.
     */
    int newestExchangeTokens(ConversationContext current, TokenLedger estimate) {
        LLMContextCompactor.Exchange newest = LLMContextCompactor.exchanges(current.getMessages()).getLast();
        ConversationContext earlier = current.copy();
        earlier.getMessages().subList(newest.startIdx, newest.startIdx + newest.size()).clear();
        return history(estimate) - history(estimate(earlier));
    }

    /** Records what the compaction left, so that the conversation's next round is counted from there. */
    private static ConversationContext settled(ConversationContext current, TokenLedger measured) {
        current.measuredAfterCompaction(measured.inputTokens());
        return current;
    }

    /**
     * How many of the oldest exchanges to summarize so that the conversation reaches the aim,
     * sized before any summary is asked for: the conversation is estimated without them, and
     * each is counted back in as one summary of {@link #SUMMARY_TOKENS}.
     *
     * @return the fewest that reach the aim, every one that may be summarized when none does, 0 when there is none
     */
    private int oldestExchangesToReach(ConversationContext current, int aim) {
        List<Integer> left = historyWithOldestSummarized(current);
        for (int count = 1; count <= left.size(); count++) {
            if (left.get(count - 1) <= aim) {
                return count;
            }
        }
        return left.size();
    }

    /**
     * What the history comes to with its oldest exchanges summarized, sized before any
     * summary is asked for: element {@code n - 1} is the history with the {@code n} oldest
     * exchanges that may be summarized each counted as one summary of {@link #SUMMARY_TOKENS}.
     */
    private List<Integer> historyWithOldestSummarized(ConversationContext current) {
        List<LLMContextCompactor.Exchange> summarizable = LLMContextCompactor.summarizableExchanges(LLMContextCompactor.exchanges(current.getMessages()));
        ConversationContext without = current.copy();
        List<Integer> left = new ArrayList<>();
        int removed = 0;
        for (int count = 1; count <= summarizable.size(); count++) {
            LLMContextCompactor.Exchange exchange = summarizable.get(count - 1);
            without.getMessages().subList(exchange.startIdx - removed, exchange.startIdx - removed + exchange.size()).clear();
            removed += exchange.size();
            left.add(history(estimate(without)) + count * SUMMARY_TOKENS);
        }
        return left;
    }

    /**
     * Whether the compaction of the next round is expected to need one summary of the whole
     * history, said of a conversation about to be sent, so that the summary can be asked for
     * while the model answers ({@link SummaryAhead}). It is when both hold:
     * <ul>
     *   <li>the history is already over its room ({@link #historyLimit}), so one more average
     *       round starts a compaction ({@link #needsCompaction});
     *   <li>the steps before AGGRESSIVE cannot reach the aim: without the artifacts its
     *       messages show, and with every exchange that may be summarized counted as one
     *       summary of {@link #SUMMARY_TOKENS}, the history is still over {@link #aim}.
     * </ul>
     * The conversation is measured as that compaction will find it: everything in it is then
     * before the newest exchange, which the model's reply opens.
     *
     * @param context  the conversation about to be sent
     * @param estimate the model's estimate of it, as the caller holds it
     */
    public boolean wholeHistorySummaryExpected(ConversationContext context, TokenLedger estimate) {
        if (!context.isCompactable() || history(estimate) <= historyLimit(estimate)) {
            return false;
        }
        ConversationContext earlier = context.copy();
        earlier.removeShownArtifacts();
        // the reply the model is about to write, which opens the newest exchange of the next round
        IncomingMessage<String> reply = new IncomingMessage<>(StringResponseHandler.instance);
        reply.overwriteRawContent("");
        earlier.getMessages().add(reply);
        List<Integer> left = historyWithOldestSummarized(earlier);
        int least = left.isEmpty() ? history(estimate(earlier)) : left.getLast();
        return least > aim(estimate);
    }

    /**
     * The compactor the ladder runs: its summary jobs declare {@link #effectiveLimit()} as the
     * context window they need, and the summary of the whole history is the model's own,
     * written from the conversation as it stood before compaction began. Package-private so
     * tests can drive the ladder deterministically.
     *
     * @param uncompacted a copy of the conversation taken before anything was shortened
     */
    ContextCompactor newCompactor(ConversationContext uncompacted) {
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
