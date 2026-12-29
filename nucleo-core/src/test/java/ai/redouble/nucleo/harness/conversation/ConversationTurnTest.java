/*
 * Copyright 2024-present Redouble AI, Inc. Authors
 *
 * Licensed under the Apache-2.0 license (https://www.apache.org/licenses/LICENSE-2.0).
 */

package ai.redouble.nucleo.harness.conversation;

import ai.redouble.nucleo.events.*;
import ai.redouble.nucleo.harness.conversation.ContentBlocks.*;
import ai.redouble.nucleo.harness.llm.*;
import ai.redouble.nucleo.harness.models.*;
import org.junit.jupiter.api.*;

import java.time.*;

import static org.junit.jupiter.api.Assertions.*;

/**
 * The turn a conversation composes for the caller: every add ({@code addText}, {@code addPojo},
 * {@code addToolResult}, {@code addUtterance}) writes into the last message when it is an
 * outgoing user-role one and opens a new one otherwise, so a tool's results and the ask that
 * follows them are one message; the response handler and the output request set through the
 * conversation land on that same turn, the last one set winning; an utterance keeps its turn
 * verbatim through compaction, and so does a message of one block from outside the conversation,
 * which keeps its type through the store while a block only the conversation writes is refused
 * as a message; the model's reply closes the turn, so the next add opens the
 * next one; a cache policy on the conversation renders every outgoing turn with a cache
 * breakpoint; and a turn with no handler is refused at the exchange, before anything is sent.
 *
 * @author Andrey Santrosyan
 * @since 0.1 (2026-10-15)
 */
class ConversationTurnTest {

    @Test
    void addsLandInOneTurnUntilTheModelAnswers() {
        ConversationContext conversation = TestModels.conversation(TestModels.small());
        conversation.addToolResult("call-1", "{\"ok\":true}", false);
        conversation.addText("What next?");
        conversation.setResponseHandler(StringResponseHandler.instance);
        assertEquals(1, conversation.getMessages().size(), "the results and the ask are one message, the one the model answers");
        OutgoingMessage<?> turn = conversation.getLastOutgoingMessage();
        assertEquals("user", turn.getRole());
        assertInstanceOf(ToolResultBlock.class, turn.getContentBlocks().getFirst(), "a tool result stays first in the turn");
        assertSame(StringResponseHandler.instance, turn.getResponseHandler(), "the handler set through the conversation is the turn's");
        conversation.addMessage(new IncomingMessage<>(StringResponseHandler.instance));
        conversation.addText("And then?");
        assertEquals(3, conversation.getMessages().size(), "the model's reply closed the turn, so the next add opened a new one");
        assertNotSame(turn, conversation.getLastOutgoingMessage());
    }

    @Test
    void theLastHandlerSetIsTheOneThatParses_andTheOutputRequestRidesTheSameTurn() {
        ConversationContext conversation = TestModels.conversation(TestModels.small());
        conversation.addText("Answer briefly.");
        conversation.setResponseHandler(StringResponseHandler.instance);
        PojoResponseHandler<Probe> typed = new PojoResponseHandler<>(Probe.class);
        conversation.setResponseHandler(typed);
        conversation.setRequestedOutputTokens(321);
        OutgoingMessage<?> turn = conversation.getLastOutgoingMessage();
        assertSame(typed, turn.getResponseHandler(), "a second set replaces the first in place, like any setter");
        assertEquals(321, turn.getRequestedOutputTokens(), "the output request is the turn's, not a message of its own");
        assertEquals(1, conversation.getMessages().size());
    }

    @Test
    void anUtteranceKeepsItsTurnVerbatimUntilTheLastLevelOfCompaction() {
        ConversationContext conversation = TestModels.conversation(TestModels.small());
        conversation.addText("Context the application wrote.");
        conversation.addUtterance("What the person actually said.");
        OutgoingMessage<?> turn = conversation.getLastOutgoingMessage();
        assertEquals(CompactFrom.MAXIMUM, turn.getCompactFrom(), "a turn carrying a person's words is summarized at the last level of compaction and at no level before it");
        assertEquals(1, conversation.getMessages().size(), "the utterance joined the turn already open");
    }

    @Test
    void aMarkTravelsThroughTheStore_andARecordStoredBeforeTheMarkExistedLoadsByItsYesOrNo() throws Exception {
        ConversationContext conversation = TestModels.conversation(TestModels.small());
        conversation.addText("Evidence the application wants kept for long.");
        conversation.getLastOutgoingMessage().setCompactFrom(CompactFrom.AGGRESSIVE);
        String stored = conversation.toSnapshot().toJson();
        ConversationContext restored = ConversationPersistenceSnapshot.fromJson(stored).toConversation(StringResponseHandler.instance);
        assertEquals(CompactFrom.AGGRESSIVE, restored.getMessages().getFirst().getCompactFrom(), "the mark is stored with its message");
        assertFalse(ai.redouble.nucleo.harness.schema.NucleoJsonSerializer.readTree(stored).get("messages").get(0).has("compactable"), "and no message is stored with the yes or no it replaced: " + stored);

        // as a record stored before the mark existed: no mark, and the yes or no in its place
        com.fasterxml.jackson.databind.node.ObjectNode old = (com.fasterxml.jackson.databind.node.ObjectNode) ai.redouble.nucleo.harness.schema.NucleoJsonSerializer.readTree(stored);
        com.fasterxml.jackson.databind.node.ObjectNode message = (com.fasterxml.jackson.databind.node.ObjectNode) old.get("messages").get(0);
        assertEquals("AGGRESSIVE", message.remove("compact_from").asText(), "fixture: the mark is stored under this name");
        message.put("compactable", false);
        ConversationContext pinned = ConversationPersistenceSnapshot.fromJson(old.toString()).toConversation(StringResponseHandler.instance);
        assertEquals(ConversationContext.OF_AN_UTTERANCE, pinned.getMessages().getFirst().getCompactFrom(), "\"no\" was what a person's words carried, and loads with their mark");
        message.put("compactable", true);
        ConversationContext plain = ConversationPersistenceSnapshot.fromJson(old.toString()).toConversation(StringResponseHandler.instance);
        assertEquals(CompactFrom.LIGHT, plain.getMessages().getFirst().getCompactFrom(), "\"yes\" was a message nobody marked");
    }

    @Test
    void aMessageOfOneBlockIsKeptAsAPersonsWordsAre_andKeepsItsTypeThroughTheStore() {
        ConversationContext conversation = TestModels.conversation(TestModels.small());
        conversation.addText("Context the application wrote.");
        InfoBlock note = new InfoBlock("a link in the last answer names nothing on the page", null, "The page found a broken link", UserNotificationEvent.Severity.WARNING, Instant.now());
        conversation.addUtterance(note);
        OutgoingMessage<?> turn = conversation.getLastOutgoingMessage();
        assertEquals(CompactFrom.MAXIMUM, turn.getCompactFrom(), "a message that starts an exchange is kept as long as a person's words are, whatever block it is");
        assertEquals(1, conversation.getMessages().size(), "the message joined the turn already open");
        assertSame(note, turn.getContentBlocks().getLast(), "the block is added as it is: a note stays a note, never a person's text");
        ConversationContext restored = conversation.toSnapshot().toConversation(StringResponseHandler.instance);
        assertEquals(turn.getContentBlocks(), ((OutgoingMessage<?>) restored.getMessages().getFirst()).getContentBlocks(),
                "the stored conversation keeps the note under its own type");
    }

    @Test
    void everyBlockFromOutsideTheConversationCanBeAMessage_andNoneTheConversationWrites() {
        assertTrue(ConversationContext.isMessageBlock(new TextBlock("words")));
        assertTrue(ConversationContext.isMessageBlock(new InfoBlock("a note", null, null, UserNotificationEvent.Severity.INFO, Instant.now())));
        assertTrue(ConversationContext.isMessageBlock(new ImageBlock("aGk=", "image/png", "a picture")));
        assertTrue(ConversationContext.isMessageBlock(new FileBlock("aGk=", "application/pdf", "a.pdf")));
        assertTrue(ConversationContext.isMessageBlock(new JsonBlock("{}")));
        assertTrue(ConversationContext.isMessageBlock(new PojoBlock(new Probe())));
        assertFalse(ConversationContext.isMessageBlock(new ToolUseBlock("call-1", "a_tool", "{}", false)));
        assertFalse(ConversationContext.isMessageBlock(new ToolResultBlock("call-1", "{}", false, false)));
        assertFalse(ConversationContext.isMessageBlock(new ThinkingBlock("thought", "signature")));
        assertFalse(ConversationContext.isMessageBlock(new RedactedThinkingBlock("data")));
        assertFalse(ConversationContext.isMessageBlock(new ToolDefinitionBlock("a_tool", "does a thing", "{}")));
        assertFalse(ConversationContext.isMessageBlock(new ReplyFormatBlock("a_format", "a definition")));
    }

    @Test
    void aBlockOnlyTheConversationWritesIsRefusedAsAMessage_andNothingIsAdded() {
        ConversationContext conversation = TestModels.conversation(TestModels.small());
        IllegalArgumentException refused = assertThrows(IllegalArgumentException.class,
                () -> conversation.addUtterance(new ToolResultBlock("call-1", "{}", false, false)));
        assertTrue(refused.getMessage().contains("ToolResultBlock"), "the refusal names the block: " + refused.getMessage());
        assertTrue(conversation.getMessages().isEmpty(), "a tool result with no use before it would make a provider refuse the whole history");
    }

    @Test
    void aMessageThatStatesNothingTakesTheConversationsCacheDefault() {
        ConversationContext conversation = TestModels.conversation(TestModels.small());
        conversation.addText("first");
        conversation.setResponseHandler(StringResponseHandler.instance);
        assertEquals(Cacheability.UNLIKELY, conversation.render(new GenericContentFormatter(), false).turns().getFirst().cacheability(),
                "a conversation that does not cache its turns renders a silent message UNLIKELY");
        conversation.setCacheTurns(true);
        assertEquals(Cacheability.AUTO, conversation.render(new GenericContentFormatter(), false).turns().getFirst().cacheability(),
                "one that caches its turns renders it AUTO, whoever added its blocks");
        assertNull(conversation.getLastOutgoingMessage().getCacheability(), "the default is the conversation's, not written onto the message");
    }

    @Test
    void aMessagesOwnCacheabilityWinsOverTheConversationsDefault() {
        ConversationContext conversation = TestModels.conversation(TestModels.small());
        conversation.addText("first");
        conversation.setResponseHandler(StringResponseHandler.instance);
        conversation.getLastOutgoingMessage().setCacheability(Cacheability.NEVER);
        conversation.setCacheTurns(true);
        assertEquals(Cacheability.NEVER, conversation.render(new GenericContentFormatter(), false).turns().getFirst().cacheability(),
                "what the message states is what the client is handed, with the conversation caching its turns");
        conversation.setCacheTurns(false);
        conversation.getLastOutgoingMessage().setCacheability(Cacheability.ALWAYS);
        assertEquals(Cacheability.ALWAYS, conversation.render(new GenericContentFormatter(), false).turns().getFirst().cacheability(),
                "and without it: a message that asks by name is heard in a conversation that caches nothing else");
    }

    @Test
    void aTurnWithoutAHandlerIsRefusedAtTheExchange() {
        ConversationContext conversation = TestModels.conversation(TestModels.small());
        conversation.addText("Nobody asked for an answer shape.");
        IllegalStateException refusal = assertThrows(IllegalStateException.class,
                () -> new ai.redouble.nucleo.tools.ResponseCorrection().exchange(null, conversation),
                "a turn that nobody asked to be parsed is refused before any call is made");
        assertTrue(refusal.getMessage().contains("setResponseHandler"), refusal.getMessage());
    }

    public static class Probe {
        private String answer;

        public String getAnswer() {
            return answer;
        }

        public void setAnswer(String answer) {
            this.answer = answer;
        }
    }
}
