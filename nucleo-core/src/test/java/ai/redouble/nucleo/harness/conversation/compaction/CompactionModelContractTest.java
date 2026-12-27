/*
 * Copyright 2024-present Redouble AI, Inc. Authors
 *
 * Licensed under the Apache-2.0 license (https://www.apache.org/licenses/LICENSE-2.0).
 */

package ai.redouble.nucleo.harness.conversation.compaction;

import ai.redouble.nucleo.harness.*;
import ai.redouble.nucleo.harness.conversation.*;
import ai.redouble.nucleo.harness.errors.*;
import ai.redouble.nucleo.harness.llm.*;
import ai.redouble.nucleo.harness.models.*;
import ai.redouble.nucleo.harness.tokens.*;
import org.junit.jupiter.api.*;

import java.util.*;

import static ai.redouble.nucleo.harness.conversation.compaction.CompactionContractTest.*;
import static org.junit.jupiter.api.Assertions.*;

/**
 * Which model writes a compaction summary, and what it reads.
 * <ul>
 *   <li>Every summary job of a compactor declares the compactor's window to the picker, and a
 *       compactor given none declares none. The window manager's compactor declares the
 *       manager's effective limit: the comfort window, or the model's context window when
 *       that is smaller.</li>
 *   <li>The one summary of the whole history, at AGGRESSIVE and MAXIMUM, is asked of the
 *       conversation's own model: the request is the conversation as it stood before
 *       compaction began, every message at its full length, with the request for a summary
 *       added to the turn about to be sent, answered as plain text and sized as a summary.
 *       The anchor exchange keeps its own summary at the compactor's grade.
 *       Neither the conversation being compacted nor the copy the compactor was given is
 *       changed by the asking.</li>
 *   <li>A request that does not fit the own model's context window is not sent: the summary
 *       is then written at the compactor's grade from the shortened history, as it is by a
 *       compactor that was given no own model.</li>
 *   <li>A failed or empty own-model summary is a failed summary like any other: AGGRESSIVE
 *       keeps the originals, MAXIMUM propagates.</li>
 *   <li>A copy of a conversation reads the same to a model and shares nothing a compaction
 *       rewrites.</li>
 * </ul>
 * The model seams are overridden, so what is asserted is what is asked and of whom, never a
 * model's answer.
 *
 * @author Andrey Santrosyan
 * @since 0.1.6 (2026-11-30)
 */
class CompactionModelContractTest {

    private static final String OWN = "OWN-MODEL-SUMMARY";
    private static final String GRADE = "GRADE-MODEL-SUMMARY";
    private static final Identifiable ROOT = Job.workflow("compaction-model-test", "compaction-model-test");

    /** Compactor that records what the own model was asked and whether the grade's model was. */
    static class AskingCompactor extends LLMContextCompactor {
        ConversationContext asked;
        ModelSpec askedOf;
        String ownAnswer = OWN;
        /** The prompt the grade's model was given for the summary of the whole history, or null when it was not asked for one. */
        String gradePrompt;

        AskingCompactor() {
            super(ROOT);
        }

        @Override
        String askOwnModel(ConversationContext request, ModelSpec model) {
            asked = request;
            askedOf = model;
            return ownAnswer;
        }

        @Override
        Map<CompactionTask, String> runSummaries(List<CompactionTask> tasks, List<Message> messages) {
            Map<CompactionTask, String> results = new LinkedHashMap<>();
            for (CompactionTask task : tasks) {
                results.put(task, GRADE);
            }
            return results;
        }

        @Override
        String summarize(SummaryPrompt prompt, CompactionType type) {
            // the anchor exchange is summarized on its own, at the compactor's grade, whoever writes the history's summary
            if (type == CompactionType.AGGRESSIVE_SUMMARY) {
                gradePrompt = prompt.whole();
            }
            return GRADE;
        }
    }

    /** The tool loop of {@link CompactionContractTest}, with the depth a thinker's conversation is stamped with. */
    private static ConversationContext conversation(ModelSpec model) {
        ConversationContext context = TestModels.conversation(model);
        context.setDepth(Depth.STANDARD);
        context.getMessages().add(user("USER-QUESTION", false));
        context.getMessages().add(assistantCalling("looking", true, "A"));
        context.getMessages().add(results(true, "A"));
        context.getMessages().add(assistantCalling("looking further", true, "B"));
        context.getMessages().add(results(true, "B"));
        context.getMessages().add(assistant("ASSISTANT-ANSWER", false));
        context.getMessages().add(user("FOLLOW-UP", false));
        context.getMessages().add(assistantCalling("checking", true, "C"));
        context.getMessages().add(results(true, "C"));
        return context;
    }

    private static LLMContextCompactor.SummaryTask task() {
        return new LLMContextCompactor.SummaryTask(new SummaryPrompt("PROMPT", List.of(), ""), LLMContextCompactor.CompactionType.AGGRESSIVE_SUMMARY);
    }

    @Test
    void everySummaryJobDeclaresTheCompactorsWindow_andNoneWhenTheCompactorHasNone() {
        LLMContextCompactor declaring = new LLMContextCompactor(ROOT);
        declaring.setDeclaredWindow(700_000);
        assertEquals(700_000, declaring.newJob(task(), List.of(), List.of()).getRequirements().getModelBindings().getFirst().getContextWindow(),
                "the picker is asked for an entry as large as the conversation being compacted may grow");
        assertNull(new LLMContextCompactor(ROOT).newJob(task(), List.of(), List.of()).getRequirements().getModelBindings().getFirst().getContextWindow(),
                "a compactor given no window asks for the grade's first entry, as before");
    }

    @Test
    void theWindowManagersCompactorDeclaresTheEffectiveLimit() {
        ModelSpec model = TestModels.small();
        ConversationContext context = conversation(model);
        int comfort = model.getMaxContextTokens() - 1;
        LLMContextCompactor within = (LLMContextCompactor) new ContextWindowManager(model, ROOT, comfort, null).newCompactor(context.copy());
        assertEquals(comfort, within.newJob(task(), List.of(), List.of()).getRequirements().getModelBindings().getFirst().getContextWindow(),
                "a comfort window inside the model's context is the window the conversation may grow to");
        LLMContextCompactor beyond = (LLMContextCompactor) new ContextWindowManager(model, ROOT, model.getMaxContextTokens() + 1, null).newCompactor(context.copy());
        assertEquals(model.getMaxContextTokens(), beyond.newJob(task(), List.of(), List.of()).getRequirements().getModelBindings().getFirst().getContextWindow(),
                "a comfort window past the model's context is cut to what the model holds");
    }

    @Test
    void theSummaryOfTheWholeHistoryIsAskedOfTheConversationsOwnModel_atFullLength() {
        ModelSpec model = TestModels.small();
        ConversationContext context = conversation(model);
        ConversationContext uncompacted = context.copy();
        List<Message> before = List.copyOf(context.getMessages());
        String payload = ((OutgoingMessage<?>) before.get(2)).getContentBlocks().getFirst() instanceof ContentBlocks.ToolResultBlock result ? result.resultJson() : null;
        assertTrue(payload.length() > 500, "the fixture's tool result is longer than the clip of the shortened-history prompt");
        AskingCompactor compactor = new AskingCompactor();
        compactor.setOwnModel(model, uncompacted);
        compactor.compact(context, CompactionLevel.MAXIMUM);
        assertSame(model, compactor.askedOf, "the model the conversation runs on writes the summary");
        assertNull(compactor.gradePrompt, "and no model of the compactor's grade is asked for it");
        assertTrue(context.getMessages().getLast().getRawContent().contains(GRADE),
                "at MAXIMUM the anchor exchange is still summarized on its own at the compactor's grade");
        List<Message> asked = compactor.asked.getMessages();
        assertEquals(before.size(), asked.size(), "the request is the whole conversation, turn for turn");
        assertEquals(payload, ((ContentBlocks.ToolResultBlock) ((OutgoingMessage<?>) asked.get(2)).getContentBlocks().getFirst()).resultJson(),
                "a tool result is read at its full length");
        OutgoingMessage<?> last = compactor.asked.getLastOutgoingMessage();
        assertSame(asked.getLast(), last, "the request for a summary rides the turn about to be sent, after everything else");
        assertTrue(ModelText.render(last).endsWith(LLMContextCompactor.OWN_MODEL_SUMMARY_REQUEST), ModelText.render(last));
        assertSame(StringResponseHandler.instance, last.getResponseHandler(), "the answer is plain text");
        assertNull(last.getRequestedOutputTokens(), "the answer is sized as a summary, whatever the turn it rides on asked for");
        assertEquals(OutputDeclaration.of(OutputSize.STANDARD), compactor.asked.getOutputDeclaration(), "a summary declares a STANDARD answer");
        assertEquals(Depth.STANDARD, compactor.asked.resolveDepth(), "at the depth the conversation runs at, so the cached prefix holds");
        List<Message> after = context.getMessages();
        assertEquals(5, after.size(), "the three preserved messages, one summary, the recent exchange");
        assertSame(before.get(0), after.get(0));
        assertSame(before.get(5), after.get(1));
        assertSame(before.get(6), after.get(2));
        assertTrue(after.get(3).getRawContent().contains(OWN), "the conversation's history is the own model's summary");
        assertFalse(ModelText.render(after.get(4)).contains(LLMContextCompactor.OWN_MODEL_SUMMARY_REQUEST),
                "the request for a summary never enters the conversation being compacted");
        assertEquals(before.size(), uncompacted.getMessages().size(), "nor the copy the compactor was given, which a later rung reads again");
        assertFalse(ModelText.render(uncompacted.getMessages().getLast()).contains(LLMContextCompactor.OWN_MODEL_SUMMARY_REQUEST));
        LLMContextCompactor.requirePaired(after);
    }

    /** A reference says a type and an id, so every summary is asked to say with it what the artifact is and how it was obtained. */
    @Test
    void theInstructionOnReferencesAsksWhatEachKeptArtifactIsAndHowItWasObtained() {
        assertTrue(LLMContextCompactor.KEEP_REFERENCES.contains("say with each one in a few words what the artifact is and how it was obtained"),
                "a summary may keep a reference and drop the words that said what it names: " + LLMContextCompactor.KEEP_REFERENCES);
    }

    @Test
    void theRequestTellsTheModelToKeepArtifactReferences_andToCallNoTool() {
        assertTrue(LLMContextCompactor.OWN_MODEL_SUMMARY_REQUEST.contains(LLMContextCompactor.KEEP_REFERENCES),
                "the own model keeps references by the same instruction every summary carries");
        assertTrue(LLMContextCompactor.OWN_MODEL_SUMMARY_REQUEST.contains("Call no tool"), "the conversation still declares its tools");
    }

    @Test
    void aRequestTheOwnModelCannotHoldIsNotSent_theGradesModelSummarizesTheShortenedHistory() {
        ModelSpec model = TestModels.small();
        ConversationContext context = conversation(model);
        // an early exchange grown past what the model holds: 8 characters a token is far above any tokenizer's ratio
        context.getMessages().add(1, user("x ".repeat(model.getMaxContextTokens() * 4), true));
        AskingCompactor compactor = new AskingCompactor();
        compactor.setOwnModel(model, context.copy());
        compactor.compact(context, CompactionLevel.AGGRESSIVE);
        assertNull(compactor.asked, "a request larger than the own model's context window is never sent");
        assertNotNull(compactor.gradePrompt, "the summary is written at the compactor's grade from the history as it stands");
        assertTrue(context.getMessages().stream().anyMatch(message -> message.getRawContent() != null && message.getRawContent().contains(GRADE)));
    }

    @Test
    void aCompactorGivenNoOwnModelSummarizesAtItsGrade() {
        ConversationContext context = conversation(TestModels.small());
        AskingCompactor compactor = new AskingCompactor();
        compactor.compact(context, CompactionLevel.AGGRESSIVE);
        assertNull(compactor.asked);
        assertNotNull(compactor.gradePrompt, "a forced compaction of a conversation that overflowed its model asks the grade's model");
    }

    @Test
    void anEmptyOwnModelSummaryIsAFailedSummary_bestEffortBelowMaximumAndLoudAtIt() {
        ModelSpec model = TestModels.small();
        ConversationContext aggressive = conversation(model);
        List<Message> before = List.copyOf(aggressive.getMessages());
        AskingCompactor blank = new AskingCompactor();
        blank.ownAnswer = "  ";
        blank.setOwnModel(model, aggressive.copy());
        blank.compact(aggressive, CompactionLevel.AGGRESSIVE);
        assertEquals(before, aggressive.getMessages(), "below MAXIMUM the conversation is exactly as it arrived");
        assertNull(blank.gradePrompt, "a model that was asked and returned nothing is not papered over by a second model");
        ConversationContext maximum = conversation(model);
        AskingCompactor loud = new AskingCompactor();
        loud.ownAnswer = "";
        loud.setOwnModel(model, maximum.copy());
        UncorrectableRuntimeLLMException ex = assertThrows(UncorrectableRuntimeLLMException.class, () -> loud.compact(maximum, CompactionLevel.MAXIMUM));
        assertTrue(ex.getMessage().contains("returned no summary"), ex.getMessage());
    }

    @Test
    void theOwnModelsJobIsPinnedToThatModel_andSendsTheRequestItWasGiven() {
        ModelSpec model = TestModels.small();
        ConversationContext request = conversation(model).copy();
        OwnModelSummaryJob job = new OwnModelSummaryJob(ROOT, request, model);
        assertEquals(JobType.UTILITY, job.getJobType(), "a summary is the runtime's own utility work");
        assertEquals(java.time.Duration.ofMinutes(6), job.getTimeout(), "the hung-call guard of one LLM call");
        ModelBinding binding = job.getRequirements().getModelBindings().getFirst();
        assertTrue(binding.isPinned(), "no picker is asked: the conversation's model is the one that holds its history");
        assertSame(model, binding.getPinnedSpec());
        assertSame(request, binding.getConversation(), "the conversation sent is the one the compactor built");
        assertEquals(Depth.STANDARD, binding.getDepth(), "at the depth the conversation declares");
    }

    @Test
    void theLadderHandsItsCompactorACopyTakenBeforeAnythingWasShortened() throws Exception {
        ModelSpec model = TestModels.small();
        ConversationContext context = conversation(model);
        // a first message larger than the least a round is taken as, so that a comfort window of one token is passed by more than a round
        context.getMessages().addFirst(CompactionContractTest.user("The quick brown fox jumps over the lazy dog. ".repeat(ContextWindowManager.ROUND_FLOOR_TOKENS / 4), true));
        List<ConversationContext> handed = new ArrayList<>();
        // a comfort window of one token: the ladder runs, and every rung is futile
        ContextWindowManager manager = new ContextWindowManager(model, ROOT, 1, null) {
            @Override
            ContextCompactor newCompactor(ConversationContext uncompacted) {
                handed.add(uncompacted);
                return new CompactionContractTest.CannedCompactor();
            }
        };
        int before = model.estimate(context).inputTokens();
        manager.ensureFits(context, model.estimate(context));
        assertEquals(1, handed.size(), "one compactor walks the whole ladder");
        assertNotSame(context, handed.getFirst());
        assertEquals(10, handed.getFirst().getMessages().size(), "the copy holds every turn after the ladder collapsed the conversation");
        assertEquals(before, model.estimate(handed.getFirst()).inputTokens(), "and reads as the conversation did before compaction began");
        assertTrue(context.getMessages().size() < 10, "while the conversation itself was compacted");
    }

    @Test
    void aCopyReadsTheSameToAModel_andSharesNothingACompactionRewrites() {
        ModelSpec model = TestModels.small();
        ConversationContext context = conversation(model);
        context.putMainObjective("task", "OBJECTIVE");
        ai.redouble.nucleo.harness.artifacts.WebPageArtifact artifact = new ai.redouble.nucleo.harness.artifacts.WebPageArtifact();
        artifact.setUrl("https://example.org/evidence");
        context.getArtifactRegistry().register(artifact);
        ConversationContext copy = context.copy();
        assertNotEquals(context.getConversationId(), copy.getConversationId(), "a conversation of its own");
        assertEquals(model.estimate(context).inputTokens(), model.estimate(copy).inputTokens(), "the same input, token for token");
        assertEquals(context.getMessages().size(), copy.getMessages().size());
        for (int i = 0; i < context.getMessages().size(); i++) {
            Message original = context.getMessages().get(i);
            Message copied = copy.getMessages().get(i);
            assertEquals(ModelText.render(original), ModelText.render(copied), "turn " + i + " reads the same");
            if (original instanceof OutgoingMessage<?> outgoing) {
                assertNotSame(original, copied, "an outgoing turn is copied: compaction rewrites its blocks in place");
                assertSame(outgoing.getResponseHandler(), ((OutgoingMessage<?>) copied).getResponseHandler(), "asking for the same answer");
                assertEquals(outgoing.isCompactable(), copied.isCompactable());
            }
            else {
                assertSame(original, copied, "a model's reply is shared: nothing edits one in place");
            }
        }
        assertNotSame(context.getArtifactRegistry(), copy.getArtifactRegistry());
        assertEquals(1, copy.getArtifactRegistry().getAllArtifacts().size(), "the copy's registry holds the same artifacts");
        new CompactionContractTest.CannedCompactor().compact(context, CompactionLevel.AGGRESSIVE);
        context.addText("LATER");
        assertEquals(9, copy.getMessages().size(), "compacting the original leaves the copy at full length");
        assertFalse(ModelText.render(copy.getMessages().getLast()).contains("LATER"), "and a later turn of the original never reaches it");
    }
}
