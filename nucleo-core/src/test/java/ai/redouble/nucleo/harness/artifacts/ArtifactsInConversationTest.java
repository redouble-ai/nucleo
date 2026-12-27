/*
 * Copyright 2024-present Redouble AI, Inc. Authors
 *
 * Licensed under the Apache-2.0 license (https://www.apache.org/licenses/LICENSE-2.0).
 */

package ai.redouble.nucleo.harness.artifacts;

import ai.redouble.nucleo.harness.*;
import ai.redouble.nucleo.harness.artifacts.tools.*;
import ai.redouble.nucleo.harness.conversation.*;
import ai.redouble.nucleo.harness.conversation.ContentBlocks.*;
import ai.redouble.nucleo.harness.errors.*;
import ai.redouble.nucleo.harness.llm.*;
import ai.redouble.nucleo.harness.models.*;
import ai.redouble.nucleo.harness.tokens.*;
import org.junit.jupiter.api.*;

import java.util.*;
import java.util.concurrent.*;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Pins where a model is shown an artifact and how long the conversation holds it. An
 * artifact is shown in the turn that refers to it: after the object that holds it, in the
 * system content for one the objective holds, and inside a tool's result for one the result
 * returned. A result is a view, so an artifact returned by two tool calls is shown in both
 * and held once. What a turn or the objective showed is written into the conversation when
 * it is first sent and never rewritten: a record read again with other values is shown with
 * them in the result that read it again, the earlier result keeps what it showed, and a
 * restored conversation shows both as they were sent. A reference a tool wrote into a text of its own shows nothing, and the
 * artifact is held all the same. The conversation names an artifact by a reference written
 * as a field or mentioned in a text; {@code releaseUnnamedArtifacts} keeps the named ones
 * with everything they contain, a list with all its rows, and releases the rest. A saved
 * conversation is restored with the artifacts it names. {@code read_artifacts} returns held
 * artifacts whole, in the order asked, and refuses a reference that is not held. Two
 * artifacts under one reference are one: the later stands in for the earlier.
 *
 * @author Andrey Santrosyan
 * @since 0.1.6 (2026-11-26)
 */
class ArtifactsInConversationTest {

    @BeforeAll
    static void startDispatcher() {
        JobDispatcher.getInstance().start();
    }

    /** A plain object that holds an artifact in a field, as a tool's output or a thinker's input does. */
    public static class Holder {
        private WebPageArtifact page;

        public WebPageArtifact getPage() { return page; }
        public void setPage(WebPageArtifact page) { this.page = page; }
    }

    private static ConversationContext conversation() {
        return TestModels.conversation(TestModels.small());
    }

    private static WebPageArtifact page(String title) {
        WebPageArtifact artifact = new WebPageArtifact();
        artifact.setTitle(title);
        artifact.setUrl("https://example.com/" + title);
        return artifact;
    }

    private static OutgoingMessage<String> user(String text) {
        OutgoingMessage<String> message = new OutgoingMessage<>(StringResponseHandler.instance);
        message.setRole("user");
        message.addText(text);
        return message;
    }

    private static OutgoingMessage<String> result(String toolUseId, String payload) {
        OutgoingMessage<String> message = new OutgoingMessage<>(StringResponseHandler.instance);
        message.setRole("user");
        message.addToolResult(toolUseId, payload, false);
        return message;
    }

    /** The model's turn that asked for a tool: a restore keeps a tool's result only with the call that asked for it. */
    private static IncomingMessage<String> calling(String toolUseId) {
        IncomingMessage<String> call = new IncomingMessage<>(StringResponseHandler.instance);
        call.setContentBlocks(List.of(new ToolUseBlock(toolUseId, "fetch", "{}")));
        call.overwriteRawContent("");
        return call;
    }

    private static String asField(String ref) {
        return "{\"page\":{\"@ref\":\"" + ref + "\"}}";
    }

    private static String textOf(ProcessedMessageData turn) {
        StringBuilder text = new StringBuilder();
        for (ContentBlock block : turn.contentBlocks()) {
            text.append(ModelText.render(block)).append('\n');
        }
        return text.toString();
    }

    private static int occurrences(String text, String part) {
        int count = 0;
        for (int at = text.indexOf(part); at >= 0; at = text.indexOf(part, at + part.length())) {
            count++;
        }
        return count;
    }

    @Test
    void anArtifactInAnObjectIsShownAfterTheObject_inTheSameTurn() {
        ConversationContext conversation = conversation();
        Holder holder = new Holder();
        holder.setPage(page("in-a-turn"));
        OutgoingMessage<String> turn = user("look at this");
        turn.addPojo(holder);
        conversation.addMessage(turn);
        PreparedConversation prepared = conversation.render(new GenericContentFormatter(), false);
        assertEquals(1, prepared.turns().size());
        String text = textOf(prepared.turns().getFirst());
        String ref = holder.getPage().getArtifactRef();
        assertNotNull(ref, "writing the object registered the artifact");
        assertTrue(text.indexOf("\"@ref\"") < text.indexOf(ContentProcessor.ARTIFACTS_NOTE), "the object first, with the artifact as its reference, then the note of the artifact: " + text);
        assertTrue(text.contains(ref) && text.contains("https://example.com/in-a-turn"), "the note shows the artifact with its reference and its fields");
        conversation.prepareMessagesForLLM(new GenericContentFormatter(), false);
        assertTrue(turn.getContentBlocks().stream().anyMatch(ContentProcessor::isArtifactsNote), "a sent turn keeps the artifact as a note, which no person typed");
    }

    @Test
    void anArtifactTheObjectiveHoldsIsShownInTheSystemContent() {
        ConversationContext conversation = conversation();
        Holder holder = new Holder();
        holder.setPage(page("in-the-objective"));
        conversation.putMainObjective("input", holder);
        conversation.addMessage(user("begin"));
        PreparedConversation prepared = conversation.render(new GenericContentFormatter(), false);
        assertTrue(prepared.systemText().contains(ContentProcessor.ARTIFACTS_HEADER.trim()) && prepared.systemText().contains("https://example.com/in-the-objective"),
                "an artifact a thinker starts with is shown where the objective is: " + prepared.systemText());
        assertFalse(textOf(prepared.turns().getFirst()).contains("https://example.com/in-the-objective"), "and in no turn");
    }

    @Test
    void anArtifactReturnedTwiceIsShownInBothResults_andHeldOnce() {
        ConversationContext conversation = conversation();
        String ref = conversation.getArtifactRegistry().register(page("twice"));
        conversation.addMessage(user("read it"));
        conversation.addMessage(result("call-1", asField(ref)));
        conversation.addMessage(result("call-2", asField(ref)));
        PreparedConversation prepared = conversation.render(new GenericContentFormatter(), false);
        assertEquals(1, occurrences(textOf(prepared.turns().get(1)), "https://example.com/twice"), "shown in the first result");
        assertEquals(1, occurrences(textOf(prepared.turns().get(2)), "https://example.com/twice"), "and again in the second: a result is a view");
        assertEquals(1, conversation.getArtifactRegistry().size(), "held once");
    }

    @Test
    void theResultsOfATurnStayAsReturned_andOneNoteAfterThemShowsTheirArtifactsEachOnce() {
        ConversationContext conversation = conversation();
        String shared = conversation.getArtifactRegistry().register(page("in-both-results"));
        String own = conversation.getArtifactRegistry().register(page("in-the-second-only"));
        IncomingMessage<String> call = new IncomingMessage<>(StringResponseHandler.instance);
        call.setContentBlocks(List.of(new ToolUseBlock("call-1", "fetch", "{}"), new ToolUseBlock("call-2", "fetch", "{}")));
        call.overwriteRawContent("");
        conversation.addMessage(call);
        OutgoingMessage<String> results = result("call-1", asField(shared));
        results.addToolResult("call-2", "{\"a\":{\"@ref\":\"" + shared + "\"},\"b\":{\"@ref\":\"" + own + "\"}}", false);
        conversation.addMessage(results);
        conversation.prepareMessagesForLLM(new GenericContentFormatter(), false);
        List<ContentBlock> blocks = results.getContentBlocks();
        assertEquals(3, blocks.size(), "two results and one note of artifacts");
        assertEquals(asField(shared), ((ToolResultBlock)blocks.get(0)).resultJson(), "a result is what its tool returned and nothing more");
        assertInstanceOf(ToolResultBlock.class, blocks.get(1), "the results stay together, as a provider requires");
        assertTrue(ContentProcessor.isArtifactsNote(blocks.get(2)), "the artifacts are a note of their own, after the last result");
        InfoBlock note = (InfoBlock)blocks.get(2);
        assertNull(note.humanText(), "a person is shown nothing of the note");
        String shown = note.detailsJson();
        assertTrue(shown.startsWith("[") && shown.contains(shared) && shown.contains(own), "the details list each artifact with its reference: " + shown);
        assertEquals(1, occurrences(shown, "https://example.com/in-both-results"), "an artifact two results of the turn return is shown once");
        assertEquals(1, occurrences(shown, "https://example.com/in-the-second-only"));
    }

    @Test
    void removingTheShownArtifactsLeavesEveryMessageWithItsReferencesAlone_sentOrNot() {
        ConversationContext conversation = conversation();
        String first = conversation.getArtifactRegistry().register(page("shown-when-sent"));
        String second = conversation.getArtifactRegistry().register(page("never-shown"));
        conversation.addMessage(calling("call-1"));
        OutgoingMessage<String> sent = result("call-1", asField(first));
        conversation.addMessage(sent);
        assertTrue(textOf(conversation.prepareMessagesForLLM(new GenericContentFormatter(), false).turns().get(1)).contains("https://example.com/shown-when-sent"));
        conversation.addMessage(calling("call-2"));
        OutgoingMessage<String> unsent = result("call-2", asField(second));
        conversation.addMessage(unsent);

        conversation.removeShownArtifacts();
        assertEquals(List.of(new ToolResultBlock("call-1", asField(first), false)), sent.getContentBlocks(), "a sent turn loses the note its artifacts were written into and keeps its result");
        PreparedConversation next = conversation.prepareMessagesForLLM(new GenericContentFormatter(), false);
        String all = textOf(next.turns().get(1)) + textOf(next.turns().get(3));
        assertFalse(all.contains(ContentProcessor.ARTIFACTS_NOTE), "no later rendering shows an artifact in a message that was there at the removal, sent before it or not");
        assertTrue(all.contains(first) && all.contains(second), "each artifact stays named by its reference");
        assertEquals(List.of(new ToolResultBlock("call-2", asField(second), false)), unsent.getContentBlocks());
        assertNotNull(conversation.getArtifactRegistry().get(first), "the registry holds the artifacts, to be read by reference");
        assertNotNull(conversation.getArtifactRegistry().get(second));

        conversation.addMessage(calling("call-3"));
        conversation.addMessage(result("call-3", asField(second)));
        assertTrue(textOf(conversation.prepareMessagesForLLM(new GenericContentFormatter(), false).turns().get(5)).contains("https://example.com/never-shown"),
                "a result that arrives after the removal shows its artifacts as any result does");
        ConversationContext restored = conversation.toSnapshot().toConversation(StringResponseHandler.instance);
        assertFalse(textOf(restored.render(new GenericContentFormatter(), false).turns().get(1)).contains(ContentProcessor.ARTIFACTS_NOTE),
                "and a restored conversation shows none where they were removed");
    }

    /** The removal a compaction begins with stops at the model's latest turn: the results that answer it are what the model is about to read. */
    @Test
    void removingTheArtifactsShownBeforeTheNewestExchangeLeavesTheResultsOfTheLatestTurnAsTheyAre() {
        ConversationContext conversation = conversation();
        String earlier = conversation.getArtifactRegistry().register(page("returned-by-an-earlier-call"));
        String latest = conversation.getArtifactRegistry().register(page("returned-by-the-latest-call"));
        conversation.addMessage(calling("call-1"));
        OutgoingMessage<String> answered = result("call-1", asField(earlier));
        conversation.addMessage(answered);
        conversation.addMessage(calling("call-2"));
        OutgoingMessage<String> newest = result("call-2", asField(latest));
        conversation.addMessage(newest);

        conversation.removeShownArtifactsBeforeNewestExchange();
        PreparedConversation next = conversation.prepareMessagesForLLM(new GenericContentFormatter(), false);
        assertFalse(textOf(next.turns().get(1)).contains("https://example.com/returned-by-an-earlier-call"), "a result the model has answered names its artifact by reference alone");
        assertTrue(textOf(next.turns().get(1)).contains(earlier));
        assertTrue(textOf(next.turns().get(3)).contains("https://example.com/returned-by-the-latest-call"), "the results of the model's latest turn are sent with the artifact they returned");

        ConversationContext unanswered = conversation();
        String only = unanswered.getArtifactRegistry().register(page("shown-before-any-turn-of-the-model"));
        unanswered.addMessage(result("call-0", asField(only)));
        unanswered.removeShownArtifactsBeforeNewestExchange();
        assertTrue(textOf(unanswered.prepareMessagesForLLM(new GenericContentFormatter(), false).turns().getFirst()).contains("https://example.com/shown-before-any-turn-of-the-model"),
                "in a conversation the model has not answered yet nothing is removed");
    }

    @Test
    void removingArtifactsFromASentTurnDropsTheModelsThinking_andRemovingNoneKeepsIt() {
        ConversationContext conversation = conversation();
        String shown = conversation.getArtifactRegistry().register(page("shown-before-the-thinking"));
        conversation.addMessage(calling("call-1"));
        conversation.addMessage(result("call-1", asField(shown)));
        conversation.prepareMessagesForLLM(new GenericContentFormatter(), false);
        IncomingMessage<String> thought = new IncomingMessage<>(StringResponseHandler.instance);
        thought.setContentBlocks(List.of(new ThinkingBlock("reasoning about the page", "signature"), new RedactedThinkingBlock("redacted"), new ToolUseBlock("call-2", "fetch", "{}")));
        thought.overwriteRawContent("");
        conversation.addMessage(thought);
        conversation.addMessage(result("call-2", "{}"));
        ConversationContext untouched = conversation.copy();
        untouched.removeShownArtifacts();
        untouched.removeShownArtifacts();
        assertEquals(List.of(new ToolUseBlock("call-2", "fetch", "{}")), ((IncomingMessage<?>)untouched.getMessages().get(2)).getContentBlocks(),
                "the turn the model read before it thought has changed, so the thinking is no longer valid and leaves; the call stays");
        assertEquals(3, thought.getContentBlocks().size(), "the message the model returned is never rewritten");

        ConversationContext nothingShown = conversation();
        nothingShown.addMessage(user("a question"));
        nothingShown.addMessage(thought);
        nothingShown.addMessage(result("call-2", "{}"));
        nothingShown.removeShownArtifacts();
        assertSame(thought, nothingShown.getMessages().get(1), "no message changed, so the thinking is still valid and stays");
    }

    @Test
    void aTurnThatWasSentKeepsWhatItShowed_whenTheSameRecordIsReadAgainChanged() {
        ConversationContext conversation = conversation();
        WebPageArtifact asFirstRead = page("as-first-read");
        asFirstRead.setArtifactRef("«artifact:link:page~same02»");
        conversation.getArtifactRegistry().register(asFirstRead);
        conversation.addMessage(calling("call-1"));
        conversation.addMessage(result("call-1", asField("«artifact:link:page~same02»")));
        String sent = textOf(conversation.prepareMessagesForLLM(new GenericContentFormatter(), false).turns().get(1));
        assertTrue(sent.contains("https://example.com/as-first-read"));

        WebPageArtifact asReadAgain = page("as-read-again");
        asReadAgain.setArtifactRef("«artifact:link:page~same02»");
        conversation.getArtifactRegistry().register(asReadAgain);
        conversation.addMessage(calling("call-2"));
        conversation.addMessage(result("call-2", asField("«artifact:link:page~same02»")));
        PreparedConversation next = conversation.prepareMessagesForLLM(new GenericContentFormatter(), false);
        assertEquals(sent, textOf(next.turns().get(1)), "what was sent to a model is never rewritten: the earlier result shows the record as it was read then");
        String later = textOf(next.turns().get(3));
        assertTrue(later.contains("https://example.com/as-read-again") && !later.contains("as-first-read"), "the result that read it again shows it as it is now: " + later);
        assertSame(asReadAgain, conversation.getArtifactRegistry().get("«artifact:link:page~same02»"), "and the conversation holds the newest");

        ConversationContext restored = conversation.toSnapshot().toConversation(StringResponseHandler.instance);
        assertEquals(sent, textOf(restored.render(new GenericContentFormatter(), false).turns().get(1)),
                "a turn's artifacts are saved in the turn, so a restored conversation shows it as it was sent");
    }

    @Test
    void anObjectiveThatWasSentKeepsTheArtifactsItShowed() {
        ConversationContext conversation = conversation();
        Holder holder = new Holder();
        WebPageArtifact handed = page("as-handed");
        handed.setArtifactRef("«artifact:link:page~same03»");
        holder.setPage(handed);
        conversation.putMainObjective("input", holder);
        conversation.addMessage(user("begin"));
        String sent = conversation.prepareMessagesForLLM(new GenericContentFormatter(), false).systemText();
        assertTrue(sent.contains("https://example.com/as-handed"));
        WebPageArtifact changed = page("changed-since");
        changed.setArtifactRef("«artifact:link:page~same03»");
        conversation.getArtifactRegistry().register(changed);
        assertEquals(sent, conversation.prepareMessagesForLLM(new GenericContentFormatter(), false).systemText(), "the system content is what was first sent, whatever is read later");
        ConversationContext restored = conversation.toSnapshot().toConversation(StringResponseHandler.instance);
        assertTrue(restored.render(new GenericContentFormatter(), false).systemText().contains("https://example.com/as-handed"), "and a restored conversation shows it so too");
    }

    @Test
    void aReferenceAToolWroteIntoItsOwnTextShowsNothing_andTheArtifactIsHeld() {
        ConversationContext conversation = conversation();
        WebPageArtifact row = page("table-row");
        conversation.getArtifactRegistry().indexReachable(row);
        String ref = row.getArtifactRef();
        conversation.addMessage(user("search"));
        conversation.addMessage(result("call-1", "{\"table\":\"reference | title\\n" + ref + " | table-row\"}"));
        PreparedConversation prepared = conversation.render(new GenericContentFormatter(), false);
        String text = textOf(prepared.turns().getLast());
        assertFalse(text.contains(ContentProcessor.ARTIFACTS_NOTE), "a reference inside a text is no field, so nothing is shown beyond what the tool wrote: " + text);
        assertFalse(text.contains("https://example.com/table-row"));
        assertSame(row, conversation.getArtifactRegistry().get(ref), "the row resolves whole by its reference");
    }

    @Test
    void theConversationNamesWhatItsTextNames_asAFieldOrInAText() {
        ConversationContext conversation = conversation();
        ArtifactRegistry registry = conversation.getArtifactRegistry();
        String asField = registry.register(page("as-field"));
        String inText = registry.register(page("in-text"));
        registry.register(page("unnamed"));
        conversation.addMessage(user("the model's summary relies on " + inText));
        conversation.addMessage(result("call-1", asField(asField)));
        assertEquals(List.of(inText, asField), conversation.namedReferences(), "each reference once, in the order first named");
    }

    @Test
    void releasingKeepsWhatIsNamedWithWhatItContains_andReleasesTheRest() {
        ConversationContext conversation = conversation();
        ArtifactRegistry registry = conversation.getArtifactRegistry();
        WebPageArtifact first = page("row-1");
        WebPageArtifact second = page("row-2");
        ListArtifact<WebPageArtifact> list = new ListArtifact<>();
        list.setIterands(List.of(first, second));
        String listRef = registry.register(list);
        WebPageArtifact shown = page("shown-and-summarized-away");
        String shownRef = registry.register(shown);
        WebPageArtifact kept = page("kept-by-a-summary");
        String keptRef = registry.register(kept);
        conversation.addMessage(user("Summary: the list " + listRef + " was searched; " + keptRef + " states the cause."));
        conversation.releaseUnnamedArtifacts();
        assertSame(list, registry.get(listRef), "a named list is kept");
        assertSame(first, registry.get(first.getArtifactRef()), "with every row, shown or not");
        assertSame(second, registry.get(second.getArtifactRef()));
        assertSame(kept, registry.get(keptRef), "an artifact a summary names is kept");
        assertNull(registry.get(shownRef), "an artifact the text no longer names is released");
        assertEquals(2, registry.size());
    }

    @Test
    void aSavedConversationIsRestoredWithTheArtifactsItNames() {
        ConversationContext conversation = conversation();
        ArtifactRegistry registry = conversation.getArtifactRegistry();
        String named = registry.register(page("named"));
        String unnamed = registry.register(page("not-named"));
        conversation.addMessage(user("read it"));
        conversation.addMessage(calling("call-1"));
        conversation.addMessage(result("call-1", asField(named)));
        ConversationContext restored = conversation.toSnapshot().toConversation(StringResponseHandler.instance);
        assertNotNull(restored.getArtifactRegistry().get(named), "the artifact the text names is saved and restored");
        assertNull(restored.getArtifactRegistry().get(unnamed), "the one it does not name is not");
        String text = textOf(restored.render(new GenericContentFormatter(), false).turns().getLast());
        assertTrue(text.contains("https://example.com/named"), "and is shown again in the result that returned it: " + text);
    }

    @Test
    void twoArtifactsUnderOneReferenceAreOne_theLaterStandsIn() {
        ArtifactRegistry registry = new ArtifactRegistry();
        WebPageArtifact earlier = page("earlier");
        earlier.setArtifactRef("«artifact:link:page~same01»");
        WebPageArtifact later = page("later");
        later.setArtifactRef("«artifact:link:page~same01»");
        registry.register(earlier);
        registry.register(later);
        assertEquals(1, registry.size(), "one reference, one artifact");
        assertSame(later, registry.get("«artifact:link:page~same01»"));
    }

    private static ReadArtifactsOutput read(ArtifactRegistry registry, String... refs) throws Exception {
        ReadArtifactsTool tool = new ReadArtifactsTool(Job.workflow("read-artifacts-test", "read-artifacts-test"));
        tool.setArtifactRegistry(registry);
        ReadArtifactsInput input = new ReadArtifactsInput();
        input.setArtifacts(List.of(refs));
        tool.setInput(input);
        return JobDispatcher.getInstance().submit(tool).get();
    }

    @Test
    void readArtifactsReturnsHeldArtifactsWhole_inTheOrderAsked() throws Exception {
        ArtifactRegistry registry = conversation().getArtifactRegistry();
        WebPageArtifact top = page("top-level");
        WebPageArtifact held = page("held-only");
        registry.register(top);
        registry.indexReachable(held);
        ReadArtifactsOutput output = read(registry, held.getArtifactRef(), top.getArtifactRef());
        assertEquals(2, output.getArtifacts().size());
        assertSame(held, output.getArtifacts().get(0), "an artifact that was never shown whole is read like any other");
        assertSame(top, output.getArtifacts().get(1));
    }

    @Test
    void readArtifactsRefusesAReferenceThatIsNotHeld() {
        ArtifactRegistry registry = conversation().getArtifactRegistry();
        WebPageArtifact real = page("real");
        registry.register(real);
        ExecutionException refused = assertThrows(ExecutionException.class, () -> read(registry, real.getArtifactRef(), "«artifact:link:page~nosuch»"));
        assertInstanceOf(ResourceNotFoundException.class, refused.getCause(), "one reference that is not held refuses the whole call");
        assertTrue(((ResourceNotFoundException)refused.getCause()).isCorrectable(), "and the model can correct it");
    }
}
