/*
 * Copyright 2024-present Redouble AI, Inc. Authors
 *
 * Licensed under the Apache-2.0 license (https://www.apache.org/licenses/LICENSE-2.0).
 */

package ai.redouble.nucleo.tools.thinking;

import ai.redouble.nucleo.guardrails.*;
import ai.redouble.nucleo.harness.*;
import ai.redouble.nucleo.harness.conversation.ContentBlocks.*;
import ai.redouble.nucleo.harness.conversation.*;
import ai.redouble.nucleo.harness.llm.*;
import ai.redouble.nucleo.harness.models.*;
import ai.redouble.nucleo.harness.schema.*;
import ai.redouble.nucleo.prompt.skill.*;
import ai.redouble.nucleo.tools.*;
import ai.redouble.nucleo.tools.registry.*;
import com.fasterxml.jackson.databind.*;
import org.junit.jupiter.api.*;

import java.util.*;

import static org.junit.jupiter.api.Assertions.*;

/**
 * What a thinker gives up after a compaction replaced its history with one summary
 * ({@link AbstractThinker#releaseFromCatalog}). A tool the model activated from the catalog
 * leaves the thinker's registry and the conversation, a skill the model asked for leaves the
 * conversation, the turn about to be sent says so with the name and description of each, and
 * {@code request_tools} and {@code request_skill} bring them back. A tool or a skill stays
 * when the model could not be sure to get it back: the thinker's own, one the catalog no
 * longer offers, one admission would now refuse. A tool that a kept message holds a call to
 * stays as well.
 *
 * @author Andrey Santrosyan
 * @since 0.1.8 (2026-12-29)
 */
class CatalogReleaseTest {
    private static final Identifiable ROOT = Job.workflow("test-user", "catalog-release-test");
    private static final String READER = "catalog_reader";
    private static final String CITE = "release.cite";
    private static final Skill CITE_SKILL = TestSkills.skill(CITE, "How to cite a port", "CITE-BODY name the port and the berth");
    /** A skill that requires the other; the thinker's catalog leaves it out until a test lets it in. */
    private static final String BRIEF = "release.brief";
    private static final Skill BRIEF_SKILL = new TextSkill(BRIEF, CITE_SKILL.description(), CITE_SKILL.body(), Map.of(), List.of(Dependency.required(CITE)), null);

    @BeforeAll
    static void startDispatcher() {
        // admission guardrails are jobs; nothing here calls a model
        JobDispatcher.getInstance().start();
    }

    @BeforeEach
    void fresh() {
        ToolHub.getInstance().resetAll();
        SkillRegistry.resetAll();
        SkillRegistry.register(CITE_SKILL);
        SkillRegistry.register(BRIEF_SKILL);
    }

    /** The model asks for the skill, as {@code request_skill} does, and the next call carries it. */
    private static void admitCite(ReleaseThinker thinker, ConversationContext conversation) throws Exception {
        RequestSkillResult asked = ToolHub.getInstance().requestSkills(thinker, List.of(CITE), conversation);
        assertEquals(List.of(CITE), asked.getAdmitted(), "fixture: the skill is admitted: " + asked.getRejected());
        assertEquals(List.of(CITE), skillsSent(conversation), "fixture: the request carries the skill");
    }

    /** The names of the skills the next request carries, in the system prompt or in a turn. */
    private static List<String> skillsSent(ConversationContext conversation) {
        conversation.prepareMessagesForLLM(new GenericContentFormatter(), false);
        List<String> carried = new ArrayList<>(conversation.getSystemSkills().stream().map(Skill::name).toList());
        for (Message message : conversation.getMessages()) {
            if (message instanceof OutgoingMessage<?> outgoing) {
                outgoing.getContentBlocks().stream().filter(SkillBlock.class::isInstance).forEach(block -> carried.add(((SkillBlock) block).skill().name()));
            }
        }
        return carried;
    }

    /** A conversation that holds the thinker's tools as its first call sent them. */
    private static ConversationContext conversationOf(ReleaseThinker thinker) {
        ConversationContext conversation = TestModels.conversation(TestModels.small());
        conversation.addText("the task");
        conversation.addTools(thinker.buildToolDefinitionBlocks());
        conversation.prepareMessagesForLLM(new GenericContentFormatter(), false);
        return conversation;
    }

    /** The model activates the reader, as {@code request_tools} does, and the next call carries it. */
    private static void activateReader(ReleaseThinker thinker, ConversationContext conversation) throws Exception {
        RequestToolsResult asked = ToolHub.getInstance().requestTools(thinker, List.of(READER), thinker.toolRegistry);
        assertEquals(List.of(READER), asked.getAdmitted(), "fixture: the reader is admitted: " + asked.getRejected());
        conversation.addTools(thinker.buildToolDefinitionBlocks());
        assertTrue(sent(conversation).contains(READER), "fixture: the request carries the reader's definition");
    }

    /** The names of the tools whose definitions the next request carries, in the head or in a turn. */
    private static Set<String> sent(ConversationContext conversation) {
        conversation.prepareMessagesForLLM(new GenericContentFormatter(), false);
        return conversation.announcedTools().keySet();
    }

    private static InfoBlock releaseNote(ConversationContext conversation) {
        for (Message message : conversation.getMessages()) {
            if (message instanceof OutgoingMessage<?> outgoing) {
                for (ContentBlock block : outgoing.getContentBlocks()) {
                    if (block instanceof InfoBlock info && AbstractThinker.RELEASED.equals(info.text())) {
                        return info;
                    }
                }
            }
        }
        return null;
    }

    @Test
    void aToolActivatedFromTheCatalogIsReleased_namedInANoteWithItsDescription_andActivatedAgainOnRequest() throws Exception {
        ReleaseThinker thinker = new ReleaseThinker();
        ConversationContext conversation = conversationOf(thinker);
        activateReader(thinker, conversation);
        Set<String> own = new LinkedHashSet<>(sent(conversation));
        own.remove(READER);

        thinker.releaseFromCatalog(conversation);
        assertFalse(thinker.toolRegistry.hasTool(READER), "the thinker no longer holds the released tool");
        assertEquals(own, sent(conversation), "the next request carries the definitions of the other tools and not the released one's");
        assertTrue(thinker.toolRegistry.hasTool(RequestToolsProvider.NAME), "request_tools stays, it is how the tool comes back");

        InfoBlock note = releaseNote(conversation);
        assertNotNull(note, "the turn about to be sent says what was released");
        JsonNode tools = NucleoJsonSerializer.readTree(note.detailsJson()).get("tools");
        assertEquals(1, tools.size(), "one tool was released: " + tools);
        assertEquals(READER, tools.get(0).get("name").asText());
        assertEquals("Test tool that reads", tools.get(0).get("description").asText(), "the note carries the tool's description, so the model knows what it can get back");
        assertTrue(note.text().contains(RequestToolsProvider.NAME), "and names the tool that activates it again");

        RequestToolsResult again = ToolHub.getInstance().requestTools(thinker, List.of(READER), thinker.toolRegistry);
        assertEquals(List.of(READER), again.getAdmitted(), "the released tool is admitted again: " + again.getRejected());
        conversation.addTools(thinker.buildToolDefinitionBlocks());
        assertTrue(sent(conversation).contains(READER), "and its definition is in the next request");
        assertEquals(Set.of(READER), thinker.toolRegistry.admittedFromCatalog(), "and it can be released again");
    }

    @Test
    void aToolTheThinkerDeclaresAsItsOwnStays_alsoWhenTheCatalogOffersIt() {
        OwnReaderThinker thinker = new OwnReaderThinker();
        ConversationContext conversation = conversationOf(thinker);
        assertTrue(sent(conversation).contains(READER), "fixture: the thinker starts with the reader");
        assertTrue(ToolHub.getInstance().catalogOf(thinker).stream().anyMatch(provider -> provider.name().equals(READER)), "fixture: and its catalog offers it too");

        thinker.releaseFromCatalog(conversation);
        assertTrue(thinker.toolRegistry.hasTool(READER), "a tool the thinker was built with is not released");
        assertTrue(sent(conversation).contains(READER));
        assertNull(releaseNote(conversation), "nothing was released, so no note is written");
    }

    @Test
    void aToolTheCatalogNoLongerOffersStays() throws Exception {
        ReleaseThinker thinker = new ReleaseThinker();
        ConversationContext conversation = conversationOf(thinker);
        activateReader(thinker, conversation);
        thinker.withheld.add(READER);

        thinker.releaseFromCatalog(conversation);
        assertTrue(thinker.toolRegistry.hasTool(READER), "a tool the model could not ask for again is not released");
        assertTrue(sent(conversation).contains(READER));
        assertNull(releaseNote(conversation));
    }

    @Test
    void aToolAdmissionWouldNowRefuseStays() throws Exception {
        ReleaseThinker thinker = new ReleaseThinker();
        ConversationContext conversation = conversationOf(thinker);
        activateReader(thinker, conversation);
        ToolHub.getInstance().registerAdmission(null, CatalogCallTest.ReaderTool.class, DenyingGuard::new);

        thinker.releaseFromCatalog(conversation);
        assertTrue(thinker.toolRegistry.hasTool(READER), "a tool that would not be granted again is not released");
        assertTrue(sent(conversation).contains(READER));
        assertNull(releaseNote(conversation));
    }

    @Test
    void aToolAKeptMessageCallsStays_andIsReleasedOnceNoMessageCallsIt() throws Exception {
        ReleaseThinker thinker = new ReleaseThinker();
        ConversationContext conversation = conversationOf(thinker);
        activateReader(thinker, conversation);
        IncomingMessage<String> calling = new IncomingMessage<>(StringResponseHandler.instance);
        calling.setContentBlocks(List.of(new ToolUseBlock("id_1", READER, "{\"value\":\"north\"}")));
        conversation.getMessages().add(calling);
        conversation.addToolResult("id_1", "{\"result\":\"ok\"}", false);

        thinker.releaseFromCatalog(conversation);
        assertTrue(thinker.toolRegistry.hasTool(READER), "a call the compaction kept keeps its tool defined");
        assertTrue(sent(conversation).contains(READER));
        assertNull(releaseNote(conversation));

        // as MAXIMUM leaves it: the exchange is a summary, and no message calls the tool
        conversation.getMessages().subList(conversation.getMessages().indexOf(calling), conversation.getMessages().size()).clear();
        conversation.addText("SUMMARY");
        thinker.releaseFromCatalog(conversation);
        assertFalse(thinker.toolRegistry.hasTool(READER));
        assertFalse(sent(conversation).contains(READER));
        assertNotNull(releaseNote(conversation));
    }

    @Test
    void aSkillTheModelAskedForIsReleased_namedInTheNoteWithItsDescription_andAdmittedAgainOnRequest() throws Exception {
        ReleaseThinker thinker = new ReleaseThinker();
        ConversationContext conversation = conversationOf(thinker);
        admitCite(thinker, conversation);

        thinker.releaseFromCatalog(conversation);
        assertEquals(List.of(), conversation.getLoadedSkills(), "the conversation no longer holds the released skill");
        assertEquals(List.of(), skillsSent(conversation), "and the next request carries it nowhere, system prompt or turn");
        assertTrue(thinker.toolRegistry.hasTool(RequestSkillProvider.NAME), "request_skill stays, it is how the skill comes back");

        InfoBlock note = releaseNote(conversation);
        assertNotNull(note, "the turn about to be sent says what was released");
        JsonNode details = NucleoJsonSerializer.readTree(note.detailsJson());
        assertEquals(0, details.get("tools").size(), "no tool was released: " + details);
        assertEquals(1, details.get("skills").size(), "one skill was released: " + details);
        assertEquals(CITE, details.get("skills").get(0).get("name").asText());
        assertEquals("How to cite a port", details.get("skills").get(0).get("description").asText(), "the note carries the skill's description, so the model knows what it can get back");
        assertTrue(note.text().contains(RequestSkillProvider.NAME), "and names the tool that admits it again");

        RequestSkillResult again = ToolHub.getInstance().requestSkills(thinker, List.of(CITE), conversation);
        assertEquals(List.of(CITE), again.getAdmitted(), "the released skill is admitted again: " + again.getRejected());
        assertEquals(List.of(CITE), skillsSent(conversation), "and the next request carries it, once");
        assertEquals(Set.of(CITE), conversation.skillsRequested(), "and it can be released again");
    }

    @Test
    void aToolAndASkillReleasedTogetherShareOneNote() throws Exception {
        ReleaseThinker thinker = new ReleaseThinker();
        ConversationContext conversation = conversationOf(thinker);
        activateReader(thinker, conversation);
        admitCite(thinker, conversation);

        thinker.releaseFromCatalog(conversation);
        JsonNode details = NucleoJsonSerializer.readTree(releaseNote(conversation).detailsJson());
        assertEquals(READER, details.get("tools").get(0).get("name").asText());
        assertEquals(CITE, details.get("skills").get(0).get("name").asText());
        assertEquals(1, conversation.getMessages().stream().filter(OutgoingMessage.class::isInstance)
                .flatMap(message -> ((OutgoingMessage<?>) message).getContentBlocks().stream())
                .filter(block -> block instanceof InfoBlock info && AbstractThinker.RELEASED.equals(info.text())).count(), "one note for both");
    }

    @Test
    void aSkillTheApplicationAdmittedStays_alsoWhenTheCatalogOffersIt() {
        ReleaseThinker thinker = new ReleaseThinker();
        ConversationContext conversation = conversationOf(thinker);
        conversation.addSkill(CITE_SKILL);
        assertEquals(List.of(CITE), skillsSent(conversation), "fixture: the request carries the skill");
        assertTrue(ToolHub.getInstance().skillCatalogOf(thinker).stream().anyMatch(skill -> skill.name().equals(CITE)), "fixture: and the skill catalog offers it too");

        thinker.releaseFromCatalog(conversation);
        assertEquals(List.of(CITE), skillsSent(conversation), "a skill the model did not ask for is not released");
        assertNull(releaseNote(conversation), "nothing was released, so no note is written");
    }

    @Test
    void aSkillTheCatalogNoLongerOffersStays() throws Exception {
        ReleaseThinker thinker = new ReleaseThinker();
        ConversationContext conversation = conversationOf(thinker);
        admitCite(thinker, conversation);
        thinker.withheld.add(CITE);

        thinker.releaseFromCatalog(conversation);
        assertEquals(List.of(CITE), skillsSent(conversation), "a skill the model could not ask for again is not released");
        assertNull(releaseNote(conversation));
    }

    @Test
    void aSkillAdmissionWouldNowRefuseStays() throws Exception {
        ReleaseThinker thinker = new ReleaseThinker();
        ConversationContext conversation = conversationOf(thinker);
        admitCite(thinker, conversation);
        ToolHub.getInstance().registerSkillAdmission(null, CITE, DenyingGuard::new);

        thinker.releaseFromCatalog(conversation);
        assertEquals(List.of(CITE), skillsSent(conversation), "a skill that would not be granted again is not released");
        assertNull(releaseNote(conversation));
    }

    @Test
    void aSkillThatAnOfferedSkillRequiresStays() throws Exception {
        ReleaseThinker thinker = new ReleaseThinker();
        ConversationContext conversation = conversationOf(thinker);
        admitCite(thinker, conversation);
        // the catalog now offers a skill that requires the one the model asked for
        thinker.withheld.remove(BRIEF);
        thinker.reconcileToolRegistry();
        assertEquals(List.of(CITE), thinker.capabilityResolution().requiredSkills().stream().map(Skill::name).toList(), "fixture: the skill is required now");

        thinker.releaseFromCatalog(conversation);
        assertEquals(List.of(CITE), skillsSent(conversation), "a required skill is held for as long as what requires it is offered");
        assertNull(releaseNote(conversation));
    }

    @Test
    void aCopyOfTheConversationKnowsWhichSkillsTheModelAskedFor() throws Exception {
        ReleaseThinker thinker = new ReleaseThinker();
        ConversationContext conversation = conversationOf(thinker);
        admitCite(thinker, conversation);

        // a compaction works on a copy of the conversation and hands that copy back
        ConversationContext copy = conversation.copy();
        thinker.releaseFromCatalog(copy);
        assertEquals(List.of(), skillsSent(copy), "the skill is released from the copy as from the original");
    }

    // ======================== Fixtures ========================

    static class DenyingGuard extends AbstractAdmissionGuardrail {
        DenyingGuard(Identifiable parent) {
            super(parent);
        }

        @Override
        protected void checkAdmission() throws GuardrailException {
            throw new GuardrailException("not any more");
        }
    }

    /** A thinker with no tool of its own and a catalog of one reader and one writer. */
    private static class ReleaseThinker extends AbstractThinker<VoidThinkerInput, VoidThinkerOutput> {
        /** A tool or a skill this thinker narrows out of its catalog, when set. */
        final Set<String> withheld = new HashSet<>(Set.of(BRIEF));

        ReleaseThinker() {
            super(ROOT, new ThinkerDeclaration(Grade.SMALL, OutputSize.COMPACT), false);
        }

        @Override
        public Depth getDepth() {
            return Depth.STANDARD;
        }

        @Override
        protected List<Class<? extends Tool>> declareDefaultTools() {
            return List.of();
        }

        @Override
        protected ToolSelector declareCompatibleTools() {
            return new ToolSelector(CatalogCallTest.ReaderTool.class, CatalogCallTest.WriterTool.class);
        }

        @Override
        protected SkillSelector declareCompatibleSkills() {
            return new SkillSelector(CITE, BRIEF);
        }

        @Override
        protected Set<Skill> reconcileSkillCatalog(Set<Skill> compatible) {
            Set<Skill> kept = new LinkedHashSet<>();
            for (Skill skill : compatible) {
                if (!withheld.contains(skill.name())) {
                    kept.add(skill);
                }
            }
            return kept;
        }

        @Override
        protected Set<ToolProvider> reconcileCatalog(Set<ToolProvider> compatible) {
            Set<ToolProvider> kept = new LinkedHashSet<>();
            for (ToolProvider provider : compatible) {
                if (!withheld.contains(provider.name())) {
                    kept.add(provider);
                }
            }
            return kept;
        }

        @Override
        protected void runThinkingLoop(ConversationContext conversation, JobContext<VoidThinkerOutput> context) {
        }

        @Override
        protected VoidThinkerOutput getResult() {
            return null;
        }
    }

    /** The same catalog, and the reader among the tools the thinker is built with. */
    private static class OwnReaderThinker extends ReleaseThinker {
        @Override
        protected List<Class<? extends Tool>> declareDefaultTools() {
            return List.of(CatalogCallTest.ReaderTool.class);
        }
    }
}
