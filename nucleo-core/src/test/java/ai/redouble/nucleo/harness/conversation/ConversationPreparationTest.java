/*
 * Copyright 2024-present Redouble AI, Inc. Authors
 *
 * Licensed under the Apache-2.0 license (https://www.apache.org/licenses/LICENSE-2.0).
 */

package ai.redouble.nucleo.harness.conversation;

import ai.redouble.nucleo.harness.artifacts.*;
import ai.redouble.nucleo.harness.conversation.ContentBlocks.*;
import ai.redouble.nucleo.harness.errors.*;
import ai.redouble.nucleo.harness.llm.*;
import ai.redouble.nucleo.harness.models.*;
import org.junit.jupiter.api.*;

import java.util.*;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Pins the channel contract of {@link ConversationContext#prepareMessagesForLLM}: the main
 * objective is the conversation's only system content and comes back as
 * {@link PreparedConversation#systemText()}, never as a turn; turns are user or assistant
 * and nothing else. This is the single place roles become wire roles, so the contract is
 * pinned here once rather than once per client.
 *
 * <p>Also pins the objective-map contract: the objective is a map of named slots rendered
 * in insertion order, the schema-notation legend follows the response contract (a handler
 * that names a reply format) and never a plain-prose conversation, declared
 * tools convert at first render (head) or are announced after it as blocks of the turn about
 * to be sent, so that turn stays the one message the model answers, and the
 * head freezes at first render - divergent mutations are loudly logged no-ops. A pure render
 * ({@code ConversationContext.render}) places the legend where the next real render will and
 * commits nothing; a declared tool is converted once, at the first render or estimate after
 * its declaration, and never again.
 *
 * @author Andrey Santrosyan
 * @since 0.1 (2026-08-23)
 */
public class ConversationPreparationTest {

    private static final String OBJECTIVE = "OBJECTIVE-MARKER extract the port labels";
    private static final String USER_TURN = "USER-MARKER Ringports changed to 5 and 7.";
    private static final String ASSISTANT_TURN = "ASSISTANT-MARKER previous answer";

    @Test
    void objectiveBecomesSystemText_andIsNotATurn() {
        PreparedConversation prepared = prepare(conversation());

        assertTrue(prepared.systemText().contains(OBJECTIVE),
                "the objective is the system content");
        for (ProcessedMessageData turn : prepared.turns()) {
            assertFalse(textOf(turn).contains(OBJECTIVE),
                    "and appears in no turn - flattening it into the turn list under a made-up"
                            + " role is what let a client ship it twice");
        }
    }

    @Test
    void turnRolesSurviveTheMapping() {
        PreparedConversation prepared = prepare(conversation());

        assertEquals(2, prepared.turns().size(), "two messages, two turns");
        assertEquals(TurnRole.ASSISTANT, prepared.turns().get(0).role());
        assertEquals(TurnRole.USER, prepared.turns().get(1).role());
    }

    @Test
    void cacheMainObjectiveRidesThePreparedConversation() {
        ConversationContext conversation = conversation();
        conversation.setCacheMainObjective(false);

        assertFalse(prepare(conversation).cacheSystem(),
                "the flag decides whether the system content is cached, and it must survive preparation");
        conversation.setCacheMainObjective(true);
        assertTrue(prepare(conversation).cacheSystem());
    }

    @Test
    void everyTurnIsHandedToTheClientWithACacheability_anArtifactAddsNoTurn() {
        ConversationContext conversation = conversation();
        ai.redouble.nucleo.harness.artifacts.WebPageArtifact artifact = new ai.redouble.nucleo.harness.artifacts.WebPageArtifact();
        artifact.setUrl("https://example.org/evidence");
        artifact.setTitle("Evidence page");
        conversation.getArtifactRegistry().register(artifact);
        conversation.setCacheTurns(true);
        PreparedConversation prepared = prepare(conversation);

        assertEquals(2, prepared.turns().size(), "two messages, two turns: an artifact the conversation holds appends no turn");
        assertEquals(Cacheability.AUTO, prepared.turns().get(0).cacheability(),
                "a turn the model sent takes the conversation's default like any other");
        assertEquals(Cacheability.AUTO, prepared.turns().get(1).cacheability());
    }

    @Test
    void theLegendFollowsTheContract_intoTheHead() {
        // A bare conversation built by a doer around a plain LLMCall - no thinker, no
        // composition - ships the @-notation legend the moment its ask carries a
        // structured response contract: the contract is the notation's only producer,
        // and a model that never had it explained echoes the descriptor shape instead
        // of answering (observed live on Nova Micro).
        ConversationContext conversation = TestModels.conversation(TestModels.small());
        conversation.getMessages().add(structuredAsk(USER_TURN));
        PreparedConversation prepared = prepare(conversation);

        assertTrue(prepared.hasSystemText(), "the legend alone is still system content");
        assertTrue(prepared.systemText().contains("keys beginning with @"),
                "the legend is in the system text of a conversation nobody composed");
    }

    @Test
    void plainProseConversation_carriesNoLegend() {
        ConversationContext conversation = TestModels.conversation(TestModels.small());
        conversation.getMessages().add(message("user", USER_TURN));

        assertFalse(prepare(conversation).systemText().contains("keys beginning with @"),
                "no @-notation in the request, no legend explaining it - the legend is a"
                        + " property of the contract, not of the conversation");
    }

    @Test
    void notationAppearingAfterTheFreeze_bringsTheLegendIntoTheTurnBeingSent() {
        ConversationContext conversation = TestModels.conversation(TestModels.small());
        conversation.getMessages().add(message("user", USER_TURN));
        prepare(conversation);
        conversation.getMessages().add(structuredAsk("now answer structured"));
        prepare(conversation);

        assertEquals(2, conversation.getMessages().size(),
                "the legend arrives as a block of the turn that brought the notation -"
                        + " the frozen head did not move and no message was added");
        OutgoingMessage<?> last = conversation.getLastOutgoingMessage();
        assertTrue(textOf(last.getContentBlocks()).contains("now answer structured"),
                "the ask stays the last outgoing message, the one its answer is read against");
        assertFalse(textOf(last.getContentBlocks()).contains("keys beginning with @"),
                "the legend is no text block of the turn, which a replay would take for the person's words");
        int blocks = last.getContentBlocks().size();
        assertInstanceOf(ContentBlocks.InfoBlock.class, last.getContentBlocks().get(blocks - 2),
                "it is a note of the framework, after what the turn already said");
        assertTrue(((ContentBlocks.InfoBlock) last.getContentBlocks().get(blocks - 2)).text().contains("keys beginning with @"));
        assertEquals(new ContentBlocks.ReplyFormatBlock("ProbeAnswer", null), last.getContentBlocks().getLast(),
                "and the format the notation is written for follows it, in the turn that first asks for it");
        assertNotNull(last.getResponseHandler(), "and keeps the handler that parses the answer");
        prepare(conversation);
        assertEquals(1, last.getContentBlocks().stream().filter(ContentBlocks.InfoBlock.class::isInstance).count(),
                "presence is derived from content, so the reconcile is idempotent");
    }

    private static int countOf(OutgoingMessage<?> message, String text) {
        int count = 0;
        for (ContentBlocks.ContentBlock block : message.getContentBlocks()) {
            if (block instanceof ContentBlocks.TextBlock tb && tb.text().contains(text)) {
                count++;
            }
        }
        return count;
    }

    @Test
    void putMainObjective_isASlot_lastWinsInPlace() {
        ConversationContext conversation = TestModels.conversation(TestModels.small());
        conversation.putMainObjective("task", "FIRST-VALUE");
        conversation.putMainObjective("extra", "EXTRA-MARKER");
        conversation.putMainObjective("task", OBJECTIVE);
        conversation.getMessages().add(message("user", USER_TURN));
        String systemText = prepare(conversation).systemText();

        assertFalse(systemText.contains("FIRST-VALUE"), "a re-put replaces the slot's value");
        assertTrue(systemText.indexOf(OBJECTIVE) < systemText.indexOf("EXTRA-MARKER"),
                "and keeps the slot's original position - render order is insertion order,"
                        + " so a refresh never reorders the prefix");
    }

    @Test
    void aPureRenderPlacesTheLegendWhereTheNextRealRenderWill_andCommitsNothing() {
        ConversationContext conversation = TestModels.conversation(TestModels.small());
        conversation.getMessages().add(structuredAsk(USER_TURN));
        PreparedConversation rendered = conversation.render(new GenericContentFormatter(), false);
        assertTrue(rendered.systemText().contains("keys beginning with @"), "the legend renders in the head of an unfrozen conversation");
        assertEquals(1, conversation.getMessages().size(), "rendering wrote no message");
        assertEquals(rendered, prepare(conversation), "and the real render sends exactly that");
        conversation.getMessages().add(message("user", "plain follow-up"));
        conversation.getMessages().add(structuredAsk("structured again"));
        assertEquals(3, conversation.getMessages().size());
        PreparedConversation renderedAgain = conversation.render(new GenericContentFormatter(), false);
        assertEquals(3, conversation.getMessages().size(), "a legend already in the frozen head is announced nowhere, and the pure render adds nothing either way");
        assertEquals(renderedAgain, prepare(conversation));
    }

    @Test
    void aDeclaredToolIsConvertedOnce_atTheFirstRenderOrEstimate() {
        ConversationContext conversation = TestModels.conversation(TestModels.small());
        int[] conversions = new int[1];
        ContentBlocks.ToolDefinitionBlock definition = new ContentBlocks.ToolDefinitionBlock("counted", "counts conversions", "{\"type\":\"object\"}");
        conversation.addTool(new DeclaredTool() {
            @Override
            public String name() {
                return "counted";
            }

            @Override
            public ContentBlocks.ToolDefinitionBlock definition() {
                conversions[0]++;
                return definition;
            }
        });
        conversation.getMessages().add(message("user", USER_TURN));
        assertEquals(0, conversions[0], "declaring converts nothing");
        PreparedConversation estimated = conversation.render(new GenericContentFormatter(), false);
        assertEquals(1, conversions[0], "the first render, pure or real, converts");
        assertEquals(List.of(definition), estimated.toolDefinitions());
        conversation.render(new GenericContentFormatter(), false);
        prepare(conversation);
        prepare(conversation);
        assertEquals(1, conversions[0], "and never again");
    }

    @Test
    void declaredTools_convertIntoTheHeadAtFirstRender() {
        ConversationContext conversation = TestModels.conversation(TestModels.small());
        ContentBlocks.ToolDefinitionBlock tool =
                new ContentBlocks.ToolDefinitionBlock("probe_tool", "finds things", "{\"type\":\"object\"}");
        conversation.addTool(tool);
        conversation.getMessages().add(message("user", USER_TURN));
        assertTrue(conversation.announcedTools().isEmpty(),
                "declaring converts nothing - pre-render churn is free");

        PreparedConversation prepared = prepare(conversation);

        assertEquals(List.of(tool), prepared.toolDefinitions(),
                "at first render the palette lands in the head and travels as the typed channel");
        assertEquals(tool, conversation.announcedTools().get("probe_tool"),
                "the announced set sees the head palette");
        assertTrue(prepared.systemText().contains("Available tools:"),
                "the tool guidance appears exactly when tools do");
        assertEquals(1, conversation.getMessages().size(),
                "the initial palette is stable head content, not a message");
    }

    @Test
    void toolLessConversation_getsNoToolGuidance() {
        ConversationContext conversation = TestModels.conversation(TestModels.small());
        conversation.getMessages().add(message("user", USER_TURN));

        assertFalse(prepare(conversation).systemText().contains("Available tools:"),
                "no tools, no dangling header - an unfulfilled announcement primes weak models");
    }

    @Test
    void declaredTools_afterTheFreezeAreAnnouncedInTheTurnBeingSent() {
        ConversationContext conversation = TestModels.conversation(TestModels.small());
        ContentBlocks.ToolDefinitionBlock first =
                new ContentBlocks.ToolDefinitionBlock("first_tool", "initial", "{}");
        ContentBlocks.ToolDefinitionBlock second =
                new ContentBlocks.ToolDefinitionBlock("second_tool", "admitted later", "{}");
        conversation.addTool(first);
        conversation.getMessages().add(message("user", USER_TURN));
        prepare(conversation);
        conversation.addTool(second);
        PreparedConversation prepared = prepare(conversation);

        assertEquals(List.of(first), prepared.toolDefinitions(),
                "the frozen head still carries only the first render's palette");
        assertEquals(2, prepared.allToolDefinitions().size(),
                "the admitted tool reaches the model through the turns");
        assertEquals(1, conversation.getMessages().size(),
                "the admission is written into the turn about to be sent, not as a message of its own");
        OutgoingMessage<?> last = conversation.getLastOutgoingMessage();
        assertTrue(textOf(last.getContentBlocks()).contains(USER_TURN),
                "the turn stays the last outgoing message, the one its answer is read against");
        List<ContentBlocks.InfoBlock> notes = last.getContentBlocks().stream()
                .filter(ContentBlocks.InfoBlock.class::isInstance).map(ContentBlocks.InfoBlock.class::cast).toList();
        assertEquals(1, notes.size(), "an admission is introduced by one note of the framework, never by a text block a replay takes for the person's words");
        assertTrue(notes.getFirst().text().contains("Additional tools are now available"),
                "an admission is introduced as an addition, not presented as the initial palette");
        assertEquals("{\"tools\":[\"second_tool\"]}", notes.getFirst().detailsJson(), "the note names the admitted tools as a list");
        assertNull(notes.getFirst().humanText(), "a person is shown nothing of it");
        assertFalse(textOf(last.getContentBlocks()).contains("Additional tools"), "no text block of the turn carries the announcement");
        String sent = textOf(prepared.turns().getLast());
        assertTrue(sent.contains("\"type\":\"info\"") && sent.contains("\"details\":{\"tools\":[\"second_tool\"]}"),
                "the model is sent the note as a JSON object, in text: " + sent);
        assertEquals(List.of(second),
                last.getContentBlocks().stream().filter(b -> b instanceof ContentBlocks.ToolDefinitionBlock).toList(),
                "the turn carries only the newly admitted tool's definition");
        assertNotNull(last.getResponseHandler(), "and keeps the handler that parses the answer");
        prepare(conversation);
        assertEquals(1, last.getContentBlocks().stream().filter(b -> b instanceof ContentBlocks.ToolDefinitionBlock).count(),
                "reconciliation is idempotent - a render with nothing pending adds nothing");
    }

    /**
     * What a compaction does with what was declared after the first call: it goes into the
     * head, with what was there from the start, and out of the turns. What is declared after
     * that is written into the turn being sent again.
     */
    @Test
    void aToolAndASkillDeclaredAfterTheFirstCallMoveIntoTheHead_andWhatIsDeclaredAfterTheMoveGoesIntoTheTurnAgain() {
        ConversationContext conversation = TestModels.conversation(TestModels.small());
        ContentBlocks.ToolDefinitionBlock first = new ContentBlocks.ToolDefinitionBlock("first_tool", "initial", "{}");
        ContentBlocks.ToolDefinitionBlock second = new ContentBlocks.ToolDefinitionBlock("second_tool", "admitted later", "{}");
        ContentBlocks.ToolDefinitionBlock third = new ContentBlocks.ToolDefinitionBlock("third_tool", "admitted after the move", "{}");
        conversation.addTool(first);
        conversation.addSkill(skill("move.early", "EARLY-SKILL answer in one sentence"));
        conversation.getMessages().add(message("user", USER_TURN));
        prepare(conversation);
        conversation.addTool(second);
        conversation.addSkill(skill("move.late", "LATE-SKILL cite the port"));
        PreparedConversation before = prepare(conversation);
        assertEquals(List.of(first), before.toolDefinitions(), "fixture: the head holds the first call's tools");
        assertEquals(List.of("move.late"), skillsCarriedBy(conversation.getLastOutgoingMessage()), "fixture: the late skill is in the turn");

        assertTrue(conversation.moveDeclarationsToHead(), "there was something to move");
        PreparedConversation after = prepare(conversation);
        assertEquals(List.of(first, second), after.toolDefinitions(), "the tool definitions of the request hold both tools");
        assertEquals(List.of("move.early", "move.late"), names(conversation.getSystemSkills()), "and the system prompt holds both skills");
        OutgoingMessage<?> turn = conversation.getLastOutgoingMessage();
        assertEquals(1, conversation.getMessages().size(), "the turn is still there");
        assertEquals(List.of(), skillsCarriedBy(turn), "and carries no skill");
        assertTrue(turn.getContentBlocks().stream().noneMatch(block -> block instanceof ContentBlocks.ToolDefinitionBlock || block instanceof ContentBlocks.InfoBlock),
                "no tool definition, and no note announcing one: " + turn.getContentBlocks());
        assertTrue(textOf(turn.getContentBlocks()).contains(USER_TURN), "what the person wrote in it stays");
        assertEquals(after.systemText(), prepare(conversation).systemText(), "the head is frozen again: a second call sends the same system content");

        conversation.addTool(third);
        PreparedConversation later = prepare(conversation);
        assertEquals(List.of(first, second), later.toolDefinitions(), "a tool declared after the move leaves the head as it is");
        assertEquals(List.of(third), turn.getContentBlocks().stream().filter(block -> block instanceof ContentBlocks.ToolDefinitionBlock).toList(),
                "and is written into the turn being sent, as before");
    }

    @Test
    void aConversationWithNothingDeclaredLateIsLeftAsItIs_headThinkingAndFreeze() {
        ConversationContext conversation = TestModels.conversation(TestModels.small());
        conversation.putMainObjective("task", OBJECTIVE);
        conversation.addTool(new ContentBlocks.ToolDefinitionBlock("first_tool", "initial", "{}"));
        conversation.getMessages().add(message("user", USER_TURN));
        PreparedConversation sent = prepare(conversation);

        assertFalse(conversation.moveDeclarationsToHead(), "nothing was declared after the first call");
        conversation.putMainObjective("task", "DIVERGENT-AFTER-THE-FREEZE");
        PreparedConversation again = prepare(conversation);
        assertEquals(sent.systemText(), again.systemText(), "the head is still frozen: a write that differs is refused, and the system content is the one that was sent");
        assertEquals(sent.toolDefinitions(), again.toolDefinitions());
    }

    private static ai.redouble.nucleo.prompt.skill.Skill skill(String name, String body) {
        return ai.redouble.nucleo.prompt.skill.TestSkills.skill(name, body);
    }

    private static List<String> skillsCarriedBy(OutgoingMessage<?> message) {
        return message.getContentBlocks().stream().filter(SkillBlock.class::isInstance).map(block -> ((SkillBlock) block).skill().name()).toList();
    }

    private static List<String> names(List<ai.redouble.nucleo.prompt.skill.Skill> skills) {
        return skills.stream().map(ai.redouble.nucleo.prompt.skill.Skill::name).toList();
    }

    @Test
    void aSkillAdmittedBeforeTheFirstCallIsTheSystemPrompts_andOneAdmittedAfterItIsCarriedByTheTurnBeingSent() {
        ConversationContext conversation = conversation();
        conversation.addSkill(skill("prep.early", "EARLY-SKILL answer in one sentence"));
        assertEquals(List.of("prep.early"), names(conversation.getSystemSkills()), "before the first call every admitted skill is the system prompt's");
        prepare(conversation);
        assertEquals(List.of(), skillsCarriedBy(conversation.getLastOutgoingMessage()), "and no turn carries it");

        conversation.addSkill(skill("prep.late", "LATE-SKILL cite the port"));
        PreparedConversation prepared = prepare(conversation);
        assertEquals(List.of("prep.early"), names(conversation.getSystemSkills()), "the system prompt keeps the skills the first call was sent with");
        assertEquals(List.of("prep.early", "prep.late"), names(conversation.getLoadedSkills()), "the conversation holds both");
        OutgoingMessage<?> last = conversation.getLastOutgoingMessage();
        assertEquals(List.of("prep.late"), skillsCarriedBy(last), "the skill admitted later is a block of the turn about to be sent");
        assertTrue(textOf(last.getContentBlocks()).contains(USER_TURN), "which stays the turn its answer is read against");
        assertTrue(last.getContentBlocks().stream().noneMatch(InfoBlock.class::isInstance), "no note introduces it: the block is the skill");
        assertTrue(prepared.turns().getLast().contentBlocks().stream().anyMatch(SkillBlock.class::isInstance), "and the prepared turn hands it to the provider's client");

        prepare(conversation);
        assertEquals(List.of("prep.late"), skillsCarriedBy(conversation.getLastOutgoingMessage()), "a skill a turn carries is placed once");
        assertEquals(List.of("prep.early"), names(conversation.copy().getSystemSkills()), "a copy of the conversation keeps the same split");
    }

    @Test
    void aSkillWhoseTurnIsGoneIsCarriedByTheNextTurn_andAStoredConversationRestoresItInItsTurn() {
        ai.redouble.nucleo.prompt.skill.Skill late = skill("prep.restored", "RESTORED-SKILL cite the port");
        ai.redouble.nucleo.prompt.skill.SkillRegistry.register(late);
        ConversationContext conversation = conversation();
        prepare(conversation);
        conversation.addSkill(late);
        prepare(conversation);

        ConversationContext restored = conversation.toSnapshot().toConversation(StringResponseHandler.instance);
        assertEquals(List.of("prep.restored"), skillsCarriedBy(restored.getLastOutgoingMessage()), "the stored turn comes back with the skill it carried");
        prepare(restored);
        assertEquals(List.of(), names(restored.getSystemSkills()), "so the restored conversation's system prompt is the one that was sent");

        conversation.getMessages().removeLast();
        conversation.getMessages().add(message("user", "FOLLOW-UP after the turn that carried the skill was replaced"));
        prepare(conversation);
        assertEquals(List.of("prep.restored"), skillsCarriedBy(conversation.getLastOutgoingMessage()),
                "an admitted skill no turn carries any more is placed in the turn about to be sent, so it is always in front of the model");
    }

    @Test
    void declarationsAreAddOnly_aDriftedDefinitionIsDiscarded() {
        ConversationContext conversation = TestModels.conversation(TestModels.small());
        conversation.addTool(new ContentBlocks.ToolDefinitionBlock("tool", "original", "{}"));
        conversation.addTool(new ContentBlocks.ToolDefinitionBlock("tool", "drifted", "{}"));
        conversation.getMessages().add(message("user", USER_TURN));

        assertEquals("original", prepare(conversation).toolDefinitions().get(0).description(),
                "a name already declared is never redefined - definitions are immutable");
    }

    @Test
    void postFreeze_divergentPutIsALoudNoOp() {
        ConversationContext conversation = conversation();
        String before = prepare(conversation).systemText();
        conversation.putMainObjective("task", "SMUGGLED-CHANGE");
        conversation.putMainObjective("brand-new-key", "SMUGGLED-ADDITION");

        assertEquals(before, prepare(conversation).systemText(),
                "the frozen head is bit-identical after the refused puts - mutating it would"
                        + " silently invalidate the cached prefix");
    }

    @Test
    void postFreeze_renderedEqualRePutIsSilent() {
        ConversationContext conversation = conversation();
        prepare(conversation);
        conversation.putMainObjective("task", OBJECTIVE);

        assertTrue(prepare(conversation).systemText().contains(OBJECTIVE),
                "the sprinkle put - same slot, same rendered value - stays free forever");
    }

    @Test
    void postFreeze_nukeIsALoudNoOp() {
        ConversationContext conversation = conversation();
        String before = prepare(conversation).systemText();
        conversation.nukeMainObjective();

        assertEquals(before, prepare(conversation).systemText());
    }

    @Test
    void preFreeze_nukeClearsTheMap_derivedCompanionsReDerive() {
        ConversationContext conversation = TestModels.conversation(TestModels.small());
        conversation.putMainObjective("task", OBJECTIVE);
        conversation.nukeMainObjective();
        conversation.getMessages().add(message("user", USER_TURN));

        assertFalse(prepare(conversation).hasSystemText(),
                "nuke means nuke - no slot survives and nothing authored re-seeds itself");

        ConversationContext structured = TestModels.conversation(TestModels.small());
        structured.putMainObjective("task", OBJECTIVE);
        structured.nukeMainObjective();
        structured.getMessages().add(structuredAsk(USER_TURN));
        String systemText = prepare(structured).systemText();
        assertFalse(systemText.contains(OBJECTIVE), "the authored task stays nuked");
        assertTrue(systemText.contains("keys beginning with @"),
                "but the legend is not stored state - it derives from the contract the"
                        + " conversation still renders, the same way tool guidance derives"
                        + " from tools still declared");
    }

    @Test
    void snapshotRoundTrip_keysDeclarationsAndTheFreezeResetSurvive() {
        ConversationContext original = conversation();
        original.addTool(new ContentBlocks.ToolDefinitionBlock("probe_tool", "finds things", "{}"));
        String sent = prepare(original).systemText();

        ConversationContext restored = original.toSnapshot().toConversation(StringResponseHandler.instance);

        assertEquals(original.getMainObjective().keySet(), restored.getMainObjective().keySet(),
                "the objective map replays with its keys, in order");
        assertTrue(restored.announcedTools().containsKey("probe_tool"),
                "the head palette survives persistence");
        restored.putMainObjective("task", "REVISED-AFTER-RESTORE");
        assertTrue(prepare(restored).systemText().contains("REVISED-AFTER-RESTORE"),
                "a restored instance has not rendered, so composition is legal again - there"
                        + " is no warm provider cache to lose");
        assertTrue(sent.contains(OBJECTIVE), "and the original send carried the original task");
    }

    @Test
    void legacySnapshot_anonymousBlocksReplayUnderGeneratedKeys() {
        // A snapshot written before the objective became a keyed map carries an anonymous
        // block list; text replays under generated keys and head tools become declarations,
        // so the first render of the restored instance rebuilds the same head.
        ConversationPersistenceSnapshot snapshot = new ConversationPersistenceSnapshot();
        snapshot.setConversationId("legacy-conv");
        snapshot.setMainObjectiveBlocks(List.of(
                ContentBlockSnapshot.fromBlock(new ContentBlocks.TextBlock(OBJECTIVE), new ArtifactRegistry()),
                ContentBlockSnapshot.fromBlock(new ContentBlocks.ToolDefinitionBlock("legacy_tool", "from before", "{}"), new ArtifactRegistry())));

        ConversationContext restored = snapshot.toConversation(StringResponseHandler.instance);
        restored.getMessages().add(message("user", USER_TURN));
        PreparedConversation prepared = prepare(restored);

        assertTrue(prepared.systemText().contains(OBJECTIVE), "the anonymous text is back in the head");
        assertEquals("legacy_tool", prepared.toolDefinitions().get(0).name(),
                "the head tool declared its way back into the head");
    }

    @Test
    void systemRoleMessageIsRefused() {
        // System content goes through putMainObjective, never through a message. A message
        // claiming the system role is a corrupted conversation, and silently relabelling it
        // is how instruction text ends up indistinguishable from user input.
        ConversationContext conversation = conversation();
        conversation.getMessages().add(message("system", "smuggled instruction"));

        assertThrows(UncorrectableRuntimeLLMException.class, () -> prepare(conversation));
    }

    /**
     * A model with no tool channel writes its call in its text, and the turn records the call
     * as a block for whatever walks the conversation. The request carries the text alone; a
     * call the provider returned as a block travels as it came.
     */
    @Test
    void aCallParsedOutOfTheTurnsTextIsSentOnce_aCallTheProviderReturnedTravelsAsItCame() {
        String text = "{ \"final_answer\": false, \"tool_calls\": [ { \"tool_name\": \"search\", \"input\": {} } ] }";
        ConversationContext conversation = TestModels.conversation(TestModels.small());
        conversation.getMessages().add(message("user", USER_TURN));
        IncomingMessage<String> written = new IncomingMessage<>(StringResponseHandler.instance);
        written.setContentBlocks(List.of(new TextBlock(text), new ToolUseBlock("search#1", "search", "{}", true)));
        written.overwriteRawContent(text);
        conversation.getMessages().add(written);
        OutgoingMessage<String> firstResult = new OutgoingMessage<>(StringResponseHandler.instance);
        firstResult.setRole("user");
        firstResult.addToolResult("search#1", "{\"hits\":1}", false);
        conversation.getMessages().add(firstResult);
        IncomingMessage<String> returned = new IncomingMessage<>(StringResponseHandler.instance);
        List<ContentBlock> asReturned = List.of(new TextBlock("looking"), new ToolUseBlock("toolu_1", "search", "{}"));
        returned.setContentBlocks(asReturned);
        returned.overwriteRawContent("looking");
        conversation.getMessages().add(returned);
        OutgoingMessage<String> secondResult = new OutgoingMessage<>(StringResponseHandler.instance);
        secondResult.setRole("user");
        secondResult.addToolResult("toolu_1", "{\"hits\":2}", false);
        conversation.getMessages().add(secondResult);
        List<ProcessedMessageData> turns = prepare(conversation).turns();
        assertEquals(List.of(new TextBlock(text)), turns.get(1).contentBlocks(), "the turn's text holds the call; its record is not sent beside it");
        assertEquals(asReturned, turns.get(3).contentBlocks(), "a call the provider returned as a block is sent as before");
    }

    private static ConversationContext conversation() {
        ConversationContext conversation = TestModels.conversation(TestModels.small());
        conversation.putMainObjective("task", OBJECTIVE);
        conversation.getMessages().add(message("assistant", ASSISTANT_TURN));
        conversation.getMessages().add(message("user", USER_TURN));
        return conversation;
    }

    private static PreparedConversation prepare(ConversationContext conversation) {
        return conversation.prepareMessagesForLLM(new GenericContentFormatter(), false);
    }

    private static OutgoingMessage<String> message(String role, String text) {
        OutgoingMessage<String> message = new OutgoingMessage<>(StringResponseHandler.instance);
        message.setRole(role);
        message.addText(text);
        return message;
    }

    /** An ask whose handler renders an @-notation contract - the legend's trigger. */
    private static OutgoingMessage<ProbeAnswer> structuredAsk(String text) {
        OutgoingMessage<ProbeAnswer> message = new OutgoingMessage<>(new PojoResponseHandler<>(ProbeAnswer.class));
        message.setRole("user");
        message.addText(text);
        return message;
    }

    public static class ProbeAnswer {
        private String answer;
        public String getAnswer() {
            return answer;
        }
        public void setAnswer(String answer) {
            this.answer = answer;
        }
    }

    private static String textOf(ProcessedMessageData turn) {
        return textOf(turn.contentBlocks());
    }

    private static String textOf(java.util.List<ContentBlocks.ContentBlock> blocks) {
        StringBuilder sb = new StringBuilder();
        for (ContentBlocks.ContentBlock block : blocks) {
            if (block instanceof ContentBlocks.TextBlock tb) {
                sb.append(tb.text());
            }
        }
        return sb.toString();
    }
}
