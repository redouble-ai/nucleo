/*
 * Copyright 2024-present Redouble AI, Inc. Authors
 *
 * Licensed under the Apache-2.0 license (https://www.apache.org/licenses/LICENSE-2.0).
 */

package ai.redouble.nucleo.harness.conversation;

import ai.redouble.nucleo.harness.artifacts.*;
import ai.redouble.nucleo.harness.conversation.ContentBlocks.*;
import org.junit.jupiter.api.*;

import java.util.*;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Pins the restore-time message contracts of {@link ConversationPersistenceSnapshot}:
 * incoming messages persist their content blocks so tool_use ids survive; a tool_result
 * whose tool_use id appears NOWHERE in the transcript is dropped at restore (a provider
 * refuses the whole conversation over one orphan, so keeping it makes the stored
 * conversation permanently unanswerable); and a dehydrated message refuses to parse
 * until rehydrated with a handler. Also pins {@link OutgoingMessage#addText}'s refusal
 * of null/blank text - an empty block is not content.
 *
 * @author Andrey Santrosyan
 * @since 0.1 (2026-09-17)
 */
class ConversationRestoreContractTest {

    private static ConversationContext conversationWithToolExchange() {
        ConversationContext conversation = new ConversationContext();
        OutgoingMessage<String> question = new OutgoingMessage<>(StringResponseHandler.instance);
        question.setRole("user");
        question.addText("find the ports");
        conversation.addMessage(question);
        IncomingMessage<String> assistant = new IncomingMessage<>(StringResponseHandler.instance);
        assistant.setContentBlocks(List.of(
                new TextBlock("calling the tool"),
                new ToolUseBlock("toolu_matched", "search", "{\"q\":\"ports\"}")));
        conversation.addMessage(assistant);
        OutgoingMessage<String> matchedResult = new OutgoingMessage<>(StringResponseHandler.instance);
        matchedResult.setRole("user");
        matchedResult.addToolResult("toolu_matched", "{\"hits\":2}", false);
        conversation.addMessage(matchedResult);
        OutgoingMessage<String> orphanResult = new OutgoingMessage<>(StringResponseHandler.instance);
        orphanResult.setRole("user");
        orphanResult.addToolResult("toolu_orphan", "{\"hits\":0}", false);
        conversation.addMessage(orphanResult);
        return conversation;
    }

    @Test
    void incomingBlocksSurvivePersistence_soToolUseIdsExistForTheirResults() {
        ConversationContext restored = conversationWithToolExchange().toSnapshot()
                .toConversation(StringResponseHandler.instance);
        IncomingMessage<?> assistant = (IncomingMessage<?>) restored.getMessages().get(1);
        assertTrue(assistant.hasContentBlocks(), "the assistant turn keeps its blocks through persistence");
        assertTrue(assistant.getContentBlocks().stream().anyMatch(b -> b instanceof ToolUseBlock tu
                        && tu.toolUseId().equals("toolu_matched")),
                "the tool_use id survives for the tool_result that references it");
    }

    @Test
    void orphanToolResultIsDroppedAtRestore_matchedOnesSurvive() {
        ConversationContext restored = conversationWithToolExchange().toSnapshot()
                .toConversation(StringResponseHandler.instance);
        List<ToolResultBlock> results = new ArrayList<>();
        for (Message message : restored.getMessages()) {
            if (message instanceof OutgoingMessage<?> outgoing) {
                for (ContentBlock block : outgoing.getContentBlocks()) {
                    if (block instanceof ToolResultBlock tr) {
                        results.add(tr);
                    }
                }
            }
        }
        assertEquals(1, results.size(), "exactly the matched result survives");
        assertEquals("toolu_matched", results.get(0).toolUseId(),
                "the orphan was dropped: one unmatched tool_result makes the whole conversation"
                        + " unanswerable at the provider, so incomplete beats unanswerable");
    }

    /**
     * A response handler says how the answer to a turn is parsed, so of the restored turns
     * only the last, still waiting for its answer, takes the handler the restore was given.
     * A turn the model answered before the save is restored as the asking turn it was, and a
     * turn followed by another turn never was one.
     */
    @Test
    void aRestoredTurnThatWasAnsweredCarriesNoResponseHandler_onlyTheLastTurnTakesIt() {
        ConversationContext restored = conversationWithToolExchange().toSnapshot()
                .toConversation(StringResponseHandler.instance);
        List<Message> messages = restored.getMessages();
        assertNull(((OutgoingMessage<?>) messages.get(0)).getResponseHandler(),
                "the question was answered before the save: nothing is parsed with it again");
        assertTrue(((OutgoingMessage<?>) messages.get(0)).isAnsweredBeforeRestore(),
                "and it is restored as a turn that asked for a reply");
        assertNull(((OutgoingMessage<?>) messages.get(2)).getResponseHandler(),
                "a turn followed by another turn is history as well");
        assertFalse(((OutgoingMessage<?>) messages.get(2)).isAnsweredBeforeRestore(),
                "and it was never the turn the model was asked to answer");
        assertSame(StringResponseHandler.instance, ((OutgoingMessage<?>) messages.getLast()).getResponseHandler(),
                "the last turn still waits for its answer and takes the handler it is parsed with");
        assertSame(StringResponseHandler.instance, ((IncomingMessage<?>) messages.get(1)).getResponseHandler(),
                "an answer keeps the handler it is read with");
    }

    @Test
    void whatAMessageStatesAboutTheCacheSurvivesTheSnapshotRoundTrip() {
        ConversationContext conversation = conversationWithToolExchange();
        conversation.getMessages().get(0).setCacheability(Cacheability.PREFERRED);
        conversation.getMessages().get(1).setCacheability(Cacheability.NEVER);
        ConversationContext restored = conversation.toSnapshot().toConversation(StringResponseHandler.instance);
        assertEquals(Cacheability.PREFERRED, restored.getMessages().get(0).getCacheability(), "an outgoing message's value is restored");
        assertEquals(Cacheability.NEVER, restored.getMessages().get(1).getCacheability(), "an incoming message's value is restored");
        assertNull(restored.getMessages().get(2).getCacheability(),
                "a message that stated nothing is restored stating nothing, so it still takes its conversation's default");
    }

    @Test
    void aBooleanStoredBeforeCacheabilityIsReadAsPreferredOrAsNothing_andNeverWrittenAgain() throws Exception {
        MessageSnapshot flagged = ai.redouble.nucleo.harness.schema.NucleoJsonSerializer.parse(
                "{\"message_type\":\"outgoing\",\"role\":\"user\",\"enable_cache\":true}", MessageSnapshot.class);
        assertEquals(Cacheability.PREFERRED, flagged.getCacheability(),
                "a stored true asked for a breakpoint while the allowance lasted, which is what PREFERRED states;"
                        + " ALWAYS is only ever an engineer's own statement");
        MessageSnapshot unflagged = ai.redouble.nucleo.harness.schema.NucleoJsonSerializer.parse(
                "{\"message_type\":\"outgoing\",\"role\":\"user\",\"enable_cache\":false}", MessageSnapshot.class);
        assertNull(unflagged.getCacheability(), "a stored false stated nothing");
        String written = ai.redouble.nucleo.harness.schema.NucleoJsonSerializer.writeCompact(flagged);
        assertFalse(written.contains("enable_cache"), "the boolean is read and never written: " + written);
        assertTrue(written.contains("\"cacheability\":\"PREFERRED\""), "the value is stored by name: " + written);
    }

    @Test
    void theArtifactRegistrySurvivesTheSnapshotRoundTrip() {
        ConversationContext conversation = conversationWithToolExchange();
        ai.redouble.nucleo.harness.artifacts.WebPageArtifact artifact = new ai.redouble.nucleo.harness.artifacts.WebPageArtifact();
        artifact.setUrl("https://example.org/evidence");
        artifact.setTitle("Evidence page");
        conversation.getArtifactRegistry().register(artifact);
        String ref = artifact.getArtifactRef();
        assertNotNull(ref, "registration assigns the ref the restored registry must resolve");
        OutgoingMessage<String> naming = new OutgoingMessage<>(StringResponseHandler.instance);
        naming.setRole("user");
        naming.addText("The evidence is " + ref);
        conversation.addMessage(naming);
        ConversationContext restored = conversation.toSnapshot().toConversation(StringResponseHandler.instance);
        assertNotNull(restored.getArtifactRegistry().get(ref),
                "the registry survives message compaction AND persistence - a restored"
                        + " conversation resolves the refs its transcript still mentions");
    }

    @Test
    void artifactsAreStoredWholeWithTheSummariesAModelWasShown_andAPromptObjectTakesItsArtifactBack() throws Exception {
        ai.redouble.nucleo.harness.schema.TypeAliasRegistry.register(ListArtifact.class);
        ai.redouble.nucleo.harness.schema.TypeAliasRegistry.register(WebPageArtifact.class);
        ai.redouble.nucleo.harness.schema.TypeAliasRegistry.register(ContentBlockSnapshotRoundTripTest.Doc.class);
        ConversationContext conversation = conversationWithToolExchange();
        String body = "FULL-BODY " + "x".repeat(9000);
        WebPageArtifact page = new WebPageArtifact();
        page.setUrl("https://example.org/long");
        page.setTitle("Long page");
        page.setContent(body);
        WebPageArtifact row = new WebPageArtifact();
        row.setUrl("https://example.org/row");
        row.setContent("ROW-BODY " + "y".repeat(9000));
        ListArtifact<WebPageArtifact> list = new ListArtifact<>();
        list.setIterands(new ArrayList<>(List.of(row)));
        list.setIterandTypeAlias("link:web");
        conversation.getArtifactRegistry().register(page);
        conversation.getArtifactRegistry().register(list);
        // a tool returned both, so the conversation shows them and names them
        OutgoingMessage<String> returned = new OutgoingMessage<>(StringResponseHandler.instance);
        returned.setRole("user");
        returned.addToolResult("call-returning-artifacts", "{\"page\":{\"@ref\":\"" + page.getArtifactRef() + "\"},\"rows\":{\"@ref\":\"" + list.getArtifactRef() + "\"}}", false);
        conversation.addMessage(returned);
        ContentBlockSnapshotRoundTripTest.Doc doc = new ContentBlockSnapshotRoundTripTest.Doc();
        doc.setBody("the body of a document held by a prompt object");
        ContentBlockSnapshotRoundTripTest.Brief brief = new ContentBlockSnapshotRoundTripTest.Brief();
        brief.setDoc(doc);
        OutgoingMessage<String> withObject = new OutgoingMessage<>(StringResponseHandler.instance);
        withObject.setRole("user");
        withObject.addPojo(brief);
        conversation.addMessage(withObject);
        conversation.summarizeArtifacts((text, annotation) -> "MODEL-SUMMARY of " + annotation.value());
        assertEquals("MODEL-SUMMARY of web page content", page.getSummaries().get("content"), "the summary a model made is kept on the artifact");

        String stored = conversation.toSnapshot().toJson();
        assertTrue(stored.contains(body), "an artifact is stored with its full value, never its summary");
        ConversationContext restored = ConversationPersistenceSnapshot.fromJson(stored).toConversation(StringResponseHandler.instance);
        WebPageArtifact restoredPage = (WebPageArtifact) restored.getArtifactRegistry().get(page.getArtifactRef());
        assertEquals(body, restoredPage.getContent(), "so a restored conversation can still read the whole field");
        assertEquals("MODEL-SUMMARY of web page content", restoredPage.getSummaries().get("content"),
                "and shows the model the summary it was shown before, with no second call to make it");
        restored.summarizeArtifacts((text, annotation) -> fail("a kept summary is never asked for again: " + annotation.value()));
        @SuppressWarnings("unchecked")
        ListArtifact<WebPageArtifact> restoredList = (ListArtifact<WebPageArtifact>) restored.getArtifactRegistry().get(list.getArtifactRef());
        assertEquals(1, restoredList.getIterands().size(), "a list comes back with its rows");
        assertTrue(restoredList.getIterands().get(0).getContent().startsWith("ROW-BODY"), "each row whole");
        assertEquals("MODEL-SUMMARY of web page content", restoredList.getIterands().get(0).getSummaries().get("content"), "and with its kept summary");
        Object restoredObject = restored.getMessages().stream().filter(OutgoingMessage.class::isInstance).map(OutgoingMessage.class::cast)
                .flatMap(m -> ((List<?>) m.getContentBlocks()).stream()).filter(PojoBlock.class::isInstance).map(b -> ((PojoBlock) b).pojo()).findFirst().orElseThrow();
        assertSame(restored.getArtifactRegistry().get(doc.getArtifactRef()), ((ContentBlockSnapshotRoundTripTest.Brief) restoredObject).getDoc(),
                "a prompt object's artifact is the restored registry's own object");
    }

    @Test
    void dehydratedMessageRefusesToParse_untilRehydrated() throws Exception {
        IncomingMessage<String> stored = new IncomingMessage<>(StringResponseHandler.instance);
        stored.overwriteRawContent("the answer");
        IncomingMessage<?> restored = (IncomingMessage<?>) MessageSnapshot.fromMessage(stored, new ArtifactRegistry()).toMessage(null, null, new ArtifactRegistry());
        assertTrue(restored.isDehydrated(), "persistence loses the transient handler");
        assertThrows(DehydratedException.class, restored::getResponse,
                "parsing without a handler is refused, never guessed");
        @SuppressWarnings("unchecked")
        IncomingMessage<String> typed = (IncomingMessage<String>) restored;
        typed.rehydrate(StringResponseHandler.instance);
        assertEquals("the answer", typed.getResponse(), "rehydration restores parsing");
    }

    @Test
    void incomingRawContentFallsBackToItsTextBlocks() {
        IncomingMessage<String> message = new IncomingMessage<>(StringResponseHandler.instance);
        message.setContentBlocks(List.of(new TextBlock("first "), new TextBlock("second")));
        assertEquals("first second", message.getRawContent(),
                "with no raw text set, the text blocks are the content");
    }

    @Test
    void addTextSkipsNullAndBlank() {
        OutgoingMessage<String> message = new OutgoingMessage<>(StringResponseHandler.instance);
        message.addText(null);
        message.addText("   ");
        assertTrue(message.getContentBlocks().isEmpty(), "an empty block is not content");
    }
}
