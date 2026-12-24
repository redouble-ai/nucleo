/*
 * Copyright 2024-present Redouble AI, Inc. Authors
 *
 * Licensed under the Apache-2.0 license (https://www.apache.org/licenses/LICENSE-2.0).
 */

package ai.redouble.nucleo.harness.conversation.compaction;

import ai.redouble.nucleo.harness.*;
import ai.redouble.nucleo.harness.conversation.*;
import ai.redouble.nucleo.harness.errors.*;
import ai.redouble.nucleo.harness.errors.retry.*;
import ai.redouble.nucleo.harness.models.*;
import ai.redouble.nucleo.harness.tokens.*;
import org.junit.jupiter.api.*;

import java.util.*;
import java.util.concurrent.*;
import java.util.regex.*;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Pins the fit guarantee of the compaction summaries, asserted without an LLM on a model
 * with a small window: every request a summary sends fits the model that serves it, by that
 * model's estimate with the room for the answer, whatever the size of what is summarized.
 * <ul>
 *   <li>What fits one request is one request.</li>
 *   <li>A history several windows long is read in parts: every request within the window,
 *       every message in exactly one request and in order, each request after the first
 *       carrying the summary the one before it returned, the last one saying it is the
 *       last.</li>
 *   <li>A single message larger than the window is cut and read in parts, nothing of it
 *       lost or repeated.</li>
 *   <li>A request the provider refuses as too long, although the estimate admitted it, is
 *       answered by a smaller request.</li>
 *   <li>A latest exchange larger than the window is summarized by the compaction that
 *       follows a context overflow, every row of it read once, and the conversation
 *       continues from that summary.</li>
 *   <li>A model too small for the instruction and one character fails the summary, the
 *       model and both sizes in the message.</li>
 *   <li>A failure that is not the request's size is rethrown as it came, and nothing is
 *       read in parts.</li>
 * </ul>
 *
 * @author Andrey Santrosyan
 * @since 0.1.8 (2026-12-23)
 */
class CompactionFitContractTest {
    private static final Identifiable ROOT = Job.workflow("compaction-fit-test", "compaction-fit-test");

    private static StandardModelSpec modelWithWindow(int maxContextTokens, int maxOutputTokens) {
        StandardModelSpec spec = new StandardModelSpec();
        spec.setId("fit-fake");
        spec.setIdentity("fit-fake");
        spec.setProviderKey("openai");
        spec.setWireModelId("fit-fake");
        spec.setGrade(Grade.SMALL);
        spec.setMaxContextTokens(maxContextTokens);
        spec.setMaxOutputTokens(maxOutputTokens);
        spec.setTpm(1_000_000);
        spec.setRpm(10_000);
        return spec;
    }

    /**
     * A compactor whose jobs are answered here, on one model: a request that model's window
     * cannot hold is refused as the binding's pricing refuses it, the first
     * {@link #providerRefusals} requests that fit are refused as a provider refuses a prompt
     * it counts longer than the estimate did, and every other request is answered with a
     * numbered summary. Every request that was not refused for its size is recorded.
     */
    private static final class FittingCompactor extends LLMContextCompactor {
        final ModelSpec model;
        final List<String> sent = new ArrayList<>();
        final List<Integer> needed = new ArrayList<>();
        int refusedByPricing;
        int providerRefusals;
        RuntimeException otherFailure;

        FittingCompactor(ModelSpec model) {
            super(ROOT);
            this.model = model;
        }

        @Override
        CompactionResult run(CompactionJob job) throws Exception {
            int tokens = job.tokensNeeded(model);
            if (tokens > model.getMaxContextTokens()) {
                refusedByPricing++;
                throw new ExecutionException(new UncorrectableRuntimeLLMException("Input plus the declared output reserve exceeds the context window of " + model.getId()));
            }
            if (otherFailure != null) {
                throw new ExecutionException(otherFailure);
            }
            if (providerRefusals > 0) {
                providerRefusals--;
                throw new ExecutionException(new TokenEstimateExceedsLimitException(tokens, model.getMaxContextTokens(), model.getId(), new RuntimeException("prompt is too long")));
            }
            sent.add(job.buildPrompt());
            needed.add(tokens);
            CompactionResult result = new CompactionResult();
            result.setSummary("SUMMARY-" + sent.size());
            return result;
        }

        @Override
        ModelSpec servedBy(CompactionJob job) {
            return model;
        }
    }

    private static List<Message> history(int messages, int wordsEach) {
        List<Message> history = new ArrayList<>();
        for (int i = 0; i < messages; i++) {
            history.add(CompactionContractTest.user("MSG-" + i + "-START " + "finding ".repeat(wordsEach) + "MSG-" + i + "-END", true));
        }
        return history;
    }

    private static List<String> markers(List<String> prompts, String kind) {
        List<String> found = new ArrayList<>();
        Pattern marker = Pattern.compile("MSG-\\d+-" + kind);
        for (String prompt : prompts) {
            Matcher matcher = marker.matcher(prompt);
            while (matcher.find()) {
                found.add(matcher.group());
            }
        }
        return found;
    }

    @Test
    void whatFitsOneRequestIsOneRequest() throws Exception {
        FittingCompactor compactor = new FittingCompactor(modelWithWindow(6_000, 500));
        List<Message> history = history(4, 50);
        String summary = compactor.summarize(compactor.buildAggressiveSummaryPrompt(history), LLMContextCompactor.CompactionType.AGGRESSIVE_SUMMARY);
        assertEquals("SUMMARY-1", summary);
        assertEquals(List.of(compactor.buildAggressiveSummaryPrompt(history).whole()), compactor.sent, "one request, the prompt whole, with no word about parts");
        assertEquals(0, compactor.refusedByPricing);
    }

    @Test
    void aHistorySeveralWindowsLongIsReadInParts_everyRequestWithinTheWindowAndEveryMessageInExactlyOne() throws Exception {
        ModelSpec model = modelWithWindow(6_000, 500);
        FittingCompactor compactor = new FittingCompactor(model);
        List<Message> history = history(40, 800);
        SummaryPrompt prompt = compactor.buildAggressiveSummaryPrompt(history);
        assertTrue(model.tokenCounter().countTokens(prompt.whole()) > 3 * model.getMaxContextTokens(), "the fixture is several windows long");
        String summary = compactor.summarize(prompt, LLMContextCompactor.CompactionType.AGGRESSIVE_SUMMARY);
        assertEquals(1, compactor.refusedByPricing, "the whole request is tried once and refused for its size");
        assertTrue(compactor.sent.size() >= 4, "and read in parts: " + compactor.sent.size());
        for (int tokens : compactor.needed) {
            assertTrue(tokens <= model.getMaxContextTokens(), "every request fits the window by the model's estimate with the room for the answer: " + tokens);
        }
        List<String> expectedStarts = new ArrayList<>();
        List<String> expectedEnds = new ArrayList<>();
        for (int i = 0; i < history.size(); i++) {
            expectedStarts.add("MSG-" + i + "-START");
            expectedEnds.add("MSG-" + i + "-END");
        }
        assertEquals(expectedStarts, markers(compactor.sent, "START"), "every message begins in exactly one request, in order");
        assertEquals(expectedEnds, markers(compactor.sent, "END"), "and ends in exactly one: nothing is cut and nothing is read twice");
        for (int i = 0; i < compactor.sent.size(); i++) {
            String request = compactor.sent.get(i);
            assertTrue(request.startsWith(SummaryPrompt.READ_IN_PARTS), "every request says it is one of several");
            assertTrue(request.contains(prompt.opening()) && request.contains(prompt.closing()), "and carries the same instruction");
            assertEquals(i > 0, request.contains(SummaryPrompt.READ_BEFORE + "SUMMARY-" + i + "\n"), "each request after the first carries the summary the one before it returned");
            assertEquals(i == compactor.sent.size() - 1, request.endsWith(SummaryPrompt.LAST_PART), "and only the last says it is the last");
        }
        assertEquals("SUMMARY-" + compactor.sent.size(), summary, "the summary is the one the last request returned");
    }

    @Test
    void aSingleMessageLargerThanTheWindowIsCutAndReadInParts_nothingOfItLostOrRepeated() throws Exception {
        ModelSpec model = modelWithWindow(6_000, 500);
        FittingCompactor compactor = new FittingCompactor(model);
        StringBuilder text = new StringBuilder();
        List<String> words = new ArrayList<>();
        for (int i = 0; i < 12_000; i++) {
            words.add("w" + i + "w");
            text.append(words.getLast()).append(i % 40 == 39 ? ".\n\n" : " ");
        }
        List<Message> history = List.of(CompactionContractTest.user(text.toString(), true));
        compactor.summarize(compactor.buildAggressiveSummaryPrompt(history), LLMContextCompactor.CompactionType.AGGRESSIVE_SUMMARY);
        assertTrue(compactor.sent.size() >= 2, "one message larger than the window is read in parts: " + compactor.sent.size());
        for (int tokens : compactor.needed) {
            assertTrue(tokens <= model.getMaxContextTokens(), "every request fits the window: " + tokens);
        }
        List<String> read = new ArrayList<>();
        Matcher matcher = Pattern.compile("w\\d+w").matcher(String.join("\n", compactor.sent));
        while (matcher.find()) {
            read.add(matcher.group());
        }
        assertEquals(words, read, "every word of the message is in exactly one request, in order");
    }

    @Test
    void aRequestTheProviderRefusesAsTooLongIsAnsweredByASmallerRequest() throws Exception {
        ModelSpec model = modelWithWindow(6_000, 500);
        FittingCompactor compactor = new FittingCompactor(model);
        // the whole request fits by the estimate, and the provider refuses it and then the first part, which is the same pieces
        compactor.providerRefusals = 2;
        List<Message> history = history(6, 100);
        SummaryPrompt prompt = compactor.buildAggressiveSummaryPrompt(history);
        String summary = compactor.summarize(prompt, LLMContextCompactor.CompactionType.AGGRESSIVE_SUMMARY);
        assertEquals(0, compactor.refusedByPricing, "the estimate admitted every request");
        assertEquals(2, compactor.sent.size(), "the refused part went again without its last message, and that message was read next");
        assertEquals(List.of("MSG-0-START", "MSG-1-START", "MSG-2-START", "MSG-3-START", "MSG-4-START"), markers(compactor.sent.subList(0, 1), "START"));
        assertEquals(List.of("MSG-5-START"), markers(compactor.sent.subList(1, 2), "START"));
        assertEquals("SUMMARY-2", summary);
    }

    @Test
    void aLatestExchangeLargerThanTheWindowIsSummarizedByTheCompactionThatFollowsAnOverflow() {
        ModelSpec model = modelWithWindow(6_000, 500);
        FittingCompactor compactor = new FittingCompactor(model);
        ConversationContext context = TestModels.conversation(TestModels.small());
        context.getMessages().add(CompactionContractTest.user("USER-QUESTION", true));
        context.getMessages().add(CompactionContractTest.assistantCalling("looking", true, "A"));
        context.getMessages().add(CompactionContractTest.results(true, "A"));
        context.getMessages().add(CompactionContractTest.assistantCalling("looking further", true, "B"));
        OutgoingMessage<String> large = new OutgoingMessage<>(StringResponseHandler.instance);
        large.setRole("user");
        large.addToolResult("B", "{\"rows\": \"" + "LATEST-ROW finding. ".repeat(6_000) + "\"}", false);
        context.getMessages().add(large);
        compactor.compact(context, CompactionLevel.AGGRESSIVE);
        assertTrue(compactor.refusedByPricing >= 1, "the latest exchange did not fit one request");
        for (int tokens : compactor.needed) {
            assertTrue(tokens <= model.getMaxContextTokens(), "every request fits the window: " + tokens);
        }
        assertEquals(6_000, String.join("\n", compactor.sent).split("LATEST-ROW", -1).length - 1, "every row of the result was read, once");
        String latest = ModelText.render(context.getMessages().getLast());
        assertTrue(latest.startsWith("[Recent exchange]: SUMMARY-"), "and the conversation continues from the summary of that exchange: " + latest);
    }

    @Test
    void aModelTooSmallForTheInstructionAndOneCharacterFailsTheSummary_withTheModelAndBothSizes() {
        ModelSpec model = modelWithWindow(200, 100);
        FittingCompactor compactor = new FittingCompactor(model);
        UncorrectableRuntimeLLMException refusal = assertThrows(UncorrectableRuntimeLLMException.class,
                () -> compactor.summarize(compactor.buildAggressiveSummaryPrompt(history(2, 50)), LLMContextCompactor.CompactionType.AGGRESSIVE_SUMMARY));
        assertTrue(refusal.getMessage().contains("fit-fake") && refusal.getMessage().contains("context window is 200"), refusal.getMessage());
        assertTrue(compactor.sent.isEmpty(), "nothing was sent");
    }

    @Test
    void aFailureThatIsNotTheRequestsSizeIsRethrownAsItCame() {
        FittingCompactor compactor = new FittingCompactor(modelWithWindow(6_000, 500));
        compactor.otherFailure = new IllegalStateException("disk gone");
        ExecutionException failure = assertThrows(ExecutionException.class,
                () -> compactor.summarize(compactor.buildAggressiveSummaryPrompt(history(4, 50)), LLMContextCompactor.CompactionType.AGGRESSIVE_SUMMARY));
        assertSame(compactor.otherFailure, failure.getCause(), "the failure travels as it came");
        assertTrue(compactor.sent.isEmpty(), "and nothing is read in parts");
    }
}
