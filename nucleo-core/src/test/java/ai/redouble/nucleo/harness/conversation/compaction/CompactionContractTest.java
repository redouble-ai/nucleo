/*
 * Copyright 2024-present Redouble AI, Inc. Authors
 *
 * Licensed under the Apache-2.0 license (https://www.apache.org/licenses/LICENSE-2.0).
 */

package ai.redouble.nucleo.harness.conversation.compaction;

import ai.redouble.nucleo.harness.*;
import ai.redouble.nucleo.harness.conversation.*;
import ai.redouble.nucleo.harness.conversation.ContentBlocks.*;
import ai.redouble.nucleo.harness.errors.*;
import ai.redouble.nucleo.harness.llm.*;
import ai.redouble.nucleo.harness.models.*;
import ai.redouble.nucleo.harness.tokens.*;
import org.junit.jupiter.api.*;

import java.util.*;

import static org.junit.jupiter.api.Assertions.*;

/**
 * The compaction contract, on a conversation shaped the way the thinker builds one: native
 * tool calls on the assistant turns and native tool results on the turns that answer them.
 * <ul>
 *   <li>The unit is the exchange, an assistant turn and the turns that answer it; a tool call
 *       and its result leave together or stay together at every level, and either side marked
 *       non-compactable keeps both.</li>
 *   <li>LIGHT shrinks a tool result's payload inside its block, so ids and pairings stay; MODERATE
 *       collapses an exchange into one summary; AGGRESSIVE collapses everything compactable before
 *       the anchor into one summary and leaves the anchor; MAXIMUM also summarizes an anchor that
 *       carries tool results on its own.</li>
 *   <li>Non-compactable messages survive every level verbatim, as the same instances.</li>
 *   <li>A compaction that changes the conversation drops the model's thinking from every turn it
 *       keeps, the anchor's included, and leaves the rest of each turn as it was; a compaction
 *       that changes nothing keeps the thinking. The text of dropped thinking is not written
 *       back into the conversation; a copy taken before still reads it.</li>
 *   <li>Every level leaves no tool call without its result and no result without its call, and an
 *       orphan on either side is refused by its id.</li>
 *   <li>Failure discipline follows the level: below MAXIMUM a failed summary keeps the original
 *       messages, at MAXIMUM the LLM-readable failure propagates (a checked cause re-wrapped in its
 *       runtime sibling, a raw cause as uncorrectable), and an interrupt always propagates.</li>
 *   <li>A compaction first removes the artifacts shown before the model's latest turn, and
 *       summarizes nothing when the conversation is then at its aim.</li>
 *   <li>A compaction starts when the history before the newest exchange is over its room and
 *       aims at a fifth of it: LIGHT, then the oldest exchanges only as far as the aim needs, then
 *       AGGRESSIVE, then MAXIMUM only for a request still past the model's hard context. It
 *       estimates once after each removal of artifacts and once per step, accepts a conversation
 *       past the comfort window that still fits the model, and refuses one that does not, naming
 *       the parts and telling the model what to do.</li>
 *   <li>The opening before the first assistant turn is compacted message by message; an anchor
 *       pinned by a non-compactable message stays verbatim at every level; a shrunken message
 *       carries everything but its blocks; too little to compact is returned as it is; the
 *       conversation object, its objective and its tools are untouched; exchanges age as their
 *       index over the count; MAXIMUM is AGGRESSIVE with the newest exchange summarized too until gh-1 says more.</li>
 * </ul>
 * The LLM seams return canned summaries, so what is asserted is selection and preservation,
 * the compactor's own judgment, not model output.
 *
 * @author Andrey Santrosyan
 * @since 0.1 (2026-08-31)
 */
public class CompactionContractTest {

    private static final String CANNED = "CANNED-SUMMARY";
    /** Repeats of the filler in a tool result of {@link #results}: enough that the result is longer than a summary is counted as, so LIGHT summarizes it. */
    private static final int VERBOSE = 2_000;
    private static final Identifiable ROOT = Job.workflow("compaction-test", "compaction-test");

    /** Compactor whose LLM is a constant - selection logic runs for real, summaries are canned. */
    static class CannedCompactor extends LLMContextCompactor {
        CannedCompactor() {
            super(ROOT);
        }

        @Override
        Map<CompactionTask, String> runSummaries(List<CompactionTask> tasks, List<Message> messages) {
            Map<CompactionTask, String> results = new LinkedHashMap<>();
            for (CompactionTask task : tasks) {
                results.put(task, CANNED);
            }
            return results;
        }

        @Override
        String summarize(SummaryPrompt prompt, CompactionType type) {
            return CANNED;
        }
    }

    static OutgoingMessage<String> user(String text, boolean compactable) {
        OutgoingMessage<String> msg = new OutgoingMessage<>(StringResponseHandler.instance);
        msg.setRole("user");
        msg.addText(text);
        msg.setCompactFrom(compactable ? CompactFrom.LIGHT : CompactFrom.NEVER);
        return msg;
    }

    static IncomingMessage<String> assistantCalling(String text, boolean compactable, String... toolUseIds) {
        IncomingMessage<String> msg = new IncomingMessage<>(StringResponseHandler.instance);
        List<ContentBlock> blocks = new ArrayList<>();
        blocks.add(new TextBlock(text));
        for (String id : toolUseIds) {
            blocks.add(new ToolUseBlock(id, "search", "{\"q\":\"" + id + "\"}"));
        }
        msg.setContentBlocks(blocks);
        msg.overwriteRawContent(text);
        msg.setCompactFrom(compactable ? CompactFrom.LIGHT : CompactFrom.NEVER);
        return msg;
    }

    static OutgoingMessage<String> results(boolean compactable, String... toolUseIds) {
        OutgoingMessage<String> msg = new OutgoingMessage<>(StringResponseHandler.instance);
        msg.setRole("user");
        for (String id : toolUseIds) {
            msg.addToolResult(id, "{\"hits\": \"" + "verbose payload ".repeat(VERBOSE) + "\", \"for\": \"" + id + "\"}", false);
        }
        msg.setCompactFrom(compactable ? CompactFrom.LIGHT : CompactFrom.NEVER);
        return msg;
    }

    static IncomingMessage<String> assistant(String text, boolean compactable) {
        return assistantCalling(text, compactable);
    }

    /**
     * The canonical tool loop of a chat. Index:
     * 0 user(question, PRESERVED) - 1 assistant calls A - 2 results A - 3 assistant calls B - 4 results B
     * 5 assistant(answer, PRESERVED) - 6 user(follow-up, PRESERVED) - 7 assistant calls C - 8 results C (the anchor)
     */
    private ConversationContext conversation() {
        // no depth and no answer size declared: compaction is about the input and asks for neither
        ConversationContext context = TestModels.conversation(TestModels.small());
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

    private static String textOf(Message message) {
        return ((TextBlock)((OutgoingMessage<?>)message).getContentBlocks().getFirst()).text();
    }

    /** Asks a compactor for one summary of each of the given number of oldest exchanges that may be summarized, or of all of them when there are fewer. */
    private static void summarizeOldest(ContextCompactor compactor, ConversationContext context, int count) {
        List<LLMContextCompactor.Exchange> oldest = LLMContextCompactor.summarizableExchanges(LLMContextCompactor.exchanges(context.getMessages()));
        List<Integer> chosen = new ArrayList<>();
        for (LLMContextCompactor.Exchange exchange : oldest.subList(0, Math.min(count, oldest.size()))) {
            chosen.add(exchange.startIdx);
        }
        compactor.summarizeExchanges(context, chosen);
    }

    /** MODERATE for chosen exchanges alone: each one chosen becomes one summary, and every other exchange stays the very message it was. */
    @Test
    void summarizingTheOldestExchangesLeavesEveryLaterExchangeAsItWas() {
        ConversationContext context = conversation();
        List<Message> before = new ArrayList<>(context.getMessages());
        summarizeOldest(new CannedCompactor(), context,1);
        List<Message> after = context.getMessages();
        assertEquals(8, after.size(), "the first exchange, call and results, became one message");
        assertSame(before.get(0), after.get(0), "the question keeps its place");
        assertEquals(CANNED, textOf(after.get(1)), "the oldest exchange is its summary");
        assertEquals(before.subList(3, 9), after.subList(2, 8), "and every later message is the one it was");

        summarizeOldest(new CannedCompactor(), context,5);
        assertEquals(7, context.getMessages().size(), "asked for more than there are, it summarizes the one left; the newest exchange and the exchange that may not be compacted are never among them");
        assertEquals(CANNED, textOf(context.getMessages().get(2)));
        assertSame(before.get(7), context.getMessages().get(5), "the newest exchange is untouched");

        List<Message> settled = new ArrayList<>(context.getMessages());
        summarizeOldest(new CannedCompactor(), context,3);
        assertEquals(settled, context.getMessages(), "with no exchange left to summarize nothing changes");
    }

    /** AGGRESSIVE after the oldest exchanges were summarized makes one summary of those summaries, and leaves the newest exchange as it is. */
    @Test
    void aggressiveMakesOneSummaryOfTheSummariesOfEarlierExchanges_andLeavesTheNewestExchange() {
        ConversationContext context = conversation();
        Message question = context.getMessages().getFirst();
        summarizeOldest(new CannedCompactor(), context,2);
        assertEquals(7, context.getMessages().size(), "fixture: the question and two summaries stand before the model's first turn");
        Message call = context.getMessages().get(5);
        Message results = context.getMessages().get(6);
        new CannedCompactor().compact(context, CompactionLevel.AGGRESSIVE);
        assertSame(question, context.getMessages().get(0), "the question, which may not be compacted, keeps its place");
        assertEquals(1, context.getMessages().stream().filter(message -> message.getRawContent() != null && message.getRawContent().contains("=== CONVERSATION SUMMARY ===")).count(),
                "the two summaries became one");
        assertEquals(6, context.getMessages().size(), "the question, the exchange that may not be compacted, the one summary, the newest exchange");
        assertSame(call, context.getMessages().get(context.getMessages().size() - 2), "the newest exchange closes the conversation as it was");
        assertSame(results, context.getMessages().getLast());
    }

    private static String payloadOf(Message message, String toolUseId) {
        for (ContentBlock block : ((OutgoingMessage<?>)message).getContentBlocks()) {
            if (block instanceof ToolResultBlock tr && tr.toolUseId().equals(toolUseId)) {
                return tr.resultJson();
            }
        }
        return null;
    }

    @Test
    void theHistoryCutsIntoExchanges_oneAssistantTurnAndItsAnswers() {
        List<LLMContextCompactor.Exchange> exchanges = LLMContextCompactor.exchanges(conversation().getMessages());
        assertEquals(5, exchanges.size(), "the opening, three tool exchanges, the answer with its follow-up, the anchor");
        assertNull(exchanges.get(0).assistant, "the opening has no assistant turn");
        assertEquals(1, exchanges.get(0).followers.size());
        assertEquals("search", exchanges.get(1).toolName("A"), "a result's tool name comes from the call on its exchange");
        assertEquals(CompactFrom.LIGHT, exchanges.get(1).mark());
        assertEquals(CompactFrom.NEVER, exchanges.get(3).mark(), "the answer and the follow-up are both preserved");
        assertTrue(exchanges.getLast().carriesToolResults(), "the anchor exchange ends in tool results");
    }

    @Test
    void lightShrinksToolResultPayloadsInsideTheirBlocks_everythingElseIsTheSameInstance() {
        ConversationContext context = conversation();
        List<Message> before = List.copyOf(context.getMessages());
        new CannedCompactor().compact(context, CompactionLevel.LIGHT);
        List<Message> after = context.getMessages();
        assertEquals(before.size(), after.size(), "LIGHT keeps the conversation's shape");
        assertSame(before.get(0), after.get(0), "the user's question is untouchable");
        assertSame(before.get(1), after.get(1), "the assistant's tool call stays as it was");
        assertEquals(CANNED, payloadOf(after.get(2), "A"), "the verbose result shrank to its summary, inside the block that keeps its id");
        assertEquals(CANNED, payloadOf(after.get(4), "B"));
        assertSame(before.get(5), after.get(5), "the assistant's answer is untouchable");
        assertSame(before.get(7), after.get(7));
        assertSame(before.get(8), after.get(8), "the anchor is never touched below AGGRESSIVE");
        assertNotEquals(CANNED, payloadOf(after.get(8), "C"));
        LLMContextCompactor.requirePaired(after);
    }

    /** LIGHT leaves a result under the size a result is summarized from, twice what a summary is counted as: a summary of it would be a call to a model that frees little. */
    @Test
    void lightLeavesAResultUnderTwiceASummaryAsTheToolReturnedIt_andSummarizesALongerOneBesideIt() {
        ModelSpec model = TestModels.small();
        ConversationContext context = TestModels.conversation(model);
        context.getMessages().add(user("USER-QUESTION", false));
        context.getMessages().add(assistantCalling("looking", true, "SMALL", "LARGE"));
        OutgoingMessage<String> answers = results(true, "LARGE");
        String small = "{\"hits\": \"" + "short payload ".repeat(40) + "\"}";
        answers.addToolResult("SMALL", small, false);
        context.getMessages().add(answers);
        context.getMessages().add(assistantCalling("checking", true, "C"));
        context.getMessages().add(results(true, "C"));
        assertTrue(model.tokenCounter().countTokens(small) < ContextWindowManager.SUMMARIZED_FROM, "fixture: the small result is under the size a result is summarized from");
        assertTrue(model.tokenCounter().countTokens(payloadOf(answers, "LARGE")) >= ContextWindowManager.SUMMARIZED_FROM, "fixture: the large result is of that size or more");
        List<LLMContextCompactor.CompactionTask> asked = new ArrayList<>();
        LLMContextCompactor compactor = new CannedCompactor() {
            @Override
            Map<CompactionTask, String> runSummaries(List<CompactionTask> tasks, List<Message> messages) {
                asked.addAll(tasks);
                return super.runSummaries(tasks, messages);
            }
        };
        compactor.compact(context, CompactionLevel.LIGHT);
        Message after = context.getMessages().get(2);
        assertEquals(1, asked.size(), "one summary is asked for, of the large result alone");
        assertEquals(CANNED, payloadOf(after, "LARGE"), "the result longer than a summary became its summary");
        assertEquals(small, payloadOf(after, "SMALL"), "the result no longer than a summary stays as the tool returned it");
        for (ContentBlock block : ((OutgoingMessage<?>)after).getContentBlocks()) {
            if (block instanceof ToolResultBlock result && result.toolUseId().equals("SMALL")) {
                assertFalse(result.summarized(), "and is not marked as a summary");
            }
        }
        LLMContextCompactor.requirePaired(context.getMessages());
    }

    /** A turn of the model that thought before it called a tool: thinking, redacted thinking, text, the call. */
    static IncomingMessage<String> assistantThinking(String text, String toolUseId) {
        IncomingMessage<String> msg = new IncomingMessage<>(StringResponseHandler.instance);
        msg.setContentBlocks(List.of(new ThinkingBlock("reasoning about " + toolUseId, "signature-" + toolUseId), new RedactedThinkingBlock("redacted-" + toolUseId),
                new TextBlock(text), new ToolUseBlock(toolUseId, "search", "{\"q\":\"" + toolUseId + "\"}")));
        msg.overwriteRawContent(text);
        msg.setMessageId("msg-" + toolUseId);
        msg.setTimestamp(java.time.Instant.parse("2026-12-22T10:00:00Z"));
        msg.setCacheability(Cacheability.PREFERRED);
        msg.setActualOutputTokens(321);
        return msg;
    }

    private static boolean holdsThinking(Message message) {
        return message instanceof IncomingMessage<?> incoming && incoming.getContentBlocks().stream().anyMatch(block -> block instanceof ThinkingBlock || block instanceof RedactedThinkingBlock);
    }

    @Test
    void aCompactionThatChangesTheConversationDropsTheThinkingOfEveryTurn_theAnchorsIncluded() {
        for (CompactionLevel level : CompactionLevel.values()) {
            ConversationContext context = TestModels.conversation(TestModels.small());
            context.getMessages().add(user("USER-QUESTION", false));
            context.getMessages().add(assistantThinking("looking", "A"));
            context.getMessages().add(results(true, "A"));
            context.getMessages().add(assistantThinking("checking", "C"));
            context.getMessages().add(results(true, "C"));
            ConversationContext uncompacted = context.copy();
            IncomingMessage<?> anchorTurn = (IncomingMessage<?>)context.getMessages().get(3);
            new CannedCompactor().compact(context, level);
            for (Message message : context.getMessages()) {
                assertFalse(holdsThinking(message), level + ": a thinking block is valid only after the content it was produced after, and that content has changed");
            }
            IncomingMessage<?> kept = (IncomingMessage<?>)context.getMessages().stream().filter(message -> message instanceof IncomingMessage<?> incoming && "msg-C".equals(incoming.getMessageId())).findFirst().orElse(null);
            if (kept != null) {
                assertEquals(List.of(new TextBlock("checking"), new ToolUseBlock("C", "search", "{\"q\":\"C\"}")), kept.getContentBlocks(), level + ": what the turn says and the call it made stay, in their order");
                assertEquals(anchorTurn.getTimestamp(), kept.getTimestamp(), level + ": the turn keeps its time");
                assertEquals(Cacheability.PREFERRED, kept.getCacheability(), level + ": what it states about the cache");
                assertEquals(321, kept.getActualOutputTokens(), level + ": the output tokens the provider reported");
                assertEquals("checking", kept.getRawContent(), level + ": and its text");
                assertSame(anchorTurn.getResponseHandler(), kept.getResponseHandler(), level + ": and its handler");
            }
            assertTrue(holdsThinking(anchorTurn), level + ": the message the model returned is never rewritten");
            assertTrue(holdsThinking(uncompacted.getMessages().get(1)) && holdsThinking(uncompacted.getMessages().get(3)), level + ": so a copy taken before the compaction still holds every turn whole");
            LLMContextCompactor.requirePaired(context.getMessages());
        }
    }

    @Test
    void aPreservedTurnKeepsItsWordsAndLosesItsThinking_andThinkingReturnedAfterwardsStays() {
        ConversationContext context = TestModels.conversation(TestModels.small());
        context.getMessages().add(user("USER-QUESTION", false));
        context.getMessages().add(assistantThinking("looking", "A"));
        context.getMessages().add(results(true, "A"));
        IncomingMessage<String> answer = new IncomingMessage<>(StringResponseHandler.instance);
        answer.setContentBlocks(List.of(new ThinkingBlock("reasoning about the answer", "signature-answer"), new TextBlock("ASSISTANT-ANSWER")));
        answer.overwriteRawContent("ASSISTANT-ANSWER");
        answer.setCompactFrom(CompactFrom.NEVER);
        context.getMessages().add(answer);
        context.getMessages().add(user("FOLLOW-UP", false));
        context.getMessages().add(assistantThinking("checking", "C"));
        context.getMessages().add(results(true, "C"));
        new CannedCompactor().compact(context, CompactionLevel.LIGHT);
        IncomingMessage<?> kept = (IncomingMessage<?>)context.getMessages().get(3);
        assertEquals(List.of(new TextBlock("ASSISTANT-ANSWER")), kept.getContentBlocks(), "a turn marked non-compactable keeps its words and loses its thinking, which followed a result that has changed");
        assertEquals(CompactFrom.NEVER, kept.getCompactFrom(), "and it stays marked");
        IncomingMessage<String> later = assistantThinking("one more", "D");
        context.getMessages().add(later);
        context.getMessages().add(results(true, "D"));
        assertSame(later, context.getMessages().get(7), "a turn the model returns after the compaction is kept as it came");
        assertTrue(holdsThinking(context.getMessages().get(7)), "with its thinking, which followed the compacted conversation");
    }

    @Test
    void theTextOfDroppedThinkingIsNotWrittenBackIntoTheConversation_andTheCopyTakenBeforeStillReadsIt() {
        ConversationContext context = TestModels.conversation(TestModels.small());
        context.getMessages().add(user("USER-QUESTION", false));
        context.getMessages().add(assistantThinking("looking", "A"));
        context.getMessages().add(results(true, "A"));
        IncomingMessage<String> redacted = new IncomingMessage<>(StringResponseHandler.instance);
        redacted.setContentBlocks(List.of(new RedactedThinkingBlock("redacted"), new TextBlock("ANSWER")));
        context.getMessages().add(redacted);
        ConversationContext uncompacted = context.copy();
        List<Integer> blocksBefore = context.getMessages().stream().filter(OutgoingMessage.class::isInstance).map(message -> ((OutgoingMessage<?>)message).getContentBlocks().size()).toList();
        context.dropThinking();
        assertEquals(blocksBefore, context.getMessages().stream().filter(OutgoingMessage.class::isInstance).map(message -> ((OutgoingMessage<?>)message).getContentBlocks().size()).toList(),
                "no turn gains a block: a model that is handed the text of its own thinking may refuse the request");
        assertNull(((IncomingMessage<?>)context.getMessages().get(1)).thinkingText(), "the conversation holds none of the thinking text");
        assertEquals("reasoning about A", ((IncomingMessage<?>)uncompacted.getMessages().get(1)).thinkingText(), "a copy taken before reads it, the redacted block adding nothing");
        assertNull(((IncomingMessage<?>)uncompacted.getMessages().get(3)).thinkingText(), "and redacted thinking alone has no text to read");
    }

    @Test
    void aCompactionThatChangesNothingKeepsTheThinking() {
        ConversationContext context = TestModels.conversation(TestModels.small());
        context.getMessages().add(user("USER-QUESTION", false));
        context.getMessages().add(assistantThinking("looking", "A"));
        context.getMessages().add(results(true, "A"));
        List<Message> before = List.copyOf(context.getMessages());
        new CannedCompactor().compact(context, CompactionLevel.LIGHT);
        assertEquals(before, context.getMessages(), "LIGHT never touches the anchor, and here the anchor is the only exchange with a tool result");
        assertSame(before.get(1), context.getMessages().get(1), "the turn is the same instance");
        assertTrue(holdsThinking(context.getMessages().get(1)), "nothing ahead of the thinking changed, so it is still valid and stays");
    }

    @Test
    void moderateCollapsesEachCompactableExchange_callAndResultsTogether() {
        ConversationContext context = conversation();
        List<Message> before = List.copyOf(context.getMessages());
        new CannedCompactor().compact(context, CompactionLevel.MODERATE);
        List<Message> after = context.getMessages();
        assertSame(before.get(0), after.get(0), "the user question survives as the same instance");
        assertEquals(CANNED, after.get(1).getRawContent(), "exchange A is one summary");
        assertEquals(CANNED, after.get(2).getRawContent(), "exchange B is one summary");
        assertSame(before.get(5), after.get(3), "the final answer survives as the same instance");
        assertSame(before.get(6), after.get(4), "and so does the follow-up it pins");
        assertSame(before.get(7), after.get(5), "the anchor exchange is untouched");
        assertSame(before.get(8), after.get(6));
        assertEquals(7, after.size());
        LLMContextCompactor.requirePaired(after);
    }

    @Test
    void aggressiveCollapsesToOneSummary_andLeavesTheAnchorAsItIs() {
        ConversationContext context = conversation();
        List<Message> before = List.copyOf(context.getMessages());
        new CannedCompactor().compact(context, CompactionLevel.AGGRESSIVE);
        List<Message> after = context.getMessages();
        assertEquals(6, after.size(), "the three preserved messages, one summary, the anchor's call and its results");
        assertSame(before.get(0), after.get(0));
        assertSame(before.get(5), after.get(1));
        assertSame(before.get(6), after.get(2));
        assertTrue(after.get(3).getRawContent().contains("=== CONVERSATION SUMMARY ==="));
        assertSame(before.get(7), after.get(4), "the anchor's results are what the model is about to read: the exchange stays as it is");
        assertSame(before.get(8), after.get(5));
        LLMContextCompactor.requirePaired(after);
    }

    @Test
    void maximumCollapsesToOneSummary_andSummarizesTheToolAnchorOnItsOwn() {
        ConversationContext context = conversation();
        List<Message> before = List.copyOf(context.getMessages());
        new CannedCompactor().compact(context, CompactionLevel.MAXIMUM);
        List<Message> after = context.getMessages();
        assertEquals(5, after.size(), "the three preserved messages, one summary, the recent exchange");
        assertSame(before.get(0), after.get(0));
        assertSame(before.get(5), after.get(1));
        assertSame(before.get(6), after.get(2));
        Message summary = after.get(3);
        assertTrue(summary.getRawContent().contains("=== CONVERSATION SUMMARY ==="));
        assertTrue(summary.getRawContent().contains(CANNED));
        assertInstanceOf(OutgoingMessage.class, summary, "a summary derives from untrusted content and must ride a user turn, never system");
        assertEquals("user", summary.getRole(), "the summary's role IS user, not merely outgoing");
        assertTrue(after.get(4).getRawContent().startsWith("[Recent exchange]"),
                "an anchor that carries tool results is summarized together with the call that asked for them");
        assertNull(((OutgoingMessage<?>) summary).getResponseHandler(),
                "a summary is history no model answers: it carries no handler, so no reply instructions are rendered after it");
        OutgoingMessage<?> replaced = (OutgoingMessage<?>) before.get(8);
        OutgoingMessage<?> recent = (OutgoingMessage<?>) after.get(4);
        assertSame(replaced.getResponseHandler(), recent.getResponseHandler(),
                "the message that replaces the turn about to be answered asks for the same answer");
        assertEquals(replaced.getRequestedOutputTokens(), recent.getRequestedOutputTokens(),
                "and for the same output budget");
        LLMContextCompactor.requirePaired(after);
    }

    /** The mark of a message names the first level that may shorten it: each level reaches its own mark and every milder one, and no level reaches NEVER. */
    @Test
    void aLevelReachesTheMarkOfItsOwnLevelAndOfEveryMilderOne_andNoLevelReachesNever() {
        Map<CompactionLevel, Set<CompactFrom>> reached = Map.of(
                CompactionLevel.LIGHT, Set.of(CompactFrom.LIGHT),
                CompactionLevel.MODERATE, Set.of(CompactFrom.LIGHT, CompactFrom.MODERATE),
                CompactionLevel.AGGRESSIVE, Set.of(CompactFrom.LIGHT, CompactFrom.MODERATE, CompactFrom.AGGRESSIVE),
                CompactionLevel.MAXIMUM, Set.of(CompactFrom.LIGHT, CompactFrom.MODERATE, CompactFrom.AGGRESSIVE, CompactFrom.MAXIMUM));
        for (CompactionLevel level : CompactionLevel.values()) {
            for (CompactFrom mark : CompactFrom.values()) {
                assertEquals(reached.get(level).contains(mark), level.reaches(mark), level + " and a message marked " + mark);
            }
        }
        assertEquals(CompactFrom.MAXIMUM, CompactFrom.later(CompactFrom.MAXIMUM, CompactFrom.LIGHT), "of two marks the later keeps a message longer");
        assertEquals(CompactFrom.NEVER, CompactFrom.later(CompactFrom.AGGRESSIVE, CompactFrom.NEVER));
    }

    /** An exchange stays word for word, call and results, at every level before the one its mark names, and is shortened at that level and after it; either message of it holds both. */
    @Test
    void anExchangeIsShortenedFromTheLevelItsLatestMarkNames_andStaysTheVeryMessagesItWasBefore() {
        Map<CompactFrom, List<CompactionLevel>> keptAt = new LinkedHashMap<>();
        keptAt.put(CompactFrom.MODERATE, List.of(CompactionLevel.LIGHT));
        keptAt.put(CompactFrom.AGGRESSIVE, List.of(CompactionLevel.LIGHT, CompactionLevel.MODERATE));
        keptAt.put(CompactFrom.MAXIMUM, List.of(CompactionLevel.LIGHT, CompactionLevel.MODERATE, CompactionLevel.AGGRESSIVE));
        keptAt.put(CompactFrom.NEVER, List.of(CompactionLevel.values()));
        // the mark on the call of the first exchange (1), then on its results (2): either holds both
        for (int marked : List.of(1, 2)) {
            for (Map.Entry<CompactFrom, List<CompactionLevel>> entry : keptAt.entrySet()) {
                for (CompactionLevel level : CompactionLevel.values()) {
                    ConversationContext context = conversation();
                    context.getMessages().get(marked).setCompactFrom(entry.getKey());
                    List<Message> before = List.copyOf(context.getMessages());
                    new CannedCompactor().compact(context, level);
                    List<Message> after = context.getMessages();
                    String when = "message " + marked + " marked " + entry.getKey() + ", compacted at " + level;
                    if (entry.getValue().contains(level)) {
                        assertTrue(after.contains(before.get(1)) && after.contains(before.get(2)), "the exchange is the very messages it was: " + when);
                        assertNotEquals(CANNED, payloadOf(before.get(2), "A"), "and its result is as the tool returned it: " + when);
                    }
                    else {
                        assertFalse(after.contains(before.get(1)) || after.contains(before.get(2)), "the exchange became a summary: " + when);
                    }
                    assertTrue(after.contains(before.get(0)), "a message marked NEVER beside it keeps its place: " + when);
                    LLMContextCompactor.requirePaired(after);
                }
            }
        }
    }

    @Test
    void anAnchorPinnedByANonCompactableMessageStaysVerbatimAtMaximum_toolResultsOrNot() {
        ConversationContext context = conversation();
        context.getMessages().get(8).setCompactFrom(CompactFrom.NEVER);
        List<Message> before = List.copyOf(context.getMessages());
        new CannedCompactor().compact(context, CompactionLevel.MAXIMUM);
        List<Message> after = context.getMessages();
        assertSame(before.get(7), after.get(after.size() - 2), "the call whose results are preserved stays with them");
        assertSame(before.get(8), after.getLast(), "preserved results close the transcript as they are, never as a [Recent exchange] summary");
        LLMContextCompactor.requirePaired(after);
    }

    @Test
    void theOpeningIsCompactedMessageByMessage_itsPinnedMessagesKeepTheirPlace() {
        ConversationContext context = TestModels.conversation(TestModels.small());
        context.getMessages().add(user("BACKGROUND", true));
        context.getMessages().add(user("USER-QUESTION", false));
        context.getMessages().add(assistantCalling("looking", true, "A"));
        context.getMessages().add(results(true, "A"));
        context.getMessages().add(assistant("ASSISTANT-ANSWER", true));
        context.getMessages().add(user("LATEST", true));
        List<Message> before = List.copyOf(context.getMessages());
        new CannedCompactor().compact(context, CompactionLevel.MODERATE);
        List<Message> moderate = context.getMessages();
        assertEquals(CANNED, moderate.get(0).getRawContent(), "the opening's compactable message collapses into one summary where it stood");
        assertSame(before.get(1), moderate.get(1), "the pinned opening message keeps its place");
        assertEquals(CANNED, moderate.get(2).getRawContent(), "exchange A is one summary");
        assertSame(before.get(4), moderate.get(3), "the anchor is untouched");
        assertSame(before.get(5), moderate.get(4));
        ConversationContext again = TestModels.conversation(TestModels.small());
        again.getMessages().addAll(before);
        new CannedCompactor().compact(again, CompactionLevel.AGGRESSIVE);
        List<Message> aggressive = again.getMessages();
        assertSame(before.get(1), aggressive.get(0), "the pinned opening message leads, verbatim");
        assertTrue(aggressive.get(1).getRawContent().contains("=== CONVERSATION SUMMARY ==="), "the compactable opening message joined the one summary");
        assertFalse(aggressive.contains(before.get(0)));
        assertSame(before.get(4), aggressive.get(2), "a plain-text anchor stays");
        assertSame(before.get(5), aggressive.get(3));
    }

    @Test
    void theLastMessageACompactionWritesAheadOfTheAnsweredExchangePrefersToEndAStoredPrefix() {
        for (CompactionLevel level : CompactionLevel.values()) {
            ConversationContext context = conversation();
            List<Message> before = List.copyOf(context.getMessages());
            Set<Message> given = Collections.newSetFromMap(new IdentityHashMap<>());
            given.addAll(before);
            new CannedCompactor().compact(context, level);
            List<Message> after = context.getMessages();
            List<Message> written = after.stream().filter(message -> !given.contains(message)).toList();
            assertFalse(written.isEmpty(), level + " wrote messages");
            // MAXIMUM replaces the answered exchange by one message, the last: it is the end of the conversation, which the provider's client marks itself
            List<Message> settled = level == CompactionLevel.MAXIMUM ? written.subList(0, written.size() - 1) : written;
            Message last = settled.getLast();
            assertEquals(Cacheability.PREFERRED, last.getCacheability(),
                    level + ": everything up to the last message the compaction wrote is settled, so a stored prefix ending there is read again whatever becomes of the later turns");
            for (Message message : written) {
                if (message != last) {
                    assertNull(message.getCacheability(), level + ": every other message it wrote takes its conversation's default");
                }
            }
            for (Message message : after) {
                if (given.contains(message)) {
                    assertNull(message.getCacheability(), level + ": a message the compaction was given keeps what it states, here nothing");
                }
            }
        }
    }

    @Test
    void aCompactionThatChangesNothingMarksNothing() {
        ConversationContext context = TestModels.conversation(TestModels.small());
        context.getMessages().add(user("USER-QUESTION", false));
        context.getMessages().add(assistant("answer", false));
        context.getMessages().add(user("FOLLOW-UP", false));
        new CannedCompactor().compact(context, CompactionLevel.LIGHT);
        for (Message message : context.getMessages()) {
            assertNull(message.getCacheability(), "no tool result to summarize, so nothing was written and nothing is marked");
        }
    }

    @Test
    void aShrunkenMessageCarriesEverythingButItsBlocks() {
        OutgoingMessage<String> original = new OutgoingMessage<>(StringResponseHandler.instance);
        original.setRole("user");
        original.setMessageId("msg-7");
        original.setTimestamp(java.time.Instant.parse("2026-10-10T10:00:00Z"));
        original.setCompactFrom(CompactFrom.NEVER);
        original.setAppAuthored(true);
        original.setCacheability(Cacheability.PREFERRED);
        original.setRequestedOutputTokens(1234);
        original.addToolResult("A", "payload", true);
        List<ContentBlock> shrunk = List.of(new ToolResultBlock("A", "summary", true));
        OutgoingMessage<String> copy = OutgoingMessage.copyWithBlocks(original, shrunk);
        assertEquals(shrunk, copy.getContentBlocks(), "the given blocks");
        assertEquals("msg-7", copy.getMessageId(), "the same identity");
        assertEquals(original.getTimestamp(), copy.getTimestamp());
        assertEquals("user", copy.getRole());
        assertEquals(Cacheability.PREFERRED, copy.getCacheability(), "what it states about the cache travels");
        assertEquals(CompactFrom.NEVER, copy.getCompactFrom(), "compactability travels");
        assertTrue(copy.isAppAuthored(), "authorship travels");
        assertEquals(1234, copy.getRequestedOutputTokens(), "the per-call output override travels");
        assertSame(original.getResponseHandler(), copy.getResponseHandler(), "and the handler");
    }

    @Test
    void tooLittleToCompact_isReturnedAsItIs() {
        ConversationContext two = TestModels.conversation(TestModels.small());
        two.getMessages().add(user("q", true));
        two.getMessages().add(assistant("a", true));
        List<Message> before = List.copyOf(two.getMessages());
        assertSame(two, new CannedCompactor().compact(two, CompactionLevel.AGGRESSIVE));
        assertEquals(before, two.getMessages(), "fewer than three messages: nothing to compact");
        ConversationContext noAnchor = TestModels.conversation(TestModels.small());
        noAnchor.getMessages().add(user("q", true));
        noAnchor.getMessages().add(assistantCalling("looking", true, "A"));
        noAnchor.getMessages().add(results(true, "A"));
        noAnchor.getMessages().add(assistant("answer", true));
        List<Message> original = List.copyOf(noAnchor.getMessages());
        new CannedCompactor().compact(noAnchor, CompactionLevel.AGGRESSIVE);
        assertEquals(original, noAnchor.getMessages(), "a transcript that ends on the assistant has no outgoing turn to anchor on: untouched");
    }

    @Test
    void compactionReturnsTheSameConversation_withItsObjectiveAndToolsAsTheyWere() {
        ConversationContext context = conversation();
        context.putMainObjective("task", "OBJECTIVE-MARKER");
        context.addTool(new ToolDefinitionBlock("search", "finds things", "{\"type\":\"object\"}"));
        GenericContentFormatter formatter = new GenericContentFormatter();
        PreparedConversation before = context.render(formatter, false);
        assertSame(context, new CannedCompactor().compact(context, CompactionLevel.AGGRESSIVE), "the list is rewritten in place; the conversation is the same object");
        PreparedConversation after = context.render(formatter, false);
        assertEquals(before.systemText(), after.systemText(), "the objective is not compaction's business");
        assertEquals(before.toolDefinitions(), after.toolDefinitions(), "nor are the tools");
    }

    @Test
    void exchangesAgeFromOldestToNewest_asTheirIndexOverTheCount() {
        List<LLMContextCompactor.Exchange> exchanges = LLMContextCompactor.exchanges(conversation().getMessages());
        for (int i = 0; i < exchanges.size(); i++) {
            assertEquals((double)i / exchanges.size(), exchanges.get(i).ageWeight, 1e-12, "exchange " + i);
        }
    }

    @Test
    void maximumIsAggressiveWithTheNewestExchangeSummarizedToo_untilGh1DefinesWhatMoreItMayTouch() {
        ConversationContext aggressive = conversation();
        ConversationContext maximum = conversation();
        new CannedCompactor().compact(aggressive, CompactionLevel.AGGRESSIVE);
        new CannedCompactor().compact(maximum, CompactionLevel.MAXIMUM);
        assertEquals(aggressive.getMessages().subList(0, 4).stream().map(Message::getRawContent).toList(),
                maximum.getMessages().subList(0, 4).stream().map(Message::getRawContent).toList(),
                "up to the newest exchange MAXIMUM produces the AGGRESSIVE shape");
        assertEquals(6, aggressive.getMessages().size(), "AGGRESSIVE ends with the newest exchange as it was");
        assertEquals(5, maximum.getMessages().size(), "MAXIMUM ends with one summary of it; what it may touch beyond that is open on gh-1");
    }

    @Test
    void aggressiveKeepsAPlainTextAnchorAsItIs() {
        ConversationContext context = conversation();
        context.getMessages().add(assistant("intermediate", true));
        context.getMessages().add(user("LATEST", true));
        List<Message> before = List.copyOf(context.getMessages());
        new CannedCompactor().compact(context, CompactionLevel.AGGRESSIVE);
        List<Message> after = context.getMessages();
        assertSame(before.getLast(), after.getLast(), "a text anchor closes the transcript untouched");
        assertSame(before.get(before.size() - 2), after.get(after.size() - 2), "with the assistant turn it answers");
    }

    @Test
    void aNonCompactableResultsTurnPinsItsCall_andANonCompactableCallPinsItsResults() {
        ConversationContext pinnedByResults = conversation();
        pinnedByResults.getMessages().get(2).setCompactFrom(CompactFrom.NEVER);
        List<Message> before = List.copyOf(pinnedByResults.getMessages());
        new CannedCompactor().compact(pinnedByResults, CompactionLevel.MODERATE);
        assertTrue(pinnedByResults.getMessages().contains(before.get(1)), "the call whose results are preserved is preserved with them");
        assertTrue(pinnedByResults.getMessages().contains(before.get(2)));
        new CannedCompactor().compact(pinnedByResults, CompactionLevel.AGGRESSIVE);
        assertTrue(pinnedByResults.getMessages().contains(before.get(1)), "at AGGRESSIVE too");
        assertTrue(pinnedByResults.getMessages().contains(before.get(2)));
        LLMContextCompactor.requirePaired(pinnedByResults.getMessages());

        ConversationContext pinnedByCall = conversation();
        pinnedByCall.getMessages().get(3).setCompactFrom(CompactFrom.NEVER);
        List<Message> original = List.copyOf(pinnedByCall.getMessages());
        new CannedCompactor().compact(pinnedByCall, CompactionLevel.LIGHT);
        assertNotEquals(CANNED, payloadOf(pinnedByCall.getMessages().get(4), "B"), "results answering a preserved call are not shrunk");
        new CannedCompactor().compact(pinnedByCall, CompactionLevel.AGGRESSIVE);
        assertTrue(pinnedByCall.getMessages().contains(original.get(3)));
        assertTrue(pinnedByCall.getMessages().contains(original.get(4)), "the results a preserved call asked for are preserved with it");
        LLMContextCompactor.requirePaired(pinnedByCall.getMessages());
    }

    /**
     * A model with no tool channel writes its calls inside its text. The turn holds each as a
     * block marked as taken from text, so its results pair with it as with any other call.
     */
    @Test
    void aConversationWhoseCallsWereWrittenAsTextCompactsAtEveryLevel() {
        for (CompactionLevel level : new CompactionLevel[] {CompactionLevel.LIGHT, CompactionLevel.MODERATE, CompactionLevel.AGGRESSIVE, CompactionLevel.MAXIMUM}) {
            ConversationContext context = TestModels.conversation(TestModels.small());
            context.getMessages().add(user("USER-QUESTION", false));
            context.getMessages().add(assistantCallingInText(true, "search#1"));
            context.getMessages().add(results(true, "search#1"));
            context.getMessages().add(assistantCallingInText(true, "search#1", "search#2"));
            context.getMessages().add(results(true, "search#1", "search#2"));
            context.getMessages().add(assistant("ASSISTANT-ANSWER", false));
            context.getMessages().add(user("FOLLOW-UP", false));
            context.getMessages().add(assistantCallingInText(true, "search#1"));
            context.getMessages().add(results(true, "search#1"));
            LLMContextCompactor.requirePaired(context.getMessages());
            new CannedCompactor().compact(context, level);
            LLMContextCompactor.requirePaired(context.getMessages());
            if (level == CompactionLevel.LIGHT) {
                assertEquals(CANNED, payloadOf(context.getMessages().get(2), "search#1"), "the result shrank under the id minted for its call");
            }
        }
    }

    static IncomingMessage<String> assistantCallingInText(boolean compactable, String... mintedIds) {
        String text = "{ \"final_answer\": false, \"tool_calls\": [ { \"tool_name\": \"search\", \"input\": {} } ] }";
        IncomingMessage<String> msg = new IncomingMessage<>(StringResponseHandler.instance);
        List<ContentBlock> blocks = new ArrayList<>();
        blocks.add(new TextBlock(text));
        for (String id : mintedIds) {
            blocks.add(new ToolUseBlock(id, "search", "{}", true));
        }
        msg.setContentBlocks(blocks);
        msg.overwriteRawContent(text);
        msg.setCompactFrom(compactable ? CompactFrom.LIGHT : CompactFrom.NEVER);
        return msg;
    }

    @Test
    void thePairingCheckRefusesAnOrphanOnEitherSide() {
        List<Message> orphanCall = List.of(user("q", true), assistantCalling("x", true, "A"), user("not a result", true));
        IllegalStateException call = assertThrows(IllegalStateException.class, () -> LLMContextCompactor.requirePaired(orphanCall));
        assertTrue(call.getMessage().contains("tool_use A"), call.getMessage());
        List<Message> orphanResult = List.of(user("q", true), assistant("plain", true), results(true, "B"));
        IllegalStateException result = assertThrows(IllegalStateException.class, () -> LLMContextCompactor.requirePaired(orphanResult));
        assertTrue(result.getMessage().contains("tool_result B"), result.getMessage());
        LLMContextCompactor.requirePaired(conversation().getMessages());
    }

    /** Compactor whose every summary call fails - the failure-discipline fixture. */
    static final class FailingCompactor extends LLMContextCompactor {
        final UncorrectableRuntimeLLMException refusal =
                new UncorrectableRuntimeLLMException("Compaction LLM returned no summary - cannot compact the context");

        FailingCompactor() {
            super(ROOT);
        }

        @Override
        Map<CompactionTask, String> runSummaries(List<CompactionTask> tasks, List<Message> messages) {
            return Map.of();
        }

        @Override
        String summarize(SummaryPrompt prompt, CompactionType type) {
            throw refusal;
        }
    }

    @Test
    void aFailedSummaryBelowMaximumIsBestEffort_theOriginalsSurvive() {
        ConversationContext light = conversation();
        List<Message> before = List.copyOf(light.getMessages());
        new FailingCompactor().compact(light, CompactionLevel.LIGHT);
        assertEquals(before, light.getMessages(), "LIGHT with no summaries changes nothing");
        ConversationContext aggressive = conversation();
        new FailingCompactor().compact(aggressive, CompactionLevel.AGGRESSIVE);
        assertEquals(before.size(), aggressive.getMessages().size(),
                "below MAXIMUM a failed summary degrades: the conversation is exactly as it arrived,"
                        + " never half-rewritten, and the caller decides whether a harsher level follows");
    }

    @Test
    void maximumFailureIsNotBestEffort_theLLMReadablePropagates() {
        ConversationContext context = conversation();
        FailingCompactor compactor = new FailingCompactor();
        UncorrectableRuntimeLLMException surfaced = assertThrows(UncorrectableRuntimeLLMException.class,
                () -> compactor.compact(context, CompactionLevel.MAXIMUM),
                "MAXIMUM is the last line before the overflow refusal - its failure must be loud");
        assertSame(compactor.refusal, surfaced, "the LLM-readable failure travels as itself, not wrapped in a raw exception");
    }

    @Test
    void maximumWrapsACheckedCauseInItsRuntimeSibling_andARawCauseAsUncorrectable() {
        final class CheckedFailingCompactor extends LLMContextCompactor {
            final ExternalServiceException cause = new ExternalServiceException("summary model", "unreachable");

            CheckedFailingCompactor() {
                super(ROOT);
            }

            @Override
            String summarize(SummaryPrompt prompt, CompactionType type) throws Exception {
                throw cause;
            }
        }
        CheckedFailingCompactor checked = new CheckedFailingCompactor();
        UncorrectableRuntimeLLMException rewrapped = assertThrows(UncorrectableRuntimeLLMException.class,
                () -> checked.compact(conversation(), CompactionLevel.MAXIMUM));
        assertSame(checked.cause, rewrapped.getCause(), "a checked LLM-readable cause rides its runtime sibling, cause intact");
        assertEquals(checked.cause.getLLMMessage(), rewrapped.getLLMMessage(), "with the same message for the model");
        final class RawFailingCompactor extends LLMContextCompactor {
            final RuntimeException cause = new IllegalStateException("disk gone");

            RawFailingCompactor() {
                super(ROOT);
            }

            @Override
            String summarize(SummaryPrompt prompt, CompactionType type) {
                throw cause;
            }
        }
        RawFailingCompactor raw = new RawFailingCompactor();
        UncorrectableRuntimeLLMException wrapped = assertThrows(UncorrectableRuntimeLLMException.class,
                () -> raw.compact(conversation(), CompactionLevel.MAXIMUM));
        assertSame(raw.cause, wrapped.getCause(), "anything else becomes uncorrectable with its cause");
        assertTrue(wrapped.getMessage().contains("MAXIMUM compaction failed"), wrapped.getMessage());
    }

    @Test
    void anInterruptIsNeverBestEffort_itPropagatesAndReRaisesTheFlag() {
        final class InterruptingCompactor extends LLMContextCompactor {
            InterruptingCompactor() {
                super(ROOT);
            }

            @Override
            String summarize(SummaryPrompt prompt, CompactionType type) throws Exception {
                throw new InterruptedException("turn cancelled");
            }
        }
        ConversationContext context = conversation();
        try {
            assertThrows(UncorrectableRuntimeLLMException.class,
                    () -> new InterruptingCompactor().compact(context, CompactionLevel.AGGRESSIVE),
                    "a dying turn must stop compacting - even a best-effort level propagates the interrupt");
            assertTrue(Thread.currentThread().isInterrupted(), "the interrupt flag is re-raised, never eaten");
        }
        finally {
            assertTrue(Thread.interrupted(), "clear the flag so the next test starts clean");
        }
    }

    @Test
    void compactionNeverTouchesTheArtifactRegistry() {
        ConversationContext context = conversation();
        ai.redouble.nucleo.harness.artifacts.WebPageArtifact artifact = new ai.redouble.nucleo.harness.artifacts.WebPageArtifact();
        artifact.setUrl("https://example.org/evidence");
        context.getArtifactRegistry().register(artifact);
        new CannedCompactor().compact(context, CompactionLevel.AGGRESSIVE);
        assertEquals(1, context.getArtifactRegistry().getAllArtifacts().size(),
                "compaction is a message-history operation - the registry is not its business");
    }

    @Test
    void aNonCompactableConversationIsNeverCompacted() {
        ConversationContext context = conversation();
        context.setCompactable(false);
        ContextWindowManager manager = new ContextWindowManager(TestModels.small(), ROOT, null, null);
        assertFalse(manager.needsCompaction(context, manager.estimate(context)),
                "conversation-level opt-out wins regardless of size");
    }

    /** Window manager whose compactions run a compactor the test controls. */
    static final class ManagedWindow extends ContextWindowManager {
        private final ContextCompactor compactor;

        ManagedWindow(ModelSpec model, ContextCompactor compactor) {
            super(model, ROOT, null, null);
            this.compactor = compactor;
        }

        @Override
        protected ContextCompactor newCompactor(ConversationContext uncompacted) {
            return compactor;
        }
    }

    /** A compactor that achieves nothing, for the paths on which no level is enough. */
    static final class FutileCompactor implements ContextCompactor {
        final List<String> steps = new ArrayList<>();

        @Override
        public ConversationContext compact(ConversationContext context, CompactionLevel level) {
            steps.add(level.name());
            return context;
        }

        @Override
        public ConversationContext summarizeExchanges(ConversationContext context, List<Integer> exchanges) {
            steps.add("exchanges " + exchanges.size());
            return context;
        }
    }

    private ConversationContext hugeConversation(int approxTokens) {
        ConversationContext context = TestModels.conversation(TestModels.small());
        // one big user turn, sized by the model's own counter, takes the context over any threshold
        String unit = "The quick brown fox jumps over the lazy dog. ";
        int unitTokens = TestModels.small().tokenCounter().countTokens(unit);
        context.getMessages().add(user(unit.repeat(approxTokens / unitTokens + 1), true));
        context.getMessages().add(assistant("a", true));
        context.getMessages().add(user("latest", true));
        return context;
    }

    @Test
    void aConversationNoLevelBringsWithinTheModelsContextIsRefused_afterAggressiveAndMaximum_namingTheParts() {
        ModelSpec model = TestModels.small();
        int beyondEverything = model.getMaxContextTokens() + 50_000;
        FutileCompactor futile = new FutileCompactor();
        ManagedWindow manager = new ManagedWindow(model, futile);
        ConversationContext huge = hugeConversation(beyondEverything);
        ContextOverflowException overflow = assertThrows(ContextOverflowException.class,
                () -> manager.ensureFits(huge, manager.estimate(huge)),
                "when nothing can shrink and the model limit is exceeded, the overflow is loud");
        assertEquals(List.of("AGGRESSIVE", "MAXIMUM"), futile.steps,
                "the levels that could bring it within the model's limit were attempted first; no tool result and no exchange stands before the newest one, so no milder level was planned");
        assertTrue(overflow.getMessage().contains(ContextPart.MESSAGES.name()), "the refusal says which part filled the window: " + overflow.getMessage());
        assertTrue(overflow.getLLMMessage().contains("Start a new conversation"), "the model is told what it can do about it: " + overflow.getLLMMessage());
        assertFalse(overflow.isCorrectable(), "no parameter change fixes a conversation that cannot fit");
    }

    /** A conversation whose opening is over the room of the history yet inside the model's hard context, so a compaction runs and its result is accepted. */
    private ConversationContext conversationPastTheTrigger(ContextWindowManager manager) {
        int target = manager.effectiveLimit() + manager.effectiveLimit() / 10 + 2_000;
        int measured = manager.estimate(hugeConversation(target)).inputTokens();
        // the repeated unit tokenizes a little tighter than one copy of it, so size by the measured ratio
        ConversationContext context = hugeConversation((int)((long)target * target / measured));
        TokenLedger estimate = manager.estimate(context);
        assertTrue(manager.needsCompaction(context, estimate), "fixture: the history before the newest exchange is over its room, at " + estimate.inputTokens());
        assertTrue(estimate.inputTokens() <= TestModels.small().getMaxContextTokens(), "fixture: inside the model's hard context at " + estimate.inputTokens());
        return context;
    }

    /**
     * A conversation LIGHT is planned for: a question and twelve exchanges of one tool result
     * each. The eleven before the newest are over the room of the history as the tool
     * returned them, and under the aim with each result counted as one summary.
     */
    private ConversationContext conversationLightIsPlannedFor(ContextWindowManager manager) {
        ConversationContext context = TestModels.conversation(TestModels.small());
        context.getMessages().add(user("USER-QUESTION", false));
        // the repeated unit tokenizes about a tenth tighter than one copy of it
        int each = (int)((manager.effectiveLimit() + manager.effectiveLimit() / 10) / 11 * 1.15);
        for (int i = 1; i <= 12; i++) {
            addExchange(context, "E" + i, each);
        }
        TokenLedger estimate = manager.estimate(context);
        assertTrue(manager.needsCompaction(context, estimate), "fixture: the history before the newest exchange is over its room, at " + estimate.inputTokens());
        assertEquals(CompactionLevel.LIGHT, manager.plan(context, estimate).level(), "fixture: eleven summaries of a result are under the aim of " + manager.aim(estimate));
        return context;
    }

    /**
     * A compactor that records the steps it was asked for. The level it shrinks at runs for
     * real with canned summaries, every other level leaves the conversation as it was, and
     * each exchange asked for becomes one short message.
     */
    static final class RecordingCompactor implements ContextCompactor {
        final List<String> steps = new ArrayList<>();
        private final CompactionLevel shrinksAt;

        RecordingCompactor(CompactionLevel shrinksAt) {
            this.shrinksAt = shrinksAt;
        }

        @Override
        public ConversationContext compact(ConversationContext context, CompactionLevel level) {
            steps.add(level.name());
            // the level that shrinks runs for real, its summaries canned; every other level leaves the conversation as it was
            return level == shrinksAt ? new CannedCompactor().compact(context, level) : context;
        }

        @Override
        public ConversationContext summarizeExchanges(ConversationContext context, List<Integer> exchanges) {
            steps.add("exchanges " + exchanges.size());
            List<Message> messages = context.getMessages();
            for (LLMContextCompactor.Exchange exchange : LLMContextCompactor.summarizableExchanges(LLMContextCompactor.exchanges(messages)).reversed()) {
                if (exchanges.contains(exchange.startIdx)) {
                    messages.subList(exchange.startIdx, exchange.startIdx + exchange.size()).clear();
                    messages.add(exchange.startIdx, user("SUMMARY-OF-AN-EXCHANGE", true));
                }
            }
            return context;
        }
    }

    /** One exchange of about the given size: the model calls a tool, and the result fills it. */
    static void addExchange(ConversationContext context, String toolUseId, int approxTokens) {
        String unit = "The quick brown fox jumps over the lazy dog. ";
        int unitTokens = TestModels.small().tokenCounter().countTokens(unit);
        context.getMessages().add(assistantCalling("looking", true, toolUseId));
        OutgoingMessage<String> results = new OutgoingMessage<>(StringResponseHandler.instance);
        results.setRole("user");
        results.addToolResult(toolUseId, unit.repeat(approxTokens / unitTokens + 1), false);
        context.getMessages().add(results);
    }

    /**
     * A question and the given number of exchanges before a newest one, each with two tool
     * results. The earlier exchanges are over the room of the history as the tools returned
     * them. Returned with the size of one result.
     */
    private static ConversationContext exchangesOfTwoResults(ContextWindowManager manager, int earlier) {
        ConversationContext context = TestModels.conversation(TestModels.small());
        context.getMessages().add(user("USER-QUESTION", false));
        String unit = "The quick brown fox jumps over the lazy dog. ";
        int unitTokens = TestModels.small().tokenCounter().countTokens(unit);
        // the repeated unit tokenizes about a tenth tighter than one copy of it, so the earlier results are sized a fifth over the room to land over it
        int each = (int)(manager.effectiveLimit() * 1.2 / (2 * earlier) * 1.15);
        for (int i = 1; i <= earlier + 1; i++) {
            context.getMessages().add(assistantCalling("looking", true, "A" + i, "B" + i));
            OutgoingMessage<String> results = new OutgoingMessage<>(StringResponseHandler.instance);
            results.setRole("user");
            results.addToolResult("A" + i, unit.repeat(each / unitTokens + 1), false);
            results.addToolResult("B" + i, unit.repeat(each / unitTokens + 1), false);
            context.getMessages().add(results);
        }
        return context;
    }

    /**
     * The rule a compaction decides by, before any summary is asked for. The aim is for the
     * history before the newest exchange. When that history is over the aim with each tool
     * result counted as one summary, and within it with exchanges counted as one summary
     * each, LIGHT runs and then the oldest exchanges become one summary each, only as many
     * as the aim needs. The exchanges after them stay as LIGHT left them, and no harsher
     * level runs.
     */
    @Test
    void whenTheSummariesOfResultsAreOverTheAimTheOldestExchangesAreSummarizedOnlyAsFarAsItNeeds_andNoHarsherLevelRuns() throws Exception {
        ModelSpec model = TestModels.small();
        RecordingCompactor compactor = new RecordingCompactor(CompactionLevel.LIGHT);
        ManagedWindow manager = new ManagedWindow(model, compactor);
        // so many results before the newest exchange that their summaries alone, at what a summary is counted as, are three thousand tokens over the aim
        int earlier = (manager.aim(manager.estimate(TestModels.conversation(model))) / ContextWindowManager.SUMMARY_TOKENS + 3) / 2 + 1;
        ConversationContext context = exchangesOfTwoResults(manager, earlier);
        TokenLedger estimate = manager.estimate(context);
        int aim = manager.aim(estimate);
        assertTrue(manager.needsCompaction(context, estimate), "fixture: the history before the newest exchange is over its room, at " + estimate.inputTokens());
        ContextWindowManager.Plan plan = manager.plan(context, estimate);
        assertEquals(CompactionLevel.MODERATE, plan.level(), "the summaries of " + 2 * earlier + " results are over the aim of " + aim + ", and the summaries of exchanges are within it");
        int summarized = plan.exchanges().size();
        assertTrue(summarized >= 1 && summarized < earlier, "some of the " + earlier + " earlier exchanges are chosen and not all of them: " + summarized);
        List<Integer> oldest = new ArrayList<>();
        for (int i = 0; i < summarized; i++) {
            // the question, then two messages for each exchange
            oldest.add(1 + 2 * i);
        }
        assertEquals(oldest, plan.exchanges(), "the exchanges chosen are the oldest");
        assertTrue(plan.expected() <= aim, "the plan expects the history before the newest exchange at the aim, at " + plan.expected());
        assertTrue(plan.expected() > aim - ContextWindowManager.SUMMARIZED_FROM, "and no further than one exchange under it: an exchange of two summaries counted as one frees less than that");
        List<Message> before = List.copyOf(context.getMessages());
        manager.ensureFits(context, estimate);
        assertEquals(List.of("LIGHT", "exchanges " + summarized), compactor.steps, "LIGHT, then the exchanges the plan chose, and nothing after them");
        TokenLedger left = manager.estimate(context);
        int earlierLeft = ContextWindowManager.history(left) - manager.newestExchangeTokens(context, left);
        assertTrue(earlierLeft <= aim, "the history before the newest exchange is left at the aim, at " + earlierLeft);
        assertEquals(1 + summarized + 2 * (earlier + 1 - summarized), context.getMessages().size(), "the question, one summary for each exchange summarized, and the other exchanges of two messages each");
        assertSame(before.get(1 + 2 * summarized), context.getMessages().get(1 + summarized), "the turn of the model in the first exchange not summarized stands where the summaries end");
        assertSame(before.get(before.size() - 2), context.getMessages().get(context.getMessages().size() - 2), "and the newest exchange is untouched");
        assertSame(before.getLast(), context.getMessages().getLast());
    }

    /** A summary that exists is counted as it is: results an earlier compaction summarized are not planned to shrink again, so LIGHT is not the plan for a history that is over its aim with them. */
    @Test
    void aResultAnEarlierCompactionSummarizedIsCountedAsItIs_andLightIsNotPlannedForIt() {
        ModelSpec model = TestModels.small();
        ManagedWindow manager = new ManagedWindow(model, new RecordingCompactor(null));
        ConversationContext context = conversationLightIsPlannedFor(manager);
        List<Message> messages = context.getMessages();
        for (int i = 0; i < messages.size() - 2; i++) {
            if (messages.get(i) instanceof OutgoingMessage<?> outgoing && outgoing.getContentBlocks().getFirst() instanceof ToolResultBlock result) {
                messages.set(i, OutgoingMessage.copyWithBlocks(outgoing, List.of(new ToolResultBlock(result.toolUseId(), result.resultJson(), result.isError(), true))));
            }
        }
        ContextWindowManager.Plan plan = manager.plan(context, manager.estimate(context));
        assertEquals(CompactionLevel.MODERATE, plan.level(), "the same results marked as summaries leave LIGHT nothing to shorten, and the exchanges that hold them are summarized as units");
    }

    /**
     * A level that leaves more than the plan expected is not followed by a harsher one when
     * no compaction would be started for what it left: the next compaction comes sooner.
     */
    @Test
    void aLevelThatLeavesMoreThanPlannedIsNotFollowedByAHarsherOne() throws Exception {
        ModelSpec model = TestModels.small();
        List<String> steps = new ArrayList<>();
        String long_summary = "a summary three times as long as one is counted as. ".repeat(3 * ContextWindowManager.SUMMARY_TOKENS / 10);
        ContextCompactor verbose = new CannedCompactor() {
            @Override
            public ConversationContext compact(ConversationContext context, CompactionLevel level) {
                steps.add(level.name());
                return super.compact(context, level);
            }

            @Override
            Map<CompactionTask, String> runSummaries(List<CompactionTask> tasks, List<Message> messages) {
                Map<CompactionTask, String> results = new LinkedHashMap<>();
                for (CompactionTask task : tasks) {
                    results.put(task, long_summary);
                }
                return results;
            }
        };
        ManagedWindow manager = new ManagedWindow(model, verbose);
        ConversationContext context = conversationLightIsPlannedFor(manager);
        TokenLedger estimate = manager.estimate(context);
        manager.ensureFits(context, estimate);
        TokenLedger left = manager.estimate(context);
        int earlierLeft = ContextWindowManager.history(left) - manager.newestExchangeTokens(context, left);
        assertTrue(earlierLeft > manager.aim(left), "fixture: the summaries came out longer than counted, and the history before the newest exchange is over the aim, at " + earlierLeft);
        assertFalse(manager.needsCompaction(context, left), "fixture: and within its room");
        assertEquals(List.of("LIGHT"), steps, "LIGHT was the plan, and no harsher level followed it");
    }

    /** One earlier exchange and a newest exchange of the given sizes, as one copy of the unit counts; repeated, the unit tokenizes about a tenth tighter. */
    private static ConversationContext oneEarlierExchangeAndANewestOf(ModelSpec model, int earlier, int newest) {
        ConversationContext context = TestModels.conversation(model);
        context.getMessages().add(user("USER-QUESTION", false));
        addExchange(context, "A", earlier);
        addExchange(context, "B", newest);
        return context;
    }

    /**
     * A newest exchange larger than the aim is no reason for a harsher level: the aim is for
     * the history before it. The mildest level planned to bring that history to its aim is
     * the one that runs, and AGGRESSIVE does not make one summary of a history a milder
     * level shortens enough.
     */
    @Test
    void aNewestExchangeLargerThanTheAimIsNoReasonForAggressive_theMildestLevelThatShortensTheEarlierHistoryIsTheOneRun() throws Exception {
        ModelSpec model = TestModels.small();
        RecordingCompactor compactor = new RecordingCompactor(CompactionLevel.LIGHT);
        ManagedWindow manager = new ManagedWindow(model, compactor);
        // the repeated unit tokenizes about a tenth tighter than one copy of it, so the earlier exchange is sized a fifth over the room to land over it
        ConversationContext context = oneEarlierExchangeAndANewestOf(model, (int)(manager.effectiveLimit() * 1.2), (int)(manager.effectiveLimit() * 0.3));
        TokenLedger estimate = manager.estimate(context);
        assertTrue(estimate.inputTokens() < model.getMaxContextTokens() * ContextWindowManager.DEFAULT_COMPACTION_TRIGGER, "fixture: under the model's hard context at " + estimate.inputTokens());
        assertTrue(manager.needsCompaction(context, estimate), "fixture: the history before the newest exchange is over its room, at " + estimate.inputTokens());
        assertTrue(manager.newestExchangeTokens(context, estimate) > manager.aim(estimate), "fixture: the newest exchange alone is over the aim, at " + manager.newestExchangeTokens(context, estimate));
        Message newestCall = context.getMessages().get(3);
        Message newestResults = context.getMessages().get(4);
        manager.ensureFits(context, estimate);
        assertEquals(List.of("LIGHT"), compactor.steps, "the result of the one earlier exchange was summarized, and neither AGGRESSIVE nor MAXIMUM ran");
        assertSame(newestCall, context.getMessages().get(3), "the newest exchange is as it was");
        assertSame(newestResults, context.getMessages().get(4));
        assertFalse(manager.needsCompaction(context, manager.estimate(context)));
    }

    /**
     * When neither LIGHT nor the summaries of exchanges are planned to bring the earlier
     * history to its aim, AGGRESSIVE runs, and no milder level runs before it: here the
     * history before the newest exchange is one long opening, which only the one summary of
     * the whole history shortens. It leaves the newest exchange, so what it leaves is
     * accepted as soon as a compaction would not be started for it, and MAXIMUM, which would
     * summarize what the model has not read, does not run.
     */
    @Test
    void aHistoryNoMilderLevelIsPlannedToBringToTheAimGoesStraightToAggressive_andMaximumDoesNotRun() throws Exception {
        ModelSpec model = TestModels.small();
        RecordingCompactor compactor = new RecordingCompactor(CompactionLevel.AGGRESSIVE);
        ManagedWindow manager = new ManagedWindow(model, compactor);
        ConversationContext context = conversationPastTheTrigger(manager);
        Message newest = context.getMessages().getLast();
        manager.ensureFits(context, manager.estimate(context));
        assertEquals(List.of("AGGRESSIVE"), compactor.steps, "no tool result and no exchange stands before the newest, so no milder level was planned or run, and MAXIMUM did not run");
        assertSame(newest, context.getMessages().getLast(), "the newest exchange is as it was");
        assertFalse(manager.needsCompaction(context, manager.estimate(context)));
    }

    /**
     * MAXIMUM, which summarizes the newest exchange, runs only for a request that is past the
     * model's hard context times the trigger when everything before that exchange has been
     * shortened: the size of the newest exchange is no reason for it anywhere below that.
     */
    @Test
    void onlyARequestStillPastTheModelsHardContextAfterAggressiveGoesOnToMaximum() throws Exception {
        ModelSpec model = TestModels.small();
        RecordingCompactor compactor = new RecordingCompactor(CompactionLevel.MAXIMUM);
        ManagedWindow manager = new ManagedWindow(model, compactor);
        // a newest exchange that alone takes the request past the hard context times the trigger; the repeated unit tokenizes about a tenth tighter than one copy of it
        ConversationContext context = oneEarlierExchangeAndANewestOf(model, 30_000, (int)(model.getMaxContextTokens() * 0.96 * 1.1));
        TokenLedger estimate = manager.estimate(context);
        assertTrue(manager.newestExchangeTokens(context, estimate) > model.getMaxContextTokens() * ContextWindowManager.DEFAULT_COMPACTION_TRIGGER,
                "fixture: the newest exchange alone is past the model's hard context times the trigger, at " + manager.newestExchangeTokens(context, estimate));
        manager.ensureFits(context, estimate);
        assertEquals(List.of("AGGRESSIVE", "MAXIMUM"), compactor.steps, "no milder level leaves the request within the hard context, so the plan is AGGRESSIVE, and MAXIMUM follows because the newest exchange alone is past it");
        assertFalse(manager.needsCompaction(context, manager.estimate(context)));
    }

    /** A conversation LIGHT is planned to bring to the aim runs LIGHT alone. */
    @Test
    void aConversationThatLightIsPlannedToBringToTheAimRunsLightAlone() throws Exception {
        ModelSpec model = TestModels.small();
        RecordingCompactor compactor = new RecordingCompactor(CompactionLevel.LIGHT);
        ManagedWindow manager = new ManagedWindow(model, compactor);
        ConversationContext context = conversationLightIsPlannedFor(manager);
        manager.ensureFits(context, manager.estimate(context));
        assertEquals(List.of("LIGHT"), compactor.steps, "LIGHT was planned, and nothing ran after it");
        TokenLedger left = manager.estimate(context);
        assertTrue(ContextWindowManager.history(left) - manager.newestExchangeTokens(context, left) <= manager.aim(left), "the history before the newest exchange is at the aim");
    }

    /** The trigger is the margin kept at the model's hard context: a conversation past that context times the trigger is compacted though it is under the effective limit. */
    @Test
    void aConversationPastTheModelsHardContextTimesTheTriggerIsCompactedThoughUnderTheEffectiveLimit() {
        ModelSpec model = TestModels.small();
        // a comfort window as large as the model's context: the effective limit is the hard context
        ContextWindowManager manager = new ContextWindowManager(model, ROOT, model.getMaxContextTokens(), null);
        ConversationContext context = hugeConversation((int)(model.getMaxContextTokens() * 0.96 * 1.1));
        TokenLedger estimate = manager.estimate(context);
        assertTrue(estimate.inputTokens() > model.getMaxContextTokens() * ContextWindowManager.DEFAULT_COMPACTION_TRIGGER && estimate.inputTokens() <= manager.effectiveLimit(),
                "fixture: past the hard context times the trigger and under the effective limit, at " + estimate.inputTokens());
        assertTrue(manager.needsCompaction(context, estimate), "a request this close to the model's own limit is compacted, whatever the size of its newest exchange");
    }

    /** A long text for the system content, of about the given size by the model's own counter. */
    private static String briefOf(int approxTokens) {
        String unit = "The quick brown fox jumps over the lazy dog. ";
        return unit.repeat(approxTokens / TestModels.small().tokenCounter().countTokens(unit) + 1);
    }

    /**
     * The comfort window is a measure of the history. A conversation whose turns are under
     * it is left alone however long its system content, and the same tokens as turns are
     * compacted.
     */
    @Test
    void theComfortWindowMeasuresTheHistory_soALongSystemPromptBringsNoCompaction() {
        ModelSpec model = TestModels.small();
        int comfort = model.getMaxContextTokens() / 5;
        ContextWindowManager manager = new ContextWindowManager(model, ROOT, comfort, null);
        ConversationContext context = hugeConversation(comfort / 2);
        context.putMainObjective("brief", briefOf(2 * comfort));
        TokenLedger estimate = manager.estimate(context);
        assertTrue(estimate.inputTokens() > 2 * comfort, "fixture: the whole request is twice the comfort window, at " + estimate.inputTokens());
        assertTrue(estimate.inputTokens() < model.getMaxContextTokens() * ContextWindowManager.DEFAULT_COMPACTION_TRIGGER, "fixture: and inside the model's own context");
        assertTrue(ContextWindowManager.history(estimate) < comfort, "fixture: its turns are under the comfort window, at " + ContextWindowManager.history(estimate));
        assertEquals(comfort, manager.historyLimit(estimate), "the history has the whole comfort window");
        assertFalse(manager.needsCompaction(context, estimate), "so the conversation is not compacted for its system content");

        ConversationContext turns = hugeConversation(estimate.inputTokens());
        assertTrue(manager.needsCompaction(turns, manager.estimate(turns)), "the same tokens as turns are compacted");
    }

    /** Where the model's own context leaves the history less room than the comfort window, that room is the measure and the aim is taken from it. */
    @Test
    void whenTheModelsContextLeavesTheHistoryLessRoomThanTheComfortWindow_theAimIsTakenFromThatRoom() {
        ModelSpec model = TestModels.small();
        // a comfort window as large as the model's context, and system content that takes about half of it
        ContextWindowManager manager = new ContextWindowManager(model, ROOT, model.getMaxContextTokens(), null);
        ConversationContext context = hugeConversation(1_000);
        context.putMainObjective("brief", briefOf(model.getMaxContextTokens() / 2));
        TokenLedger estimate = manager.estimate(context);
        int fixed = estimate.inputTokens() - ContextWindowManager.history(estimate);
        assertTrue(fixed > model.getMaxContextTokens() / 3, "fixture: the system content takes a large share of the model's context, " + fixed);
        assertEquals(model.getMaxContextTokens() - fixed, manager.historyLimit(estimate), "the history has what the system content leaves of the model's context");
        assertEquals((int)(manager.historyLimit(estimate) * ContextWindowManager.AIM_FRACTION), manager.aim(estimate), "and a compaction aims at a fifth of that");
    }

    /** A compaction moves what was declared after the first call into the head before its first step, and measures the history without it. */
    @Test
    void aCompactionMovesAToolDeclaredAfterTheFirstCallIntoTheHead_andLeavesItInNoTurn() throws Exception {
        ModelSpec model = TestModels.small();
        RecordingCompactor compactor = new RecordingCompactor(CompactionLevel.LIGHT);
        ManagedWindow manager = new ManagedWindow(model, compactor);
        ConversationContext context = conversationLightIsPlannedFor(manager);
        GenericContentFormatter formatter = new GenericContentFormatter();
        ToolDefinitionBlock first = new ToolDefinitionBlock("first_tool", "initial", "{}");
        ToolDefinitionBlock late = new ToolDefinitionBlock("late_tool", "declared after the first call", "{}");
        context.addTool(first);
        context.prepareMessagesForLLM(formatter, false);
        context.addTool(late);
        assertEquals(List.of(first), context.prepareMessagesForLLM(formatter, false).toolDefinitions(), "fixture: the late tool is in a turn, and the head holds the first alone");

        manager.ensureFits(context, manager.estimate(context));
        assertEquals(List.of("LIGHT"), compactor.steps, "fixture: the compaction ran");
        assertEquals(List.of(first, late), context.prepareMessagesForLLM(formatter, false).toolDefinitions(), "the tool definitions of the next request hold both");
        for (Message message : context.getMessages()) {
            if (message instanceof OutgoingMessage<?> outgoing) {
                assertTrue(outgoing.getContentBlocks().stream().noneMatch(ToolDefinitionBlock.class::isInstance), "and no turn carries a definition: " + outgoing.getContentBlocks());
            }
        }
    }

    /** The tools and skills the model can ask for again are released once the history is one summary, after AGGRESSIVE and after MAXIMUM, and at no milder step. */
    @Test
    void theCatalogReleaseFollowsAggressiveAndMaximum_andNotACompactionThatEndsBeforeThem() throws Exception {
        ModelSpec model = TestModels.small();
        RecordingCompactor mild = new RecordingCompactor(CompactionLevel.LIGHT);
        ManagedWindow endsAtLight = new ManagedWindow(model, mild);
        endsAtLight.setCatalogReleaser(conversation -> mild.steps.add("release"));
        ConversationContext first = conversationLightIsPlannedFor(endsAtLight);
        endsAtLight.ensureFits(first, endsAtLight.estimate(first));
        assertEquals(List.of("LIGHT"), mild.steps, "a compaction that ends at LIGHT releases nothing");

        RecordingCompactor last = new RecordingCompactor(CompactionLevel.MAXIMUM);
        ManagedWindow reachesMaximum = new ManagedWindow(model, last);
        reachesMaximum.setCatalogReleaser(conversation -> last.steps.add("release"));
        ConversationContext second = conversationPastTheTrigger(reachesMaximum);
        reachesMaximum.ensureFits(second, reachesMaximum.estimate(second));
        assertEquals(List.of("AGGRESSIVE", "release", "MAXIMUM", "release"), last.steps, "the release follows each level that makes one summary of the history");
    }

    /** A chat in which a person asks and the model answers with no tool, the latest question still unanswered; every question is about a tenth of the model's hard context. */
    private static ConversationContext longChat(ModelSpec model, CompactFrom markOfAQuestion) {
        ConversationContext chat = TestModels.conversation(model);
        for (int i = 1; i <= 14; i++) {
            OutgoingMessage<String> question = user("QUESTION-" + i + " " + "what the person said ".repeat(model.getMaxContextTokens() / 40), true);
            question.setCompactFrom(markOfAQuestion);
            chat.getMessages().add(question);
            if (i < 14) {
                chat.getMessages().add(assistant("ANSWER-" + i, true));
            }
        }
        return chat;
    }

    private static List<String> questionsIn(ConversationContext chat) {
        List<String> questions = new ArrayList<>();
        for (Message message : chat.getMessages()) {
            if (message.getRawContent() != null && message.getRawContent().startsWith("QUESTION-")) {
                questions.add(message.getRawContent().substring(0, message.getRawContent().indexOf(' ')));
            }
        }
        return questions;
    }

    /**
     * A chat of any length can be made to fit: what a person said stays word for word through
     * AGGRESSIVE and becomes part of the one summary at MAXIMUM, the question being answered
     * excepted. The same chat with its questions marked NEVER is refused.
     */
    @Test
    void aChatWhoseQuestionsAloneExceedTheHardContextFitsAtMaximum_andIsRefusedWhenTheyAreMarkedNever() throws Exception {
        ModelSpec model = TestModels.small();
        ManagedWindow window = new ManagedWindow(model, new CannedCompactor());
        assertEquals(CompactFrom.MAXIMUM, ConversationContext.OF_AN_UTTERANCE, "a person's words are given up at the last level and at no level before it");
        ConversationContext chat = longChat(model, ConversationContext.OF_AN_UTTERANCE);
        List<String> all = questionsIn(chat);
        assertEquals(14, all.size(), "fixture: every question is found by its number");
        assertTrue(window.estimate(chat).inputTokens() > model.getMaxContextTokens(), "fixture: the questions alone exceed the model's hard context at " + window.estimate(chat).inputTokens());

        ConversationContext throughAggressive = longChat(model, ConversationContext.OF_AN_UTTERANCE);
        new CannedCompactor().compact(throughAggressive, CompactionLevel.AGGRESSIVE);
        assertEquals(all, questionsIn(throughAggressive), "AGGRESSIVE leaves every question word for word");

        ConversationContext fitted = window.ensureFits(chat, window.estimate(chat));
        assertTrue(window.estimate(fitted).inputTokens() <= window.effectiveLimit(), "the chat fits after MAXIMUM, at " + window.estimate(fitted).inputTokens());
        assertEquals(List.of("QUESTION-14"), questionsIn(fitted), "only the question being answered is still word for word; the earlier ones are in the summary");
        assertEquals(1, fitted.getMessages().stream().filter(message -> message.getRawContent() != null && message.getRawContent().contains("=== CONVERSATION SUMMARY ===")).count(), "one summary stands for the history");

        ConversationContext pinned = longChat(model, CompactFrom.NEVER);
        assertThrows(ContextOverflowException.class, () -> window.ensureFits(pinned, window.estimate(pinned)), "questions marked NEVER are kept at every level, so this chat cannot fit");
        assertEquals(all, questionsIn(pinned), "and the refused conversation is as it was");
    }

    /**
     * A compaction starts when the history before the newest exchange is over its room. The
     * newest exchange is not counted against the room, whatever its size: the model has not
     * read it. The aim is a fifth of the room.
     */
    @Test
    void aCompactionStartsWhenTheHistoryBeforeTheNewestExchangeIsOverItsRoom_andTheNewestExchangeIsNotCounted() {
        ModelSpec model = TestModels.small();
        ContextWindowManager manager = new ContextWindowManager(model, ROOT, 20_000, null);
        ConversationContext largeNewest = oneEarlierExchangeAndANewestOf(model, 10_000, 30_000);
        TokenLedger estimate = manager.estimate(largeNewest);
        int room = manager.historyLimit(estimate);
        assertEquals(20_000, room, "the room of the history is the comfort window");
        assertEquals(room / 5, manager.aim(estimate), "the aim is a fifth of the room");
        int newest = manager.newestExchangeTokens(largeNewest, estimate);
        assertTrue(ContextWindowManager.history(estimate) > room, "fixture: the whole history is over its room, at " + ContextWindowManager.history(estimate));
        assertTrue(ContextWindowManager.history(estimate) - newest <= room, "fixture: without its newest exchange it is within the room, at " + (ContextWindowManager.history(estimate) - newest));
        assertTrue(estimate.inputTokens() < model.getMaxContextTokens() * ContextWindowManager.DEFAULT_COMPACTION_TRIGGER, "fixture: and the request is inside the model's own context");
        assertFalse(manager.needsCompaction(largeNewest, estimate), "a history over its room only by the exchange the model has not read is left as it is");
        ConversationContext largeEarlier = oneEarlierExchangeAndANewestOf(model, 30_000, 2_000);
        estimate = manager.estimate(largeEarlier);
        newest = manager.newestExchangeTokens(largeEarlier, estimate);
        assertTrue(ContextWindowManager.history(estimate) - newest > room, "fixture: the history before the newest exchange is over its room, at " + (ContextWindowManager.history(estimate) - newest));
        assertTrue(manager.needsCompaction(largeEarlier, estimate), "a history over its room before the newest exchange is compacted");
        largeEarlier.setCompactable(false);
        assertFalse(manager.needsCompaction(largeEarlier, estimate), "a conversation that may not be compacted never is");
    }

    /** A conversation of one question, one call and its result, the result returning pages until their artifacts take the conversation past the trigger. */
    private static ConversationContext filledByTheArtifactsOfOneResult(ContextWindowManager manager, ModelSpec model) {
        ConversationContext context = TestModels.conversation(model);
        context.getMessages().add(user("USER-QUESTION", false));
        context.getMessages().add(assistantCalling("looking", true, "A"));
        StringBuilder returned = new StringBuilder("{");
        int pages = 0;
        do {
            for (int i = 0; i < 50; i++, pages++) {
                ai.redouble.nucleo.harness.artifacts.WebPageArtifact page = new ai.redouble.nucleo.harness.artifacts.WebPageArtifact();
                // the address is many times the length of the reference that stands for the page in the result, so the artifacts are most of the conversation
                page.setUrl("https://example.org" + "/a-page-with-a-long-address-to-fill-the-window".repeat(24) + "/" + pages);
                returned.append(pages == 0 ? "" : ",").append("\"p").append(pages).append("\":{\"@ref\":\"").append(context.getArtifactRegistry().register(page)).append("\"}");
            }
            OutgoingMessage<String> results = new OutgoingMessage<>(StringResponseHandler.instance);
            results.setRole("user");
            results.addToolResult("A", returned + "}", false);
            if (context.getMessages().size() == 3) {
                context.getMessages().removeLast();
            }
            context.getMessages().add(results);
        } while (!manager.needsCompaction(context, manager.estimate(context)));
        return context;
    }

    /**
     * A compaction begins by removing the artifacts shown before the model's latest turn. When
     * the conversation then fits, no level runs, and the results that answer that turn keep
     * the artifacts they show: the model is about to read them.
     */
    @Test
    void aCompactionRemovesTheArtifactsShownBeforeTheLatestTurnFirst_andSummarizesNothingWhenThatIsEnough() throws Exception {
        ModelSpec model = TestModels.small();
        RecordingCompactor compactor = new RecordingCompactor(CompactionLevel.LIGHT);
        ManagedWindow manager = new ManagedWindow(model, compactor);
        ConversationContext context = filledByTheArtifactsOfOneResult(manager, model);
        OutgoingMessage<?> earlier = (OutgoingMessage<?>)context.getMessages().getLast();
        context.getMessages().add(assistantCalling("looking again", true, "B"));
        ai.redouble.nucleo.harness.artifacts.WebPageArtifact fresh = new ai.redouble.nucleo.harness.artifacts.WebPageArtifact();
        fresh.setUrl("https://example.org/the-page-the-latest-call-returned");
        OutgoingMessage<String> newest = new OutgoingMessage<>(StringResponseHandler.instance);
        newest.setRole("user");
        newest.addToolResult("B", "{\"page\":{\"@ref\":\"" + context.getArtifactRegistry().register(fresh) + "\"}}", false);
        context.getMessages().add(newest);
        context.prepareMessagesForLLM(new GenericContentFormatter(), false);
        assertEquals(2, earlier.getContentBlocks().size(), "fixture: the earlier turn holds its result and the artifacts it shows");
        assertEquals(2, newest.getContentBlocks().size(), "fixture: the newest turn holds its result and the artifact it shows");
        int held = context.getArtifactRegistry().size();
        manager.ensureFits(context, manager.estimate(context));
        assertEquals(List.of(), compactor.steps, "the conversation is at its aim once the earlier artifacts are removed, so no step runs and nothing is summarized");
        assertEquals(1, earlier.getContentBlocks().size(), "the artifacts the earlier turn showed are removed");
        assertInstanceOf(ToolResultBlock.class, earlier.getContentBlocks().getFirst(), "and the result stays as the tool returned it, each artifact by its reference");
        assertEquals(2, newest.getContentBlocks().size(), "the results that answer the model's latest turn keep the artifact they show");
        assertEquals(held, context.getArtifactRegistry().size(), "the registry holds every artifact the text still names");
        assertFalse(manager.needsCompaction(context, manager.estimate(context)));
    }

    /**
     * The results that answer the model's latest turn keep their artifacts through LIGHT,
     * the summaries of exchanges and AGGRESSIVE, which leave that exchange alone. MAXIMUM
     * summarizes it, and no summary is written from an artifact: the artifacts those results
     * show are removed before it, and when the conversation then fits, MAXIMUM does not run.
     */
    @Test
    void theArtifactsOfTheNewestExchangeAreRemovedBeforeMaximum_andMaximumDoesNotRunWhenThatIsEnough() throws Exception {
        ModelSpec model = TestModels.small();
        RecordingCompactor compactor = new RecordingCompactor(null);
        ManagedWindow manager = new ManagedWindow(model, compactor);
        ConversationContext context = filledByTheArtifactsOfOneResult(manager, model);
        context.prepareMessagesForLLM(new GenericContentFormatter(), false);
        OutgoingMessage<?> newest = (OutgoingMessage<?>)context.getMessages().getLast();
        assertEquals(2, newest.getContentBlocks().size(), "fixture: the newest turn holds its result and the artifacts it shows");
        int held = context.getArtifactRegistry().size();
        manager.ensureFits(context, manager.estimate(context));
        assertEquals(List.of("AGGRESSIVE"), compactor.steps,
                "the level that leaves the newest exchange alone runs with its artifacts in place, and MAXIMUM does not run once they are removed");
        assertEquals(1, newest.getContentBlocks().size(), "the artifacts the newest turn showed are removed");
        assertInstanceOf(ToolResultBlock.class, newest.getContentBlocks().getFirst(), "and the result stays as the tool returned it, each artifact by its reference");
        assertEquals(held, context.getArtifactRegistry().size(), "the registry holds every artifact the text still names");
        assertFalse(manager.needsCompaction(context, manager.estimate(context)));
    }

    @Test
    void overOptimalButUnderModelLimitIsAccepted_onTheInputAlone() throws Exception {
        ModelSpec model = TestModels.small();
        int optimal = Math.min(ContextWindowManager.DEFAULT_COMFORT_CONTEXT_TOKENS, model.getMaxContextTokens());
        int overThresholdUnderLimit = optimal + optimal / 10;
        // The fixture only makes sense on a model whose window leaves headroom above the
        // compaction threshold; TestModels.small() does.
        assertTrue(overThresholdUnderLimit < model.getMaxContextTokens(), "fixture sanity: " + overThresholdUnderLimit + " < " + model.getMaxContextTokens());
        ManagedWindow manager = new ManagedWindow(model, new FutileCompactor());
        ConversationContext context = hugeConversation(overThresholdUnderLimit);
        assertSame(context, manager.ensureFits(context, manager.estimate(context)),
                "a context past the performance optimum but within the model's window is accepted, not refused;"
                        + " the room the answer needs is the pre-flight's question, not compaction's");
    }
}
