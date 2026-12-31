/*
 * Copyright 2024-present Redouble AI, Inc. Authors
 *
 * Licensed under the Apache-2.0 license (https://www.apache.org/licenses/LICENSE-2.0).
 */

package ai.redouble.nucleo.tools.thinking;

import ai.redouble.nucleo.events.*;
import ai.redouble.nucleo.harness.*;
import ai.redouble.nucleo.harness.conversation.*;
import ai.redouble.nucleo.harness.conversation.compaction.*;
import ai.redouble.nucleo.harness.errors.retry.*;
import ai.redouble.nucleo.harness.models.*;
import ai.redouble.nucleo.harness.observability.*;
import ai.redouble.nucleo.tools.*;
import org.junit.jupiter.api.*;

import java.time.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.function.*;

import static org.junit.jupiter.api.Assertions.*;

/**
 * The compaction a pre-flight overflow forces respects the conversation's own flag: a
 * conversation marked non-compactable is never summarized and fails with
 * {@link NonCompactableContextException}, naming the estimate and the window, before any
 * summary call is made; a conversation that never resolved a model has nothing to account
 * under and is refused as a programming error. The retry around it compacts once and calls
 * again, turns a second overflow into {@link ContextOverflowException} with the refusal as its
 * cause, and lets any other failure through as it came. The per-turn check leaves a
 * conversation under the trigger, or one with no model to account under, as it is, and warns
 * the user at every turn whose input is at or past 80% of the effective limit, whether the
 * conversation may be compacted or not.
 *
 * @author Andrey Santrosyan
 * @since 0.1 (2026-10-12)
 */
class ForcedCompactionTest {

    @BeforeAll
    static void boot() {
        // the per-turn check publishes its warning on the dispatcher's bus
        JobDispatcher.getInstance().start();
    }

    private static class ProbeThinker extends AbstractThinker<VoidThinkerInput, VoidThinkerOutput> {
        ProbeThinker() {
            this(new ThinkerDeclaration(Grade.SMALL, OutputSize.COMPACT));
        }

        ProbeThinker(ThinkerDeclaration declaration) {
            super(Job.workflow("forced-compaction-test", "forced-compaction-test"), declaration);
        }

        @Override
        protected List<Class<? extends Tool>> declareDefaultTools() {
            return List.of();
        }

        @Override
        public Depth getDepth() {
            return Depth.STANDARD;
        }

        @Override
        protected void runThinkingLoop(ConversationContext conversation, JobContext<VoidThinkerOutput> context) {
        }

        @Override
        protected VoidThinkerOutput getResult() {
            return null;
        }
    }

    @Test
    void aNonCompactableConversationIsRefusedBeforeAnythingIsSummarized() {
        ModelSpec model = TestModels.small();
        ConversationContext conversation = TestModels.conversation(model);
        OutgoingMessage<String> message = new OutgoingMessage<>(StringResponseHandler.instance);
        message.setRole("user");
        message.addText("the whole case file ".repeat(200));
        conversation.getMessages().add(message);
        conversation.setCompactable(false);
        NonCompactableContextException refusal = assertThrows(NonCompactableContextException.class,
                () -> new ProbeThinker().forceCompaction(conversation, null),
                "the owner said no compaction; the runtime does not override that");
        assertEquals(model.estimate(conversation).inputTokens(), refusal.getEstimatedTokens(), "the refusal carries the estimate");
        assertEquals(model.getMaxContextTokens(), refusal.getMaxContextTokens(), "and the window");
        assertTrue(refusal.getMessage().contains(model.getId()), "and names the model: " + refusal.getMessage());
        assertTrue(refusal.getLLMMessage().contains("may not be compacted"), "the model is told why nothing shrank: " + refusal.getLLMMessage());
        assertFalse(refusal.isCorrectable(), "no retry with other parameters helps");
        assertEquals(1, conversation.getMessages().size(), "nothing was summarized");
    }

    /** A thinker whose forced compaction is a stand-in: it hands back the conversation it was given, shrunk by one message. */
    private static final class CompactingProbe extends ProbeThinker {
        int forced;

        @Override
        protected ConversationContext forceCompaction(ConversationContext conversation, JobContext<?> context) {
            forced++;
            conversation.getMessages().removeFirst();
            return conversation;
        }
    }

    private static ConversationContext twoTurns(ModelSpec model) {
        ConversationContext conversation = TestModels.conversation(model);
        for (String text : List.of("first", "second")) {
            OutgoingMessage<String> message = new OutgoingMessage<>(StringResponseHandler.instance);
            message.setRole("user");
            message.addText(text);
            conversation.getMessages().add(message);
        }
        return conversation;
    }

    @Test
    void aPreFlightOverflowIsCompactedOnceAndRetried_aSecondOverflowIsTheOverflowRefusal() throws Exception {
        CompactingProbe thinker = new CompactingProbe();
        JobContext<VoidThinkerOutput> context = new JobContext<>(thinker, "tester", java.time.Duration.ofMinutes(1), new JobRequirements());
        TokenEstimateExceedsLimitException first = new TokenEstimateExceedsLimitException(10_000, 8_000, "small-model");
        ConversationContext conversation = twoTurns(TestModels.small());
        AbstractThinker.CompactedReply<String> reply = thinker.compactAndRetry(first, conversation, context, compacted -> "answered");
        assertEquals(1, thinker.forced, "compacted once");
        assertSame(conversation, reply.conversation(), "the loop continues on the compacted conversation");
        assertEquals(1, reply.conversation().getMessages().size());
        assertEquals("answered", reply.response(), "and the retried call's answer is the reply");
        TokenEstimateExceedsLimitException again = new TokenEstimateExceedsLimitException(9_000, 8_000, "small-model");
        ContextOverflowException overflow = assertThrows(ContextOverflowException.class,
                () -> thinker.compactAndRetry(first, twoTurns(TestModels.small()), context, compacted -> {
                    throw new java.util.concurrent.ExecutionException(again);
                }), "a second overflow ends the run: the conversation cannot fit");
        assertSame(again, overflow.getCause(), "with the pre-flight refusal as its cause");
        IllegalStateException other = new IllegalStateException("provider down");
        java.util.concurrent.ExecutionException propagated = assertThrows(java.util.concurrent.ExecutionException.class,
                () -> thinker.compactAndRetry(first, twoTurns(TestModels.small()), context, compacted -> {
                    throw new java.util.concurrent.ExecutionException(other);
                }), "any other failure of the retry propagates as it came");
        assertSame(other, propagated.getCause());
    }

    @Test
    void thePerTurnCheckLeavesASmallConversationAlone_andOneWithNoModelToAccountUnder() throws Exception {
        ProbeThinker thinker = new ProbeThinker();
        ConversationContext small = twoTurns(TestModels.small());
        assertSame(small, thinker.performCompactionLoop(small, null, 1), "under the trigger nothing happens, and the context is not even consulted");
        assertEquals(2, small.getMessages().size());
        ConversationContext unresolved = new ConversationContext();
        assertSame(unresolved, thinker.performCompactionLoop(unresolved, null, 1), "no model resolved and no prior: nothing to account under, returned as it is");
    }

    /** A one-turn conversation whose estimated input sits at the given share of the manager's effective limit. */
    private static ConversationContext conversationAt(ModelSpec model, ContextWindowManager manager, double share) {
        String unit = "The quick brown fox jumps over the lazy dog. ";
        int unitTokens = model.tokenCounter().countTokens(unit);
        int target = (int)(manager.effectiveLimit() * share);
        int measured = model.estimate(oneTurn(model, unit.repeat(target / unitTokens + 1))).inputTokens();
        // the repeated unit tokenizes a little tighter than one copy of it, so size by the measured ratio
        return oneTurn(model, unit.repeat((int)((long)target * target / measured) / unitTokens + 1));
    }

    /** Asks no model: records the requests, lets the call it was asked beside be answered, and counts what the thinker does with it. */
    private static final class RecordingAhead extends SummaryAhead {
        final List<ConversationContext> requests = new ArrayList<>();
        int asks;
        int drops;
        JobHandle<String> answering;

        RecordingAhead(Identifiable parent) {
            super(parent);
        }

        @Override
        public void askWhile(JobHandle<?> call, ConversationContext sent, ModelSpec model) throws InterruptedException {
            asks++;
            super.askWhile(call, sent, model);
        }

        @Override
        protected Instant startedAt(JobHandle<?> call) {
            return Instant.now().minus(DELAY);
        }

        @Override
        protected JobHandle<String> submit(ConversationContext request, ModelSpec model) {
            requests.add(request);
            answering.asFuture().complete("ANSWER");
            return call(request);
        }

        @Override
        public void drop() {
            drops++;
            super.drop();
        }
    }

    /** A thinker whose summary ahead is the recording one. */
    private static final class AheadProbe extends ProbeThinker {
        // no initializer: the thinker's constructor asks for it before this class's fields are set
        RecordingAhead ahead;

        AheadProbe() {
        }

        AheadProbe(ThinkerDeclaration declaration) {
            super(declaration);
        }

        @Override
        protected SummaryAhead newSummaryAhead() {
            ahead = new RecordingAhead(this);
            return ahead;
        }
    }

    private static JobHandle<String> call(ConversationContext conversation) {
        return new JobHandle<>(new JobContext<>(new LLMCall<String>(Job.workflow("forced-compaction-test", "call"), conversation), "tester", Duration.ofMinutes(1), new JobRequirements()));
    }

    /** A question and the given number of exchanges, each a call of a tool and a result of about the given size. */
    private static ConversationContext exchanges(ModelSpec model, int count, int each) {
        ConversationContext conversation = oneTurn(model, "the question");
        conversation.setDepth(Depth.STANDARD);
        String unit = "The quick brown fox jumps over the lazy dog. ";
        int unitTokens = model.tokenCounter().countTokens(unit);
        for (int i = 1; i <= count; i++) {
            IncomingMessage<String> turn = new IncomingMessage<>(StringResponseHandler.instance);
            turn.setContentBlocks(List.of(new ContentBlocks.TextBlock("looking"), new ContentBlocks.ToolUseBlock("E" + i, "read", "{}")));
            turn.overwriteRawContent("looking");
            conversation.getMessages().add(turn);
            OutgoingMessage<String> results = new OutgoingMessage<>(StringResponseHandler.instance);
            results.setRole("user");
            results.addToolResult("E" + i, unit.repeat(each / unitTokens + 1), false);
            conversation.getMessages().add(results);
        }
        return conversation;
    }

    /**
     * The turn before a compaction that needs the whole history in one summary asks for that
     * summary while the model answers; a turn that expects no such compaction asks for
     * none, and drops what an earlier turn asked for; and the run drops it when it ends.
     */
    @Test
    void theTurnBeforeACompactionThatNeedsOneSummaryOfTheHistoryAsksForIt_andWhatIsNotUsedIsDropped() throws Exception {
        ModelSpec model = TestModels.small();
        AheadProbe thinker = new AheadProbe();
        thinker.setComfortContextTokens(20_000);
        ContextWindowManager manager = new ContextWindowManager(model, thinker, 20_000, null);
        JobContext<VoidThinkerOutput> context = new JobContext<>(thinker, "tester", Duration.ofMinutes(1), new JobRequirements());
        // ten exchanges, together about half an exchange over the room of 20,000; the repeated unit tokenizes about a tenth tighter than one copy of it
        ConversationContext over = exchanges(model, 10, 2_310);
        assertFalse(manager.needsCompaction(over, manager.estimate(over)), "fixture: no compaction starts at this turn");
        assertTrue(manager.wholeHistorySummaryExpected(over, manager.estimate(over)), "fixture: the next one needs the whole history in one summary");
        assertSame(over, thinker.performCompactionLoop(over, context, 1));
        JobHandle<String> call = call(over);
        thinker.ahead.answering = call;
        assertEquals("ANSWER", thinker.answered(() -> call, over), "the loop gets the call's answer");
        assertEquals(1, thinker.ahead.requests.size(), "and the summary was asked for while the call ran");
        assertEquals(over.getMessages().size() + 1, thinker.ahead.requests.getFirst().getMessages().size(), "of the conversation that call sent");
        JobHandle<String> again = call(over);
        again.asFuture().complete("ANSWER");
        thinker.answered(() -> again, over);
        assertEquals(1, thinker.ahead.asks, "a call made without a new check of the conversation asks for nothing");
        ConversationContext under = exchanges(model, 10, 1_200);
        assertFalse(manager.wholeHistorySummaryExpected(under, manager.estimate(under)), "fixture: a history within its room expects no such compaction");
        int drops = thinker.ahead.drops;
        assertSame(under, thinker.performCompactionLoop(under, context, 2));
        assertTrue(thinker.ahead.drops > drops, "a round that needs no compaction drops the summary asked for before it");
        JobHandle<String> plain = call(under);
        plain.asFuture().complete("ANSWER");
        thinker.answered(() -> plain, under);
        assertEquals(1, thinker.ahead.asks, "and its call asks for none");
        thinker.performCompactionLoop(over, context, 3);
        JobHandle<String> last = call(over);
        thinker.ahead.answering = last;
        thinker.answered(() -> last, over);
        assertEquals(2, thinker.ahead.requests.size());
        drops = thinker.ahead.drops;
        thinker.execute(context);
        assertTrue(thinker.ahead.drops > drops, "a run that ends drops the summary it asked for and did not use");
    }

    /**
     * A thinker told not to ask for the summary ahead asks for none at a turn where another
     * would, whether it was told by its setter or by its declaration; a declaration that
     * does not say leaves it asking.
     */
    @Test
    void aThinkerToldNotToAskAheadAsksForNoSummary_bySetterOrByDeclaration() throws Exception {
        ModelSpec model = TestModels.small();
        ContextWindowManager manager = new ContextWindowManager(model, new AheadProbe(), 20_000, null);
        ConversationContext over = exchanges(model, 10, 2_310);
        assertTrue(manager.wholeHistorySummaryExpected(over, manager.estimate(over)), "fixture: the next compaction needs the whole history in one summary");
        AheadProbe told = new AheadProbe();
        told.setComfortContextTokens(20_000);
        told.setSummaryAhead(false);
        assertEquals(0, asksAt(told, over), "a thinker told by its setter asks for none");
        ThinkerDeclaration declaration = new ThinkerDeclaration(Grade.SMALL, OutputSize.COMPACT);
        assertNull(declaration.getSummaryAhead(), "a declaration that does not say holds no value");
        declaration.setSummaryAhead(false);
        AheadProbe declared = new AheadProbe(declaration);
        declared.setComfortContextTokens(20_000);
        assertEquals(0, asksAt(declared, over), "a thinker told by its declaration asks for none");
        AheadProbe silent = new AheadProbe(new ThinkerDeclaration(Grade.SMALL, OutputSize.COMPACT));
        silent.setComfortContextTokens(20_000);
        assertEquals(1, asksAt(silent, over), "and one that was told nothing asks");
    }

    /** How many times the thinker turns to its summary ahead at one turn that sends the given conversation. */
    private static int asksAt(AheadProbe thinker, ConversationContext conversation) throws Exception {
        JobContext<VoidThinkerOutput> context = new JobContext<>(thinker, "tester", Duration.ofMinutes(1), new JobRequirements());
        thinker.performCompactionLoop(conversation, context, 1);
        JobHandle<String> call = call(conversation);
        call.asFuture().complete("ANSWER");
        thinker.answered(() -> call, conversation);
        return thinker.ahead.asks;
    }

    private static ConversationContext oneTurn(ModelSpec model, String text) {
        ConversationContext conversation = TestModels.conversation(model);
        OutgoingMessage<String> message = new OutgoingMessage<>(StringResponseHandler.instance);
        message.setRole("user");
        message.addText(text);
        conversation.getMessages().add(message);
        return conversation;
    }

    @Test
    void thePerTurnCheckWarnsAt80PercentOfTheEffectiveLimit_compactableOrNot() throws Exception {
        ModelSpec model = TestModels.small();
        ProbeThinker thinker = new ProbeThinker();
        ContextWindowManager manager = new ContextWindowManager(model, thinker, null, null);
        ConversationContext compactable = conversationAt(model, manager, 0.86);
        ConversationContext pinned = conversationAt(model, manager, 0.86);
        pinned.setCompactable(false);
        for (ConversationContext conversation : List.of(compactable, pinned)) {
            double usage = manager.getUsagePercentage(model.estimate(conversation));
            assertTrue(usage >= 0.80 && usage < ContextWindowManager.DEFAULT_COMPACTION_TRIGGER,
                    "fixture: past the warning line and under the trigger, measured " + usage);
        }
        List<UserNotificationEvent> alerts = new CopyOnWriteArrayList<>();
        MessageBus.Subscription subscription = JobDispatcher.getInstance().subscribe(new JobObserver<UserNotificationEvent>() {
            @Override
            public Predicate<UserNotificationEvent> getPredicate() {
                return event -> "Context Window Alert".equals(event.title());
            }

            @Override
            public void observe(UserNotificationEvent event) {
                alerts.add(event);
            }
        }, UserNotificationEvent.class);
        try {
            JobContext<VoidThinkerOutput> context = new JobContext<>(thinker, "tester", Duration.ofMinutes(1), new JobRequirements());
            assertSame(compactable, thinker.performCompactionLoop(compactable, context, 1), "under the trigger, nothing is compacted");
            assertSame(pinned, thinker.performCompactionLoop(pinned, context, 2), "and a non-compactable conversation is never compacted");
            assertEquals(1, compactable.getMessages().size());
            assertEquals(1, pinned.getMessages().size());
            // the bus delivers on its own threads
            for (int waited = 0; alerts.size() < 2 && waited < 100; waited++) {
                Thread.sleep(50);
            }
            assertEquals(2, alerts.size(), "one warning per check at or past 80%, whether the conversation may be compacted or not");
            for (UserNotificationEvent alert : alerts) {
                assertEquals(UserNotificationEvent.Severity.WARNING, alert.getSeverity(), "the window alert is a warning");
                assertTrue(alert.message().contains("% of context window"), "and names the share of the window: " + alert.message());
            }
        }
        finally {
            subscription.unsubscribe();
        }
    }

    @Test
    void aConversationThatNeverResolvedAModelCannotBeForciblyCompacted() {
        ConversationContext conversation = new ConversationContext();
        assertThrows(IllegalStateException.class, () -> new ProbeThinker().forceCompaction(conversation, null),
                "there is no spec to account tokens under");
    }
}
