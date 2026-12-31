/*
 * Copyright 2024-present Redouble AI, Inc. Authors
 *
 * Licensed under the Apache-2.0 license (https://www.apache.org/licenses/LICENSE-2.0).
 */

package ai.redouble.nucleo.harness.conversation.compaction;

import ai.redouble.nucleo.harness.*;
import ai.redouble.nucleo.harness.conversation.*;
import ai.redouble.nucleo.harness.models.*;
import org.slf4j.*;

import java.time.*;
import java.util.concurrent.*;

/**
 * The summary of a conversation's whole history, asked for while the model answers the
 * request that carries that conversation, so that the compaction of the next round finds it
 * written. One per run of a thinker, which asks through it when the next compaction is
 * expected to need that summary ({@link ContextWindowManager#wholeHistorySummaryExpected}),
 * unless the thinker was told not to ask ({@code AbstractThinker.setSummaryAhead}).
 *
 * <p>The rules:
 * <ul>
 *   <li>The request for the summary is the conversation as it was sent with one message
 *       added ({@link LLMContextCompactor#summaryAheadRequest}), sent to the conversation's
 *       model {@link #DELAY} after the call that carries the conversation started. A call
 *       answered before then is followed by no request.
 *   <li>The summary is for one state of the conversation: the one sent, with the model's
 *       reply and what answers it added ({@link #covers}). For any other it is not used.
 *   <li>A request that fails, or a summary that comes back blank, leaves the compaction to
 *       ask for its summary as it does without this class. The failure is logged.
 *   <li>A summary that is not used is dropped, and a request still running is cancelled
 *       ({@link #drop}).
 * </ul>
 *
 * @author Andrey Santrosyan
 * @since 0.1.8 (2026-12-29)
 */
public class SummaryAhead {
    private static final Logger log = LoggerFactory.getLogger(SummaryAhead.class);
    /**
     * How long after the call started the request for the summary is sent. A provider's
     * cache serves a second request only once the first one's beginning is stored. Measured
     * on three models with conversations of 38,000 to 800,000 tokens that no earlier call
     * had sent: a second request sent with the first read nothing from the cache, one sent
     * half a second later read all of it on two models and nothing on the third, and one
     * sent a second later read all of it on all three. Two seconds is twice the longest of
     * those, and the calls themselves took 5 to 35 seconds.
     */
    public static final Duration DELAY = Duration.ofSeconds(2);
    private final Identifiable parent;
    private JobHandle<String> asked;
    private int turnsCovered;
    private String summary;

    /**
     * @param parent lineage for the summary jobs
     */
    public SummaryAhead(Identifiable parent) {
        this.parent = parent;
    }

    /**
     * The request for the summary of a conversation that is about to be sent, or null when
     * that request does not fit the model's context window with the room for its answer, in
     * which case no summary is asked for ahead. Made before the call is submitted: the
     * conversation is the caller's alone until then, and the request reads as the call will
     * ({@link LLMContextCompactor#summaryAheadRequest}). Whatever was asked for before is
     * dropped.
     *
     * @param toSend the conversation, ready to be sent and not yet submitted
     * @param model  the model the conversation runs on
     */
    public ConversationContext requestFor(ConversationContext toSend, ModelSpec model) {
        drop();
        ConversationContext request = LLMContextCompactor.summaryAheadRequest(toSend);
        if (!LLMContextCompactor.fits(request, model)) {
            log.info("The conversation with a request for its summary does not fit {}, which holds {}: no summary is asked for ahead", model.getId(), model.getMaxContextTokens());
            return null;
        }
        return request;
    }

    /**
     * Asks the conversation's model for the summary, once {@link #DELAY} has passed since the
     * call that carries the conversation started. Returns when the request is submitted, or
     * when the call is answered or has failed before then, in which case nothing is asked:
     * the caller reads the call's outcome from its handle either way.
     *
     * @param call    the call that carries the conversation, already submitted
     * @param request the request for its summary, from {@link #requestFor}
     * @param model   the model the conversation runs on
     */
    public void askWhile(JobHandle<?> call, ConversationContext request, ModelSpec model) throws InterruptedException {
        Duration left = remaining(startedAt(call), Instant.now());
        while (left.isPositive()) {
            try {
                call.asFuture().get(left.toMillis(), TimeUnit.MILLISECONDS);
                return;
            }
            catch (TimeoutException stillRunning) {
                left = remaining(startedAt(call), Instant.now());
            }
            catch (ExecutionException | CancellationException failed) {
                // the call's failure is its caller's to read from the handle; nothing is summarized ahead of a call that failed
                return;
            }
        }
        if (call.asFuture().isDone()) {
            return;
        }
        asked = submit(request, model);
        turnsCovered = turns(request);
        log.info("Asked {} for the summary of the whole history ahead of the next compaction", model.getId());
    }

    /**
     * How long is left before the request for the summary may be sent: {@link #DELAY} from
     * the start of the call, and all of {@link #DELAY} for a call that has not started.
     *
     * @param startedAt when the call started, null while it waits to be admitted
     * @param now       the present moment
     */
    static Duration remaining(Instant startedAt, Instant now) {
        return startedAt == null ? DELAY : DELAY.minus(Duration.between(startedAt, now));
    }

    /** When the call started, null while it waits to be admitted. */
    protected Instant startedAt(JobHandle<?> call) {
        return call.getContext().getSnapshot().getStartedAt();
    }

    /**
     * Sends the request through an {@link OwnModelSummaryJob}, reserved, admitted and recorded
     * like every other LLM call.
     */
    protected JobHandle<String> submit(ConversationContext request, ModelSpec model) {
        return JobDispatcher.getInstance().submit(new OwnModelSummaryJob(parent, request, model));
    }

    /**
     * Whether a summary was asked for the conversation as it stood one turn of the model
     * before the given one: the conversation sent, with the model's reply and what answers
     * it added since.
     */
    public boolean covers(ConversationContext current) {
        return asked != null && turns(current) == turnsCovered + 1;
    }

    /**
     * The summary of everything before the model's latest turn in the given conversation, or
     * null when none was asked for that state, the request failed or the summary is blank.
     * Waits for a request that is still running.
     */
    String summaryFor(ConversationContext current) throws InterruptedException {
        if (!covers(current)) {
            return null;
        }
        if (summary == null) {
            try {
                summary = asked.get();
            }
            catch (ExecutionException e) {
                log.warn("The summary asked for ahead of the compaction failed: the compaction asks for its own", e);
                asked = null;
                return null;
            }
            if (summary == null || summary.isBlank()) {
                log.warn("The summary asked for ahead of the compaction came back blank: the compaction asks for its own");
                asked = null;
                summary = null;
                return null;
            }
        }
        return summary;
    }

    /** Gives up what was asked for: a request still running is cancelled, and no later conversation is covered. */
    public void drop() {
        if (asked != null && !asked.asFuture().isDone()) {
            asked.cancel("The summary asked for ahead of a compaction is not needed");
        }
        asked = null;
        summary = null;
    }

    /** The turns of the model a conversation holds. */
    private static int turns(ConversationContext conversation) {
        int turns = 0;
        for (Message message : conversation.getMessages()) {
            if (message instanceof IncomingMessage<?>) {
                turns++;
            }
        }
        return turns;
    }
}
