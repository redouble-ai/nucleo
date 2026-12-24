/*
 * Copyright 2024-present Redouble AI, Inc. Authors
 *
 * Licensed under the Apache-2.0 license (https://www.apache.org/licenses/LICENSE-2.0).
 */

package ai.redouble.nucleo.harness.conversation.compaction;

import ai.redouble.nucleo.harness.*;
import ai.redouble.nucleo.harness.conversation.*;
import ai.redouble.nucleo.harness.conversation.ContentBlocks.*;
import ai.redouble.nucleo.harness.models.*;
import ai.redouble.nucleo.tools.*;
import org.junit.jupiter.api.*;

import java.util.*;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Pins the prompt and job contract of the compaction summaries, asserted without an LLM:
 * the summary model reads a tool call with its input and a tool result with its payload,
 * never a placeholder; each prompt carries the instruction on artifact references (the
 * summary keeps the «artifact:type~id» reference of each one it relies on, since those are
 * the artifacts the conversation holds after the compaction); an exchange prompt's and a tool result prompt's terseness instruction follows
 * the exchange's age quartile; an opening prompt shows only the messages its summary replaces;
 * the surrounding context is clipped to 300 characters a message, and no message a prompt
 * summarizes is cut; a turn's reasoning is shown where the turn is, and no prompt says what
 * to do with it; a summary task's prompt passes through verbatim, its material between its
 * opening and its closing, and a prompt read in parts carries the same instruction, the
 * summary read before and its consecutive pieces; the job is a model-dependent tool, a utility job at STANDARD
 * depth and STANDARD output answering as the typed CompactionResult, that builds its one
 * conversation once and re-wires a fresh binding per attempt under its 6-minute hung-call
 * guard; and a blank summary is refused rather than inserted.
 *
 * @author Andrey Santrosyan
 * @since 0.1 (2026-09-17)
 */
class CompactionPromptContractTest {
    private static final Identifiable ROOT = Job.workflow("compaction-prompt-test", "compaction-prompt-test");
    private static final String PRESERVATION_ORDER = LLMContextCompactor.KEEP_REFERENCES;
    private static final String PAYLOAD = "{\"ref\": \"«artifact:link:cite~a1b2c3»\", \"hits\": 3}";

    private static List<Message> toolLoop() {
        return List.of(
                CompactionContractTest.user("find it", true),
                CompactionContractTest.assistantCalling("searching", true, "A"),
                resultWith("A", PAYLOAD),
                CompactionContractTest.assistant("found", true),
                CompactionContractTest.user("thanks", true));
    }

    private static OutgoingMessage<String> resultWith(String toolUseId, String payload) {
        OutgoingMessage<String> msg = new OutgoingMessage<>(StringResponseHandler.instance);
        msg.setRole("user");
        msg.addToolResult(toolUseId, payload, false);
        return msg;
    }

    private static LLMContextCompactor.Exchange toolExchange(List<Message> messages, double ageWeight) {
        LLMContextCompactor.Exchange exchange = LLMContextCompactor.exchanges(messages).get(1);
        exchange.ageWeight = ageWeight;
        return exchange;
    }

    private static String prompt(LLMContextCompactor.CompactionTask task, List<Message> messages) {
        return new CompactionJob(ROOT, task, List.of(), messages, Grade.SMALL).buildPrompt();
    }

    @Test
    void theSummaryModelReadsTheCallAndThePayload_neverAPlaceholder() {
        List<Message> messages = toolLoop();
        LLMContextCompactor.Exchange exchange = toolExchange(messages, 0.9);
        ToolResultBlock result = (ToolResultBlock)((OutgoingMessage<?>)messages.get(2)).getContentBlocks().getFirst();
        String light = prompt(new LLMContextCompactor.ToolResultTask(exchange, (OutgoingMessage<?>)messages.get(2), result), messages);
        assertTrue(light.contains(PAYLOAD), "the LIGHT prompt shows the result's payload");
        assertTrue(light.contains("(search)"), "and names the tool from the call on the exchange");
        assertTrue(light.contains("[Tool Use search]"), "and shows the call that asked for it");
        String moderate = prompt(new LLMContextCompactor.ExchangeTask(exchange), messages);
        assertTrue(moderate.contains(PAYLOAD) && moderate.contains("[Tool Use search]"), "the MODERATE prompt shows the whole exchange as the model read it");
        assertFalse(moderate.contains("[Tool Result: A]"), "the placeholder form never reaches the summary model");
        String aggressive = new LLMContextCompactor(ROOT).buildAggressiveSummaryPrompt(messages).whole();
        assertTrue(aggressive.contains("[Tool Use search]") && aggressive.contains(PAYLOAD));
        String recent = new LLMContextCompactor(ROOT).buildRecentExchangePrompt(exchange).whole();
        assertTrue(recent.contains(PAYLOAD));
    }

    @Test
    void everySummaryPromptOrdersArtifactReferencesPreserved() {
        List<Message> messages = toolLoop();
        LLMContextCompactor.Exchange exchange = toolExchange(messages, 0.9);
        ToolResultBlock result = (ToolResultBlock)((OutgoingMessage<?>)messages.get(2)).getContentBlocks().getFirst();
        assertTrue(prompt(new LLMContextCompactor.ToolResultTask(exchange, (OutgoingMessage<?>)messages.get(2), result), messages).contains(PRESERVATION_ORDER),
                "the LIGHT prompt carries the preservation order");
        assertTrue(prompt(new LLMContextCompactor.ExchangeTask(exchange), messages).contains(PRESERVATION_ORDER),
                "the MODERATE prompt carries the preservation order");
        assertTrue(new LLMContextCompactor(ROOT).buildAggressiveSummaryPrompt(messages).whole().contains(PRESERVATION_ORDER),
                "the AGGRESSIVE one-summary prompt carries the preservation order");
        assertTrue(new LLMContextCompactor(ROOT).buildRecentExchangePrompt(exchange).whole().contains(PRESERVATION_ORDER),
                "the anchor exchange prompt carries the preservation order");
    }

    @Test
    void aSummaryThatReplacesATurnIsShownThatTurnsReasoning_andNoPromptSaysWhatToDoWithIt() {
        List<Message> messages = List.of(
                CompactionContractTest.user("find it", true),
                CompactionContractTest.assistantThinking("searching", "A"),
                resultWith("A", PAYLOAD),
                CompactionContractTest.assistant("found", true),
                CompactionContractTest.user("thanks", true));
        LLMContextCompactor.Exchange exchange = toolExchange(messages, 0.9);
        String shown = LLMContextCompactor.REASONING_HEADER + "reasoning about A";
        String moderate = prompt(new LLMContextCompactor.ExchangeTask(exchange), messages);
        assertTrue(moderate.contains(shown), "the MODERATE prompt shows the thinking text of the turn it collapses, under its header");
        assertFalse(moderate.contains("redacted-A") || moderate.contains("signature-A"), "redacted thinking and a signature are no text to show");
        String aggressive = new LLMContextCompactor(ROOT).buildAggressiveSummaryPrompt(messages).whole();
        assertTrue(aggressive.contains(shown), "the one-summary prompt does the same");
        String recent = new LLMContextCompactor(ROOT).buildRecentExchangePrompt(exchange).whole();
        assertTrue(recent.contains(shown), "and the anchor exchange prompt");
        assertEquals("found", LLMContextCompactor.withReasoning(messages.get(3), null), "a turn that did not think reads as the model read it");
        for (String prompt : List.of(moderate, aggressive, recent, LLMContextCompactor.OWN_MODEL_SUMMARY_REQUEST)) {
            assertEquals(prompt.contains(shown) ? 2 : 0, prompt.toLowerCase(Locale.ROOT).split("reasoning", -1).length - 1,
                    "the word stands in a prompt only where the reasoning is shown, once in its header and once in the fixture's text: no instruction is given about it");
        }
    }

    @Test
    void aTurnWhoseThinkingAnEarlierStepDroppedIsShownWithTheReasoningOfTheCopyTakenBefore() {
        ConversationContext conversation = TestModels.conversation(TestModels.small());
        conversation.getMessages().add(CompactionContractTest.user("find it", true));
        conversation.getMessages().add(CompactionContractTest.assistantThinking("searching", "A"));
        conversation.getMessages().add(resultWith("A", PAYLOAD));
        conversation.getMessages().add(CompactionContractTest.assistant("found", true));
        conversation.getMessages().add(CompactionContractTest.user("thanks", true));
        ConversationContext uncompacted = conversation.copy();
        conversation.dropThinking();
        List<Message> messages = conversation.getMessages();
        LLMContextCompactor.Exchange exchange = toolExchange(messages, 0.9);
        String shown = LLMContextCompactor.REASONING_HEADER + "reasoning about A";
        LLMContextCompactor without = new LLMContextCompactor(ROOT);
        assertFalse(without.newJob(new LLMContextCompactor.ExchangeTask(exchange), List.of(), messages).buildPrompt().contains(shown),
                "a compactor that was given no copy reads only what the conversation still holds");
        LLMContextCompactor compactor = new LLMContextCompactor(ROOT);
        compactor.setUncompacted(uncompacted);
        assertTrue(compactor.newJob(new LLMContextCompactor.ExchangeTask(exchange), List.of(), messages).buildPrompt().contains(shown),
                "the MODERATE prompt reads the reasoning of the turn with the same message id in the copy taken before the compaction");
        assertTrue(compactor.buildAggressiveSummaryPrompt(messages).whole().contains(shown), "and so does the one-summary prompt");
        assertTrue(compactor.buildRecentExchangePrompt(exchange).whole().contains(shown), "and the anchor exchange prompt");
    }

    @Test
    void ageQuartileSetsTheExchangePromptsTerseness() {
        List<Message> messages = toolLoop();
        assertTrue(prompt(new LLMContextCompactor.ExchangeTask(toolExchange(messages, 0.1)), messages).contains("OLDEST 25%"),
                "the oldest quarter is asked for 1-2 lines");
        assertTrue(prompt(new LLMContextCompactor.ExchangeTask(toolExchange(messages, 0.4)), messages).contains("older half"),
                "the second quarter is asked to be concise");
        assertTrue(prompt(new LLMContextCompactor.ExchangeTask(toolExchange(messages, 0.6)), messages).contains("relatively recent"),
                "the third quarter keeps moderate detail");
        assertTrue(prompt(new LLMContextCompactor.ExchangeTask(toolExchange(messages, 0.9)), messages).contains("preserve most details"),
                "the newest quarter keeps most details");
    }

    @Test
    void theToolResultPromptCarriesTheAgeInstructionToo() {
        List<Message> messages = toolLoop();
        ToolResultBlock result = (ToolResultBlock)((OutgoingMessage<?>)messages.get(2)).getContentBlocks().getFirst();
        assertTrue(prompt(new LLMContextCompactor.ToolResultTask(toolExchange(messages, 0.1), (OutgoingMessage<?>)messages.get(2), result), messages).contains("OLDEST 25%"),
                "an old tool result is asked for 1-2 lines");
        assertTrue(prompt(new LLMContextCompactor.ToolResultTask(toolExchange(messages, 0.9), (OutgoingMessage<?>)messages.get(2), result), messages).contains("preserve most details"),
                "a recent one keeps most details");
    }

    @Test
    void theOpeningPromptShowsOnlyTheMessagesItSummarizes() {
        List<Message> messages = List.of(
                CompactionContractTest.user("COMPACTABLE-BACKGROUND", true),
                CompactionContractTest.user("PINNED-QUESTION", false),
                CompactionContractTest.assistant("found", true),
                CompactionContractTest.user("thanks", true));
        LLMContextCompactor.Exchange opening = LLMContextCompactor.exchanges(messages).getFirst();
        assertNull(opening.assistant, "the opening has no assistant turn");
        String prompt = prompt(new LLMContextCompactor.ExchangeTask(opening), List.of());
        assertTrue(prompt.contains("COMPACTABLE-BACKGROUND"), "the message the summary replaces is in the prompt");
        assertFalse(prompt.contains("PINNED-QUESTION"), "a pinned opening message stays verbatim, so the summary model never sees it as material");
    }

    @Test
    void theSurroundingContextIsClippedTo300Characters() {
        List<Message> messages = toolLoop();
        String longText = "x".repeat(350) + "TAIL-MARKER";
        List<Message> window = List.of(CompactionContractTest.user(longText, true), messages.get(1), messages.get(2));
        LLMContextCompactor.Exchange exchange = toolExchange(messages, 0.9);
        String prompt = new CompactionJob(ROOT, new LLMContextCompactor.ExchangeTask(exchange), window, messages, Grade.SMALL).buildPrompt();
        assertTrue(prompt.contains("x".repeat(300) + "..."), "a neighbouring message is clipped to 300 characters");
        assertFalse(prompt.contains("TAIL-MARKER"), "what lies past the clip is not sent");
    }

    @Test
    void theContextWindowIsFiveMessagesBeforeTheExchangeAndFourAfterItsFirst() {
        List<Message> messages = new ArrayList<>();
        for (int i = 0; i < 20; i++) {
            messages.add(CompactionContractTest.user("m" + i, true));
        }
        assertEquals(messages.subList(5, 15), LLMContextCompactor.extractContextWindow(messages, 10), "five before index 10, index 10 itself and four after it");
        assertEquals(messages.subList(0, 7), LLMContextCompactor.extractContextWindow(messages, 2), "clipped at the start of the history");
        assertEquals(messages.subList(13, 20), LLMContextCompactor.extractContextWindow(messages, 18), "clipped at its end");
    }

    @Test
    void aSummaryJobIsAModelDependentToolAtStandardDepthAndStandardOutput() {
        CompactionJob job = new CompactionJob(ROOT,
                new LLMContextCompactor.SummaryTask(new SummaryPrompt("summarize this", List.of(), ""),LLMContextCompactor.CompactionType.AGGRESSIVE_SUMMARY),
                List.of(), List.of(), Grade.SMALL);
        assertTrue(job instanceof AbstractModelDependentTool<?, ?>,
                "a summary converses through the one door every exchange with a model goes through");
        assertEquals(JobType.UTILITY, job.getJobType(), "a summary is the runtime's own utility work");
        ModelBinding binding = job.getRequirements().getModelBindings().getFirst();
        assertEquals(Depth.STANDARD, binding.getDepth(), "compaction summarizes at STANDARD depth");
        assertEquals(OutputDeclaration.of(OutputSize.STANDARD), binding.getConversation().getOutputDeclaration(), "a summary declares a STANDARD answer");
        assertEquals(CompactionResult.class, binding.getConversation().getLastOutgoingMessage().getResponseHandler().getResponseClass(),
                "the answer is the typed CompactionResult, so a wrong shape is corrected like any typed answer");
    }

    @Test
    void theJobBuildsItsConversationOnce_andRewiresAFreshBindingPerAttempt() {
        CompactionJob job = new CompactionJob(ROOT,
                new LLMContextCompactor.SummaryTask(new SummaryPrompt("summarize this", List.of(), ""),LLMContextCompactor.CompactionType.AGGRESSIVE_SUMMARY),
                List.of(), List.of(), Grade.SMALL);
        assertEquals(java.time.Duration.ofMinutes(6), job.getTimeout(),
                "a hung-call guard for one LLM call, far past typical latency");
        ModelBinding first = job.getRequirements().getModelBindings().getFirst();
        ConversationContext built = first.getConversation();
        assertEquals(Grade.SMALL, first.getGrade(), "the call resolves at the compactor's grade");
        assertEquals(Depth.STANDARD, first.getDepth(), "compaction summarizes at STANDARD depth");
        ModelBinding second = job.getRequirements().getModelBindings().getFirst();
        assertSame(built, second.getConversation(),
                "the conversation is built once and retained - the truncation escalation and the"
                        + " correction turns on it must reach the re-run");
        assertNotSame(first, second, "each attempt wires a FRESH binding onto it");
    }

    @Test
    void aBlankSummaryIsAFailedCompaction_neverASummary() {
        CompactionResult blank = new CompactionResult();
        blank.setSummary("   ");
        assertThrows(ai.redouble.nucleo.harness.errors.UncorrectableRuntimeLLMException.class,
                () -> LLMContextCompactor.requireSummary(blank),
                "empty output must never REPLACE content");
        CompactionResult absent = new CompactionResult();
        assertThrows(ai.redouble.nucleo.harness.errors.UncorrectableRuntimeLLMException.class,
                () -> LLMContextCompactor.requireSummary(absent));
        CompactionResult real = new CompactionResult();
        real.setSummary("a real summary");
        assertEquals("a real summary", LLMContextCompactor.requireSummary(real));
    }

    @Test
    void aSummaryTaskPromptPassesThroughVerbatim() {
        SummaryPrompt composed = new SummaryPrompt("Create a comprehensive summary. Preserve any artifact references like «artifact:type~uuid».\n",
                List.of("[user]: first\n\n", "[assistant]: second\n\n"), "Provide the summary:");
        CompactionJob job = new CompactionJob(ROOT,
                new LLMContextCompactor.SummaryTask(composed, LLMContextCompactor.CompactionType.AGGRESSIVE_SUMMARY),
                List.of(), List.of(), Grade.SMALL);
        assertEquals(composed.opening() + "[user]: first\n\n[assistant]: second\n\n" + composed.closing(), job.buildPrompt(),
                "the compactor composed it; the job sends exactly that, the material between its opening and its closing");
    }

    @Test
    void noSummaryPromptCutsAMessageItSummarizes() {
        String longText = "y".repeat(40_000) + "TAIL-MARKER";
        List<Message> messages = List.of(
                CompactionContractTest.user(longText, true),
                CompactionContractTest.assistantCalling("searching", true, "A"),
                resultWith("A", "{\"rows\": \"" + longText + "\"}"),
                CompactionContractTest.assistant("found", true),
                CompactionContractTest.user("thanks", true));
        LLMContextCompactor.Exchange exchange = toolExchange(messages, 0.9);
        ToolResultBlock result = (ToolResultBlock)((OutgoingMessage<?>)messages.get(2)).getContentBlocks().getFirst();
        assertTrue(prompt(new LLMContextCompactor.ToolResultTask(exchange, (OutgoingMessage<?>)messages.get(2), result), messages).contains(longText), "the LIGHT prompt shows a result whole");
        assertTrue(prompt(new LLMContextCompactor.ExchangeTask(exchange), messages).contains(longText), "the MODERATE prompt shows every message of its exchange whole");
        String aggressive = new LLMContextCompactor(ROOT).buildAggressiveSummaryPrompt(messages).whole();
        assertEquals(2, aggressive.split("TAIL-MARKER", -1).length - 1, "the one-summary prompt shows every message whole, however long");
        assertTrue(new LLMContextCompactor(ROOT).buildRecentExchangePrompt(exchange).whole().contains(longText), "and so does the anchor exchange prompt");
    }

    @Test
    void aPromptReadInPartsCarriesTheSameInstructionTheSummaryReadBeforeAndTheConsecutivePieces() {
        SummaryPrompt prompt = new SummaryPrompt("OPENING\n", List.of("one\n", "two\n", "three\n"), "CLOSING");
        assertEquals("OPENING\none\ntwo\nthree\nCLOSING", prompt.whole(), "whole, the material stands between the opening and the closing");
        String first = prompt.part(null, List.of("one\n", "two\n"), true);
        assertEquals(SummaryPrompt.READ_IN_PARTS + "OPENING\none\ntwo\nCLOSING" + SummaryPrompt.MORE_FOLLOWS, first,
                "the first part says it is one of several, reads its pieces under the same instruction and says more follow");
        String last = prompt.part("SO-FAR", List.of("three\n"), false);
        assertEquals(SummaryPrompt.READ_IN_PARTS + SummaryPrompt.READ_BEFORE + "SO-FAR\n\nOPENING\nthree\nCLOSING" + SummaryPrompt.LAST_PART, last,
                "a later part carries the summary of what was read before it, and the last one says so");
        CompactionJob job = new CompactionJob(ROOT, new LLMContextCompactor.SummaryTask(prompt, LLMContextCompactor.CompactionType.AGGRESSIVE_SUMMARY), List.of(), List.of(), Grade.SMALL);
        job.setPart("SO-FAR", List.of("three\n"), false);
        assertEquals(last, job.buildPrompt(), "a job made a part sends that part");
    }
}
