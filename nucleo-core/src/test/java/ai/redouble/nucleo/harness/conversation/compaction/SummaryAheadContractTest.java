/*
 * Copyright 2024-present Redouble AI, Inc. Authors
 *
 * Licensed under the Apache-2.0 license (https://www.apache.org/licenses/LICENSE-2.0).
 */

package ai.redouble.nucleo.harness.conversation.compaction;

import ai.redouble.nucleo.harness.*;
import ai.redouble.nucleo.harness.conversation.*;
import ai.redouble.nucleo.harness.conversation.ContentBlocks.*;
import ai.redouble.nucleo.harness.llm.*;
import ai.redouble.nucleo.harness.models.*;
import ai.redouble.nucleo.harness.tokens.*;
import org.junit.jupiter.api.*;

import java.time.*;
import java.util.*;

import static ai.redouble.nucleo.harness.conversation.compaction.CompactionContractTest.*;
import static org.junit.jupiter.api.Assertions.*;

/**
 * The summary of the whole history asked for ahead of the compaction that needs it
 * ({@link SummaryAhead}):
 * <ul>
 *   <li>It is expected when the history is over its room and the summaries of every
 *       exchange would still leave it over the aim, and only then.</li>
 *   <li>The request is the conversation as it was sent, then one message that asks for the
 *       summary and that no stored prefix ends on.</li>
 *   <li>It is asked for {@link SummaryAhead#DELAY} after the call started, and not at all
 *       when the call is answered or has failed before then, or the request does not fit
 *       the model.</li>
 *   <li>It is taken for the conversation sent with the model's reply added, and for no
 *       other; the compaction then goes straight to AGGRESSIVE and asks no model.</li>
 *   <li>A failed or blank one leaves the compaction to ask for its own.</li>
 * </ul>
 * The model seams are overridden, so what is asserted is what is asked and when, never a
 * model's answer.
 *
 * @author Andrey Santrosyan
 * @since 0.1.8 (2026-12-29)
 */
class SummaryAheadContractTest {

    private static final String AHEAD = "SUMMARY-WRITTEN-AHEAD";
    private static final String OWN = "SUMMARY-ASKED-BY-THE-COMPACTION";
    private static final Identifiable ROOT = Job.workflow("summary-ahead-test", "summary-ahead-test");

    /** Asks no model: records the request, and answers it with what the test set. */
    static final class AnsweredAhead extends SummaryAhead {
        final List<ConversationContext> requests = new ArrayList<>();
        Instant started = Instant.now().minus(DELAY);
        String answer = AHEAD;
        Throwable failure;
        JobHandle<String> handle;

        AnsweredAhead() {
            super(ROOT);
        }

        @Override
        protected Instant startedAt(JobHandle<?> call) {
            return started;
        }

        @Override
        protected JobHandle<String> submit(ConversationContext request, ModelSpec model) {
            requests.add(request);
            handle = handle(request, model);
            if (failure != null) {
                handle.asFuture().completeExceptionally(failure);
            }
            else {
                handle.asFuture().complete(answer);
            }
            return handle;
        }
    }

    /** Compactor that records whether the conversation's own model was asked. */
    static final class AskingCompactor extends LLMContextCompactor {
        int asked;

        AskingCompactor() {
            super(ROOT);
        }

        @Override
        String askOwnModel(ConversationContext request, ModelSpec model) {
            asked++;
            return OWN;
        }
    }

    private static JobHandle<String> handle(ConversationContext request, ModelSpec model) {
        return new JobHandle<>(new JobContext<>(new OwnModelSummaryJob(ROOT, request, model), "tester", Duration.ofMinutes(1), new JobRequirements()));
    }

    /** As a thinker does around a call: the request is made from the conversation, and sent while the call runs; a request that does not fit is not sent. */
    private static void ask(SummaryAhead ahead, JobHandle<?> call, ConversationContext toSend, ModelSpec model) throws InterruptedException {
        ConversationContext request = ahead.requestFor(toSend, model);
        if (request != null) {
            ahead.askWhile(call, request, model);
        }
    }

    /**
     * A turn that shows an artifact carries a note of it, stamped when it is written. The
     * request writes that note into the conversation before it copies it, so the call and
     * the request send one note, and a provider's cache serves the request past it.
     */
    @Test
    void theArtifactsATurnShowsAreWrittenInBeforeTheCopy_soTheCallAndTheRequestSendTheSameNote() {
        ModelSpec model = TestModels.small();
        ConversationContext sent = sent(model);
        ai.redouble.nucleo.harness.artifacts.WebPageArtifact page = new ai.redouble.nucleo.harness.artifacts.WebPageArtifact();
        page.setUrl("https://example.org/evidence");
        String ref = sent.getArtifactRegistry().register(page);
        sent.getMessages().add(assistantCalling("fetching", true, "C"));
        OutgoingMessage<String> result = new OutgoingMessage<>(StringResponseHandler.instance);
        result.setRole("user");
        result.addToolResult("C", "{\"page\":{\"@ref\":\"" + ref + "\"}}", false);
        sent.getMessages().add(result);
        assertFalse(result.getContentBlocks().stream().anyMatch(ContentProcessor::isArtifactsNote), "fixture: nothing rendered the turn yet");
        ConversationContext request = LLMContextCompactor.summaryAheadRequest(sent);
        List<ContentBlock> noted = result.getContentBlocks().stream().filter(ContentProcessor::isArtifactsNote).toList();
        assertEquals(1, noted.size(), "the conversation about to be sent holds the note of the artifact its last turn shows");
        OutgoingMessage<?> copied = (OutgoingMessage<?>) request.getMessages().get(sent.getMessages().size() - 1);
        assertEquals(noted, copied.getContentBlocks().stream().filter(ContentProcessor::isArtifactsNote).toList(), "and the request holds the same note, stamped at the same moment");
        GenericContentFormatter formatter = new GenericContentFormatter();
        List<ProcessedMessageData> turnsSent = sent.prepareMessagesForLLM(formatter, false).turns();
        assertEquals(turnsSent, request.prepareMessagesForLLM(formatter, false).turns().subList(0, turnsSent.size()), "so the call's turns open the request as they were sent");
    }

    /** A conversation two exchanges long whose last turn waits for the model's answer. */
    private static ConversationContext sent(ModelSpec model) {
        ConversationContext context = TestModels.conversation(model);
        context.setDepth(Depth.STANDARD);
        context.getMessages().add(user("USER-QUESTION", true));
        context.getMessages().add(assistantCalling("looking", true, "A"));
        context.getMessages().add(results(true, "A"));
        context.getMessages().add(assistantCalling("looking further", true, "B"));
        context.getMessages().add(results(true, "B"));
        return context;
    }

    /** The conversation one round later: the model's reply, a call of a tool, and its result. */
    private static ConversationContext oneRoundLater(ConversationContext sent) {
        ConversationContext later = sent.copy();
        later.getMessages().add(assistantCalling("checking", true, "C"));
        later.getMessages().add(results(true, "C"));
        return later;
    }

    private static ConversationContext exchanges(ModelSpec model, int count, int each) {
        ConversationContext context = TestModels.conversation(model);
        context.setDepth(Depth.STANDARD);
        context.getMessages().add(user("USER-QUESTION", false));
        for (int i = 1; i <= count; i++) {
            addExchange(context, "E" + i, each);
        }
        return context;
    }

    @Test
    void aSummaryIsExpectedWhenTheHistoryIsOverItsRoom_andSummariesOfEveryExchangeWouldLeaveItOverTheAim() {
        ModelSpec model = TestModels.small();
        ContextWindowManager manager = new ContextWindowManager(model, ROOT, 20_000, null);
        // ten exchanges of one size, together a twentieth over the room; the repeated unit tokenizes about a tenth tighter than one copy of it
        ConversationContext many = exchanges(model, 10, (int)((manager.effectiveLimit() + manager.effectiveLimit() / 10 / 2) / 10 * 1.1));
        TokenLedger estimate = manager.estimate(many);
        int room = manager.historyLimit(estimate);
        int aim = manager.aim(estimate);
        assertTrue(ContextWindowManager.history(estimate) > room, "fixture: ten exchanges are over the room of " + room + " at " + ContextWindowManager.history(estimate));
        assertFalse(manager.needsCompaction(many, estimate), "fixture: and without the newest of them within it, so no compaction starts yet");
        assertTrue(10 * ContextWindowManager.SUMMARY_TOKENS > aim, "fixture: ten summaries are over the aim of " + aim);
        assertTrue(manager.wholeHistorySummaryExpected(many, estimate), "the steps before AGGRESSIVE cannot reach the aim, so its summary is expected");
        ConversationContext few = exchanges(model, 2, 12_000);
        estimate = manager.estimate(few);
        assertTrue(ContextWindowManager.history(estimate) > room, "fixture: two large exchanges are over the room too, at " + ContextWindowManager.history(estimate));
        assertFalse(manager.wholeHistorySummaryExpected(few, estimate), "two summaries reach the aim, so no summary of the whole history is expected");
        ConversationContext under = exchanges(model, 10, 1_200);
        estimate = manager.estimate(under);
        assertTrue(ContextWindowManager.history(estimate) <= room, "fixture: ten small exchanges are within the room, at " + ContextWindowManager.history(estimate));
        assertTrue(10 * ContextWindowManager.SUMMARY_TOKENS > aim);
        assertFalse(manager.wholeHistorySummaryExpected(under, estimate), "a history within its room starts no compaction at the next call");
        many.setCompactable(false);
        assertFalse(manager.wholeHistorySummaryExpected(many, manager.estimate(many)), "a conversation that is never compacted has no summary to expect");
    }

    @Test
    void theRequestIsTheConversationAsItWasSent_thenOneMessageNoStoredPrefixEndsOn() {
        ModelSpec model = TestModels.small();
        ConversationContext sent = sent(model);
        sent.setCacheTurns(true);
        GenericContentFormatter formatter = new GenericContentFormatter();
        List<ProcessedMessageData> turnsSent = sent.render(formatter, false).turns();
        ConversationContext request = LLMContextCompactor.summaryAheadRequest(sent);
        assertEquals(5, sent.getMessages().size(), "the conversation sent is left as it was");
        assertEquals(turnsSent, sent.render(formatter, false).turns());
        List<ProcessedMessageData> turnsAsked = request.render(formatter, false).turns();
        assertEquals(6, turnsAsked.size(), "one message is added");
        assertEquals(turnsSent, turnsAsked.subList(0, 5), "everything the call sent opens the request, turn for turn, the reply instructions of its last turn included");
        OutgoingMessage<?> asking = request.getLastOutgoingMessage();
        assertSame(request.getMessages().getLast(), asking);
        assertEquals("user", asking.getRole());
        assertEquals(LLMContextCompactor.SUMMARY_AHEAD_REQUEST, ModelText.render(asking), "the added message is the request for the summary and nothing else");
        assertSame(StringResponseHandler.instance, asking.getResponseHandler(), "the answer is plain text");
        assertNull(asking.getRequestedOutputTokens());
        assertEquals(OutputDeclaration.of(OutputSize.STANDARD), request.getOutputDeclaration(), "a summary declares a STANDARD answer");
        assertEquals(Depth.STANDARD, request.resolveDepth(), "at the depth the conversation runs at, so the stored prefix holds");
        assertEquals(Cacheability.NEVER, asking.getCacheability());
        List<Boolean> carriers = Collections.nCopies(6, true);
        assertEquals(CacheBreakpointPlacement.turns(turnsSent, carriers.subList(0, 5), 4, 1), CacheBreakpointPlacement.turns(turnsAsked, carriers, 4, 1),
                "the request names the stored prefixes the call named, the last of them the end of the conversation sent, and stores none of its own");
    }

    @Test
    void theRequestWaitsForTheDelayFromTheStartOfTheCall_andIsNotMadeForACallAnsweredOrFailedBeforeThen() throws Exception {
        Instant start = Instant.parse("2026-12-29T10:00:00Z");
        assertEquals(SummaryAhead.DELAY, SummaryAhead.remaining(null, start), "a call that has not started has the whole delay ahead of it");
        assertEquals(SummaryAhead.DELAY, SummaryAhead.remaining(start, start));
        assertEquals(Duration.ofMillis(500), SummaryAhead.remaining(start, start.plus(SummaryAhead.DELAY).minusMillis(500)));
        assertFalse(SummaryAhead.remaining(start, start.plus(SummaryAhead.DELAY)).isPositive(), "the delay has passed: the request may go");
        ModelSpec model = TestModels.small();
        ConversationContext sent = sent(model);
        AnsweredAhead ahead = new AnsweredAhead();
        JobHandle<String> call = handle(sent, model);
        ask(ahead, call, sent, model);
        assertEquals(1, ahead.requests.size(), "the delay has passed since the call started and it is not answered: the summary is asked for");
        assertTrue(ahead.covers(oneRoundLater(sent)));
        AnsweredAhead early = new AnsweredAhead();
        early.started = Instant.now();
        JobHandle<String> answered = handle(sent, model);
        answered.asFuture().complete("ANSWER");
        ask(early, answered, sent, model);
        assertTrue(early.requests.isEmpty(), "a call answered before the delay has passed is followed by no request");
        assertFalse(early.covers(oneRoundLater(sent)));
        JobHandle<String> failed = handle(sent, model);
        failed.asFuture().completeExceptionally(new IllegalStateException("the call failed"));
        ask(early, failed, sent, model);
        assertTrue(early.requests.isEmpty(), "nor is a call that failed");
        AnsweredAhead late = new AnsweredAhead();
        JobHandle<String> done = handle(sent, model);
        done.asFuture().complete("ANSWER");
        ask(late, done, sent, model);
        assertTrue(late.requests.isEmpty(), "a call already answered when the delay has passed is followed by no request either");
    }

    @Test
    void aRequestThatDoesNotFitTheModelIsNotMade() throws Exception {
        ModelSpec model = TestModels.small();
        ConversationContext sent = exchanges(model, 1, model.getMaxContextTokens());
        assertFalse(LLMContextCompactor.fits(LLMContextCompactor.summaryAheadRequest(sent), model), "fixture: the conversation with room for a summary is over the model's context");
        AnsweredAhead ahead = new AnsweredAhead();
        ask(ahead, handle(sent, model), sent, model);
        assertTrue(ahead.requests.isEmpty());
    }

    @Test
    void theSummaryIsForTheConversationSentWithTheModelsReplyAdded_andForNoOther() throws Exception {
        ModelSpec model = TestModels.small();
        ConversationContext sent = sent(model);
        AnsweredAhead ahead = new AnsweredAhead();
        assertFalse(ahead.covers(oneRoundLater(sent)), "nothing was asked for yet");
        ask(ahead, handle(sent, model), sent, model);
        ConversationContext later = oneRoundLater(sent);
        assertTrue(ahead.covers(later));
        assertEquals(AHEAD, ahead.summaryFor(later));
        assertFalse(ahead.covers(sent), "the conversation as it was sent holds no reply: it is the call asked again");
        assertNull(ahead.summaryFor(sent));
        ConversationContext twoLater = oneRoundLater(later);
        assertFalse(ahead.covers(twoLater), "two turns of the model later the summary no longer stands before the newest exchange");
        assertNull(ahead.summaryFor(twoLater));
        ahead.drop();
        assertFalse(ahead.covers(later), "a dropped summary covers nothing");
        assertNull(ahead.summaryFor(later));
    }

    @Test
    void theCompactionTakesTheSummaryAskedAhead_goesStraightToAggressive_andAsksNoModel() throws Exception {
        ModelSpec model = TestModels.small();
        ConversationContext sent = sent(model);
        AnsweredAhead ahead = new AnsweredAhead();
        ask(ahead, handle(sent, model), sent, model);
        ConversationContext later = oneRoundLater(sent);
        List<Message> before = List.copyOf(later.getMessages());
        AskingCompactor compactor = new AskingCompactor();
        compactor.setOwnModel(model, later.copy());
        compactor.setSummaryAhead(ahead);
        compactor.compact(later, CompactionLevel.AGGRESSIVE);
        assertEquals(0, compactor.asked, "the conversation's model is not asked again");
        List<Message> after = later.getMessages();
        assertEquals(3, after.size(), "one summary, then the newest exchange");
        assertTrue(after.get(0).getRawContent().contains(AHEAD), "the history is the summary asked for ahead");
        assertSame(before.get(5), after.get(1), "the model's reply to the call the summary was asked with stays as it is");
        assertSame(before.get(6), after.get(2), "and so does what answers it");
        // the walk: a manager given the summary runs neither LIGHT nor the summaries of exchanges
        RecordingCompactor steps = new RecordingCompactor(CompactionLevel.AGGRESSIVE);
        ManagedWindow manager = new ManagedWindow(model, steps);
        ConversationContext long1 = exchangesPastTheTrigger(manager, model);
        AnsweredAhead forLong = new AnsweredAhead();
        ConversationContext longSent = long1.copy();
        longSent.getMessages().subList(longSent.getMessages().size() - 2, longSent.getMessages().size()).clear();
        ask(forLong, handle(longSent, model), longSent, model);
        manager.setSummaryAhead(forLong);
        manager.ensureFits(long1, manager.estimate(long1));
        assertEquals("AGGRESSIVE", steps.steps.getFirst(), "the steps before AGGRESSIVE are not run to find out again that they do not reach the aim: " + steps.steps);
        RecordingCompactor without = new RecordingCompactor(CompactionLevel.AGGRESSIVE);
        ManagedWindow plain = new ManagedWindow(model, without);
        ConversationContext long2 = exchangesPastTheTrigger(plain, model);
        plain.setSummaryAhead(new AnsweredAhead());
        plain.ensureFits(long2, plain.estimate(long2));
        assertEquals("LIGHT", without.steps.getFirst(), "a manager whose summary covers no state of the conversation walks every step, as one given none");
    }

    /** Twelve exchanges of one size, together over the point a compaction starts at. */
    private static ConversationContext exchangesPastTheTrigger(ContextWindowManager manager, ModelSpec model) {
        ConversationContext context = exchanges(model, 12, (int)((manager.effectiveLimit() + manager.effectiveLimit() / 10) / 12 * 1.15));
        assertTrue(manager.needsCompaction(context, manager.estimate(context)), "fixture: past the trigger");
        return context;
    }

    @Test
    void aFailedOrBlankSummaryLeavesTheCompactionToAskForItsOwn() throws Exception {
        ModelSpec model = TestModels.small();
        ConversationContext sent = sent(model);
        AnsweredAhead failing = new AnsweredAhead();
        failing.failure = new IllegalStateException("the summary job failed");
        ask(failing, handle(sent, model), sent, model);
        ConversationContext later = oneRoundLater(sent);
        AskingCompactor compactor = new AskingCompactor();
        compactor.setOwnModel(model, later.copy());
        compactor.setSummaryAhead(failing);
        compactor.compact(later, CompactionLevel.AGGRESSIVE);
        assertEquals(1, compactor.asked, "the compaction asks the conversation's model itself");
        assertTrue(later.getMessages().getFirst().getRawContent().contains(OWN));
        assertFalse(failing.covers(oneRoundLater(sent)), "and the failed summary covers nothing from then on");
        AnsweredAhead blank = new AnsweredAhead();
        blank.answer = "  ";
        ask(blank, handle(sent, model), sent, model);
        ConversationContext again = oneRoundLater(sent);
        assertNull(blank.summaryFor(again), "a blank summary is no summary");
        assertFalse(blank.covers(again));
    }

    @Test
    void aDroppedRequestStillRunningIsCancelled() throws Exception {
        ModelSpec model = TestModels.small();
        ConversationContext sent = sent(model);
        List<String> cancelled = new ArrayList<>();
        SummaryAhead ahead = new SummaryAhead(ROOT) {
            @Override
            protected Instant startedAt(JobHandle<?> call) {
                return Instant.now().minus(DELAY);
            }

            @Override
            protected JobHandle<String> submit(ConversationContext request, ModelSpec spec) {
                return new JobHandle<>(new JobContext<>(new OwnModelSummaryJob(ROOT, request, spec), "tester", Duration.ofMinutes(1), new JobRequirements())) {
                    @Override
                    public boolean cancel(String reason) {
                        cancelled.add(reason);
                        return true;
                    }
                };
            }
        };
        ask(ahead, handle(sent, model), sent, model);
        ahead.drop();
        assertEquals(1, cancelled.size(), "a request still running when it is dropped is cancelled");
        assertFalse(ahead.covers(oneRoundLater(sent)));
    }
}
