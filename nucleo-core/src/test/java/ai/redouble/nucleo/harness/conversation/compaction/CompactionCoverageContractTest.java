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
import ai.redouble.nucleo.harness.llm.*;
import ai.redouble.nucleo.harness.models.*;
import ai.redouble.nucleo.prompt.skill.*;
import ai.redouble.nucleo.tools.*;
import org.junit.jupiter.api.*;

import java.time.*;
import java.util.*;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Pins that a compaction loses no kind of content unread. Every type of content block a
 * conversation can hold has a stated {@link Fate} here, and the conversation this test
 * compacts holds a block of every type, each with a marker of its own, in the one exchange
 * every level may compact. A type added to {@link ContentBlock} fails this test until it is
 * given a fate and a block in that exchange, so no type can be added without deciding what a
 * compaction does with it.
 *
 * <p>The rule checked at every level is one: a block the compaction took out of the
 * conversation was read by a summary model, or is carried again by the next request, or held
 * nothing a model can read. A block the level left where it was is not this test's business.
 *
 * @author Andrey Santrosyan
 * @since 0.1.8 (2026-12-25)
 */
class CompactionCoverageContractTest {
    private static final Identifiable ROOT = Job.workflow("compaction-coverage-test", "compaction-coverage-test");
    private static final String CANNED = "CANNED-SUMMARY";

    /** What a compaction does with a block of a type when it takes the block's message out of the conversation. */
    enum Fate {
        /** A summary model is sent its text: the marker is in a summary's prompt. */
        READ_BY_THE_SUMMARY_MODEL,
        /** The conversation holds it apart from its messages and the next request carries it again. */
        CARRIED_AGAIN_BY_THE_NEXT_REQUEST,
        /** It holds nothing a model can read as text. */
        NOTHING_TO_READ
    }

    private static final Map<Class<? extends ContentBlock>, Fate> FATES = Map.ofEntries(
            Map.entry(TextBlock.class, Fate.READ_BY_THE_SUMMARY_MODEL),
            Map.entry(PojoBlock.class, Fate.READ_BY_THE_SUMMARY_MODEL),
            Map.entry(JsonBlock.class, Fate.READ_BY_THE_SUMMARY_MODEL),
            Map.entry(ToolUseBlock.class, Fate.READ_BY_THE_SUMMARY_MODEL),
            Map.entry(ToolResultBlock.class, Fate.READ_BY_THE_SUMMARY_MODEL),
            Map.entry(ThinkingBlock.class, Fate.READ_BY_THE_SUMMARY_MODEL),
            Map.entry(InfoBlock.class, Fate.READ_BY_THE_SUMMARY_MODEL),
            // an image is read by its description and a file by its name: what a model that takes neither is sent of them
            Map.entry(ImageBlock.class, Fate.READ_BY_THE_SUMMARY_MODEL),
            Map.entry(FileBlock.class, Fate.READ_BY_THE_SUMMARY_MODEL),
            Map.entry(ToolDefinitionBlock.class, Fate.CARRIED_AGAIN_BY_THE_NEXT_REQUEST),
            Map.entry(SkillBlock.class, Fate.CARRIED_AGAIN_BY_THE_NEXT_REQUEST),
            Map.entry(ReplyFormatBlock.class, Fate.CARRIED_AGAIN_BY_THE_NEXT_REQUEST),
            // thinking the provider returned encrypted
            Map.entry(RedactedThinkingBlock.class, Fate.NOTHING_TO_READ));

    private static String marker(Class<? extends ContentBlock> type) {
        return "MARK-OF-" + type.getSimpleName();
    }

    /** What the reply turn of the fixture carries as a POJO. */
    public static class Finding {
        private String finding;
        public String getFinding() {
            return finding;
        }
        public void setFinding(String finding) {
            this.finding = finding;
        }
    }

    /** The reply the later turns of the fixture ask for. */
    public static class CoverageAnswer {
        private String answer;
        public String getAnswer() {
            return answer;
        }
        public void setAnswer(String answer) {
            this.answer = answer;
        }
    }

    /** A compactor whose summaries are canned and which keeps every prompt a summary model would have been sent. */
    static class ReadingCompactor extends LLMContextCompactor {
        final List<String> prompts = new ArrayList<>();
        ConversationContext askedOfOwnModel;

        ReadingCompactor() {
            super(ROOT);
        }

        @Override
        Map<CompactionTask, String> runSummaries(List<CompactionTask> tasks, List<Message> messages) {
            Map<CompactionTask, String> results = new LinkedHashMap<>();
            for (CompactionTask task : tasks) {
                prompts.add(newJob(task, extractContextWindow(messages, task.exchange().startIdx), messages).buildPrompt());
                results.put(task, CANNED);
            }
            return results;
        }

        @Override
        String summarize(SummaryPrompt prompt, CompactionType type) {
            prompts.add(prompt.whole());
            return CANNED;
        }

        @Override
        String askOwnModel(ConversationContext request, ModelSpec model) {
            askedOfOwnModel = request;
            return CANNED;
        }
    }

    /**
     * A conversation whose second exchange holds a block of every type. Index:
     * 0 the task (kept word for word) - 1 the model's turn: thinking, redacted thinking, text, a tool call -
     * 2 the turn that answers it: the result, a POJO, JSON, an image, a file, a note, and what the
     * framework placed there for a tool declared late, a skill admitted late and a reply format
     * first asked for late - 3 the model's answer - 4 the turn about to be sent (the anchor).
     */
    private static ConversationContext conversation() {
        ConversationContext context = TestModels.conversation(TestModels.small());
        context.putMainObjective("task", "Find the record.");
        context.setDepth(Depth.STANDARD);
        context.getMessages().add(CompactionContractTest.user("THE-TASK", false));
        prepare(context);
        IncomingMessage<String> turn = new IncomingMessage<>(StringResponseHandler.instance);
        turn.setContentBlocks(List.of(new ThinkingBlock(marker(ThinkingBlock.class), "signature"), new RedactedThinkingBlock(marker(RedactedThinkingBlock.class)),
                new TextBlock(marker(TextBlock.class)), new ToolUseBlock("A", "search", "{\"q\":\"" + marker(ToolUseBlock.class) + "\"}")));
        turn.overwriteRawContent(marker(TextBlock.class));
        turn.setMessageId("msg-A");
        context.getMessages().add(turn);
        context.addTool(new ToolDefinitionBlock("late_tool", marker(ToolDefinitionBlock.class), "{\"type\":\"object\"}"));
        context.addSkill(TestSkills.skill("late-skill", marker(SkillBlock.class)));
        OutgoingMessage<CoverageAnswer> reply = new OutgoingMessage<>(new PojoResponseHandler<>(CoverageAnswer.class));
        reply.setRole("user");
        reply.addToolResult("A", "{\"found\":\"" + marker(ToolResultBlock.class) + "\"}", false);
        Finding finding = new Finding();
        finding.setFinding(marker(PojoBlock.class));
        reply.addPojo(finding);
        List<ContentBlock> said = new ArrayList<>(reply.getContentBlocks());
        said.addAll(List.of(new JsonBlock("{\"json\":\"" + marker(JsonBlock.class) + "\"}"), new ImageBlock("aWRhdGE=", "image/png", marker(ImageBlock.class)),
                new FileBlock("ZmRhdGE=", "application/pdf", marker(FileBlock.class)),
                new InfoBlock(marker(InfoBlock.class), null, null, UserNotificationEvent.Severity.INFO, Instant.parse("2026-12-25T10:00:00Z"))));
        context.getMessages().add(OutgoingMessage.copyWithBlocks(reply, said));
        // the framework places the late tool, the late skill and the late reply format into the turn about to be sent
        prepare(context);
        context.getMessages().add(CompactionContractTest.assistant("FOUND", true));
        OutgoingMessage<CoverageAnswer> pending = new OutgoingMessage<>(new PojoResponseHandler<>(CoverageAnswer.class));
        pending.setRole("user");
        pending.addText("THE-NEXT-QUESTION");
        context.getMessages().add(pending);
        return context;
    }

    private static PreparedConversation prepare(ConversationContext context) {
        return context.prepareMessagesForLLM(new GenericContentFormatter(), false);
    }

    static List<ContentBlock> blocksOf(Message message) {
        if (message instanceof OutgoingMessage<?> outgoing) {
            return outgoing.getContentBlocks();
        }
        return ((IncomingMessage<?>) message).getContentBlocks();
    }

    /** The blocks of the exchange every level may compact: the model's turn and the turn that answers it. */
    private static List<ContentBlock> blocksOfTheExchange(ConversationContext context) {
        List<ContentBlock> blocks = new ArrayList<>(blocksOf(context.getMessages().get(1)));
        blocks.addAll(blocksOf(context.getMessages().get(2)));
        return blocks;
    }

    private static boolean holds(ConversationContext context, ContentBlock block) {
        for (Message message : context.getMessages()) {
            List<ContentBlock> blocks = blocksOf(message);
            if (blocks != null && blocks.contains(block)) {
                return true;
            }
        }
        return false;
    }

    @Test
    void everyTypeOfContentBlockHasAStatedFate_andABlockInTheExchangeThatIsCompacted() {
        Set<Class<?>> types = new LinkedHashSet<>(Arrays.asList(ContentBlock.class.getPermittedSubclasses()));
        Set<Class<?>> missing = new LinkedHashSet<>(types);
        missing.removeAll(FATES.keySet());
        assertTrue(missing.isEmpty(), "a type of content block has no stated fate under compaction; decide what a compaction does with it and state it in FATES: " + missing);
        assertEquals(types, new HashSet<>(FATES.keySet()), "a fate is stated for a type that is no content block any more");
        Set<Class<?>> held = new LinkedHashSet<>();
        for (ContentBlock block : blocksOfTheExchange(conversation())) {
            held.add(block.getClass());
        }
        Set<Class<?>> absent = new LinkedHashSet<>(types);
        absent.removeAll(held);
        assertTrue(absent.isEmpty(), "the conversation this test compacts holds no block of a type, so nothing here checks its fate; add one to conversation(): " + absent);
    }

    @Test
    void lightLosesNothingUnread() {
        aBlockTheLevelTakesOutOfTheConversationWasRead_orIsCarriedAgain_orHeldNothingToRead(CompactionLevel.LIGHT);
    }

    @Test
    void moderateLosesNothingUnread() {
        aBlockTheLevelTakesOutOfTheConversationWasRead_orIsCarriedAgain_orHeldNothingToRead(CompactionLevel.MODERATE);
    }

    @Test
    void aggressiveLosesNothingUnread() {
        aBlockTheLevelTakesOutOfTheConversationWasRead_orIsCarriedAgain_orHeldNothingToRead(CompactionLevel.AGGRESSIVE);
    }

    @Test
    void maximumLosesNothingUnread() {
        aBlockTheLevelTakesOutOfTheConversationWasRead_orIsCarriedAgain_orHeldNothingToRead(CompactionLevel.MAXIMUM);
    }

    private static void aBlockTheLevelTakesOutOfTheConversationWasRead_orIsCarriedAgain_orHeldNothingToRead(CompactionLevel level) {
        ConversationContext context = conversation();
        List<ContentBlock> before = blocksOfTheExchange(context);
        ReadingCompactor compactor = new ReadingCompactor();
        compactor.setUncompacted(context.copy());
        compactor.compact(context, level);
        String read = String.join("\n", compactor.prompts);
        PreparedConversation next = context.render(new GenericContentFormatter(), false);
        int taken = 0;
        for (ContentBlock block : before) {
            if (holds(context, block)) {
                continue;
            }
            taken++;
            String mark = marker(block.getClass());
            switch (FATES.get(block.getClass())) {
                case READ_BY_THE_SUMMARY_MODEL -> assertTrue(read.contains(mark),
                        level + " took a " + block.getClass().getSimpleName() + " out of the conversation and no summary model was sent it");
                case CARRIED_AGAIN_BY_THE_NEXT_REQUEST -> assertTrue(carries(next, block),
                        level + " took a " + block.getClass().getSimpleName() + " out of the conversation and the next request does not carry it again");
                case NOTHING_TO_READ -> assertFalse(read.contains(mark),
                        "a " + block.getClass().getSimpleName() + " holds nothing a model reads as text, and a summary model was sent it");
            }
        }
        assertTrue(taken > 0, level + " took nothing out of the conversation, so this test checked nothing");
    }

    /** Whether the request that follows a compaction carries what a block carried: the tool's definition, the skill, the definition of the reply format. */
    private static boolean carries(PreparedConversation next, ContentBlock block) {
        if (block instanceof ToolDefinitionBlock tool) {
            return next.allToolDefinitions().stream().anyMatch(definition -> definition.name().equals(tool.name()));
        }
        for (ProcessedMessageData turn : next.turns()) {
            for (ContentBlock carried : turn.contentBlocks()) {
                if (block instanceof SkillBlock skill && carried instanceof SkillBlock again && again.skill().name().equals(skill.skill().name())) {
                    return true;
                }
                if (block instanceof ReplyFormatBlock format && carried instanceof ReplyFormatBlock again && again.name().equals(format.name()) && again.definition() != null) {
                    return true;
                }
            }
        }
        return false;
    }

    /** LIGHT summarizes a tool result from the call that asked for it, shown with the reasoning of the call's turn. */
    @Test
    void lightSummarizesAToolResultFromItsCallWithTheReasoningOfTheTurn() {
        ConversationContext context = conversation();
        ReadingCompactor compactor = new ReadingCompactor();
        compactor.setUncompacted(context.copy());
        compactor.compact(context, CompactionLevel.LIGHT);
        String ofTheResult = compactor.prompts.stream().filter(prompt -> prompt.contains("The result to summarize")).findFirst().orElseThrow();
        assertTrue(ofTheResult.contains(LLMContextCompactor.REASONING_HEADER + marker(ThinkingBlock.class)),
                "the request for a tool result's summary shows the call without the reasoning of its turn");
    }

    /**
     * A turn of the model that stays in the conversation loses its thinking when the level
     * changes anything, and no summary replaces it. Its reasoning is summarized on its own
     * and the summary is added, as a note the model reads, to the turn about to be sent.
     */
    @Test
    void aTurnThatStaysWithoutItsThinking_hasItsReasoningSummarizedIntoANoteOfTheTurnAboutToBeSent() {
        ConversationContext context = conversation();
        ReadingCompactor compactor = new ReadingCompactor();
        compactor.setUncompacted(context.copy());
        compactor.compact(context, CompactionLevel.LIGHT);
        IncomingMessage<?> kept = (IncomingMessage<?>) context.getMessages().get(1);
        assertEquals("msg-A", kept.getMessageId(), "LIGHT keeps the model's turn");
        assertNull(kept.thinkingText(), "the turn's thinking is dropped: the result it was tied to has changed");
        List<String> ofTheReasoning = compactor.prompts.stream().filter(prompt -> prompt.startsWith(LLMContextCompactor.REASONING_SUMMARY_REQUEST)).toList();
        assertEquals(1, ofTheReasoning.size(), "one summary is asked for the reasoning of the turns that stay");
        assertTrue(ofTheReasoning.getFirst().contains(LLMContextCompactor.REASONING_HEADER + marker(ThinkingBlock.class)), "the summary model is sent the reasoning that is dropped");
        assertFalse(ofTheReasoning.getFirst().contains(marker(RedactedThinkingBlock.class)), "redacted thinking has no text to send");
        assertEquals(List.of(LLMContextCompactor.REASONING_NOTE + CANNED), notesOf(context.getMessages().getLast()), "the summary is a note of the turn about to be sent");
        // a second level of the same compactor finds the turn already noted
        compactor.compact(context, CompactionLevel.LIGHT);
        assertEquals(1, compactor.prompts.stream().filter(prompt -> prompt.startsWith(LLMContextCompactor.REASONING_SUMMARY_REQUEST)).count(), "a turn's reasoning is noted once by a compactor");
    }

    /**
     * The removal of the artifacts the messages show drops the thinking and writes no summary.
     * The compactor notes the reasoning afterwards, read from the copy taken before.
     */
    @Test
    void theReasoningDroppedApartFromALevel_isNotedFromTheUncompactedConversation() {
        ConversationContext context = conversation();
        ReadingCompactor compactor = new ReadingCompactor();
        compactor.setUncompacted(context.copy());
        // what removeShownArtifacts does to the thinking when it changes a message that was sent
        context.dropThinking();
        compactor.noteDroppedReasoning(context);
        assertEquals(1, compactor.prompts.size(), "one summary is asked, of the reasoning");
        assertTrue(compactor.prompts.getFirst().contains(LLMContextCompactor.REASONING_HEADER + marker(ThinkingBlock.class)), "the summary model is sent the reasoning the uncompacted copy holds");
        assertEquals(List.of(LLMContextCompactor.REASONING_NOTE + CANNED), notesOf(context.getMessages().getLast()), "the summary is a note of the turn about to be sent");
        compactor.noteDroppedReasoning(context);
        assertEquals(1, compactor.prompts.size(), "a turn's reasoning is noted once by a compactor");
    }

    /** The thinking is gone when the summary of its reasoning is written, so a failure of that summary fails the compaction at a level that is otherwise best-effort. */
    @Test
    void aFailedSummaryOfTheDroppedReasoningFailsTheCompaction_atABestEffortLevel() {
        ConversationContext context = conversation();
        ReadingCompactor compactor = new ReadingCompactor() {
            @Override
            String summarize(SummaryPrompt prompt, CompactionType type) {
                throw new UncorrectableRuntimeLLMException("no summary of the reasoning");
            }
        };
        compactor.setUncompacted(context.copy());
        UncorrectableRuntimeLLMException failure = assertThrows(UncorrectableRuntimeLLMException.class, () -> compactor.compact(context, CompactionLevel.LIGHT));
        assertEquals("no summary of the reasoning", failure.getMessage(), "the failure travels as itself");
    }

    /** A turn that still holds its thinking has nothing dropped, so nothing is noted. */
    @Test
    void aTurnThatStillHoldsItsThinkingIsNotNoted() {
        ConversationContext context = conversation();
        ReadingCompactor compactor = new ReadingCompactor();
        compactor.setUncompacted(context.copy());
        compactor.noteDroppedReasoning(context);
        assertTrue(compactor.prompts.isEmpty(), "no summary is asked while the thinking is in the conversation");
        assertTrue(notesOf(context.getMessages().getLast()).isEmpty(), "and no note is added");
    }

    /** A tool result LIGHT summarized is marked, and a later LIGHT compaction leaves it as it is. */
    @Test
    void aLaterLightCompactionLeavesAResultTheFirstSummarizedAsItIs() {
        ConversationContext context = conversation();
        ReadingCompactor first = new ReadingCompactor();
        first.setUncompacted(context.copy());
        first.compact(context, CompactionLevel.LIGHT);
        ToolResultBlock summarized = blocksOf(context.getMessages().get(2)).stream().filter(block -> block instanceof ToolResultBlock).map(block -> (ToolResultBlock) block).findFirst().orElseThrow();
        assertEquals(new ToolResultBlock("A", CANNED, false, true), summarized, "the summary stands in the result's block, marked as a summary");
        ReadingCompactor later = new ReadingCompactor();
        later.setUncompacted(context.copy());
        later.compact(context, CompactionLevel.LIGHT);
        assertTrue(later.prompts.isEmpty(), "a later LIGHT compaction asks for no summary of a result that is one already: " + later.prompts);
        assertTrue(holds(context, summarized), "and leaves the result as it is");
    }

    private static List<String> notesOf(Message message) {
        return blocksOf(message).stream().filter(block -> block instanceof InfoBlock info && info.text().startsWith(LLMContextCompactor.REASONING_NOTE))
                .map(block -> ((InfoBlock) block).text()).toList();
    }

    /**
     * The summary of the whole history, when the conversation's own model writes it, is asked
     * with the conversation as it stood before the compaction: every block of it, the model's
     * thinking included, in the form the model has read all along.
     */
    @Test
    void theConversationsOwnModelIsAskedWithEveryBlockOfTheUncompactedConversation() {
        ConversationContext context = conversation();
        List<ContentBlock> before = blocksOfTheExchange(context);
        ReadingCompactor compactor = new ReadingCompactor();
        compactor.setOwnModel(TestModels.small(), context.copy());
        compactor.compact(context, CompactionLevel.AGGRESSIVE);
        assertNotNull(compactor.askedOfOwnModel, "the conversation's own model writes the summary of the whole history");
        for (ContentBlock block : before) {
            assertTrue(holds(compactor.askedOfOwnModel, block), "the request to the conversation's own model lacks the " + block.getClass().getSimpleName());
        }
    }
}
