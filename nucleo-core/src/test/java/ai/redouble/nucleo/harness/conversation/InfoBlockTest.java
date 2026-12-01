/*
 * Copyright 2024-present Redouble AI, Inc. Authors
 *
 * Licensed under the Apache-2.0 license (https://www.apache.org/licenses/LICENSE-2.0).
 */

package ai.redouble.nucleo.harness.conversation;

import ai.redouble.nucleo.events.*;
import ai.redouble.nucleo.harness.artifacts.*;
import ai.redouble.nucleo.harness.conversation.ContentBlocks.*;
import ai.redouble.nucleo.harness.errors.*;
import ai.redouble.nucleo.harness.llm.*;
import ai.redouble.nucleo.harness.llm.encode.*;
import ai.redouble.nucleo.harness.models.*;
import ai.redouble.nucleo.harness.tokens.*;
import org.junit.jupiter.api.*;

import java.time.*;
import java.util.*;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Pins the note the runtime adds to a user turn ({@link InfoBlock}): it is added through
 * {@code ConversationContext.addInfo} into the turn about to be sent, the model is sent it as
 * the text of one JSON object whose bytes are fixed, a person's text never reaches the model,
 * and a stored conversation keeps the note under a type of its own with everything it holds.
 *
 * @author Andrey Santrosyan
 * @since 0.1.6 (2026-12-01)
 */
class InfoBlockTest {

    private static final Instant WHEN = Instant.parse("2026-12-01T10:15:30Z");

    @Test
    void theModelIsSentOneJsonObjectWhoseBytesAreFixed() {
        InfoBlock words = new InfoBlock("The message above got no answer.", null, "Message processing failed", UserNotificationEvent.Severity.ERROR, WHEN);
        assertEquals("{\"type\":\"info\",\"severity\":\"ERROR\",\"timestamp\":\"2026-12-01T10:15:30Z\",\"text\":\"The message above got no answer.\"}",
                words.modelJson(), "these bytes are in the cached prefix of every later request");
        assertFalse(words.modelJson().contains("Message processing failed"), "what a person is shown is never sent to the model");
        InfoBlock structured = new InfoBlock("Additional tools are now available.", "{\"tools\":[\"a\",\"b\"]}", null, UserNotificationEvent.Severity.INFO, WHEN);
        assertEquals("{\"type\":\"info\",\"severity\":\"INFO\",\"timestamp\":\"2026-12-01T10:15:30Z\",\"text\":\"Additional tools are now available.\",\"details\":{\"tools\":[\"a\",\"b\"]}}",
                structured.modelJson(), "details are a JSON value of the object, escaped nowhere");
    }

    @Test
    void aNoteStatesItsSeverityAndItsTime_andItsTextIsNotPoliced() {
        assertThrows(NullPointerException.class, () -> new InfoBlock("text", null, null, null, WHEN));
        assertThrows(NullPointerException.class, () -> new InfoBlock("text", null, null, UserNotificationEvent.Severity.INFO, null));
        assertDoesNotThrow(() -> new InfoBlock("", null, null, UserNotificationEvent.Severity.INFO, WHEN));
    }

    @Test
    void addInfoPutsTheNoteIntoTheTurnAboutToBeSent_stampedThen() {
        ConversationContext conversation = TestModels.conversation(TestModels.small());
        conversation.addUtterance("a question");
        Instant before = Instant.now();
        conversation.addInfo("a note for the model", "a line for a person", UserNotificationEvent.Severity.WARNING);
        conversation.addUtterance("the next question");
        assertEquals(1, conversation.getMessages().size(), "the note joins the turn; it is no message of its own");
        List<ContentBlock> blocks = ((OutgoingMessage<?>) conversation.getMessages().getFirst()).getContentBlocks();
        assertEquals(new TextBlock("a question"), blocks.get(0));
        InfoBlock note = assertInstanceOf(InfoBlock.class, blocks.get(1), "between the person's two messages, in the order it was added");
        assertEquals(new TextBlock("the next question"), blocks.get(2));
        assertEquals("a note for the model", note.text());
        assertEquals("a line for a person", note.humanText());
        assertEquals(UserNotificationEvent.Severity.WARNING, note.severity());
        assertNull(note.detailsJson());
        assertFalse(note.timestamp().isBefore(before));
        assertFalse(note.timestamp().isAfter(Instant.now()));
    }

    @Test
    void aNoteReachesAProviderAsText_inItsPlace() {
        ConversationContext conversation = TestModels.conversation(TestModels.small());
        InfoBlock note = new InfoBlock("a note for the model", null, "a line for a person", UserNotificationEvent.Severity.INFO, WHEN);
        List<ContentBlock> sent = new ContentProcessor(conversation).processForLLM(List.of(new TextBlock("before"), note, new TextBlock("after")));
        assertEquals(List.of(new TextBlock("before"), new TextBlock(note.modelJson()), new TextBlock("after")), sent,
                "the note is lowered to the text of its JSON before any provider client sees it");
        assertEquals(note.modelJson(), ModelText.render(note), "and is counted as that text");
    }

    @Test
    void aNoteThatReachesAnEncoderUnloweredIsRefused() {
        InfoBlock note = new InfoBlock("a note", null, null, UserNotificationEvent.Severity.INFO, WHEN);
        assertThrows(UncorrectableRuntimeLLMException.class, () -> new InfoBlockEncoder<String>().encode(note));
    }

    @Test
    void aStoredNoteKeepsItsTypeAndAllItHolds() {
        ArtifactRegistry registry = new ArtifactRegistry();
        InfoBlock note = new InfoBlock("a note for the model", "{\"tools\":[\"a\"]}", "a line for a person", UserNotificationEvent.Severity.SUCCESS, WHEN);
        ContentBlockSnapshot stored = ContentBlockSnapshot.fromBlock(note, registry);
        assertEquals("info", stored.getType(), "a type of its own: what replays the conversation never takes it for a text block");
        assertEquals("a note for the model", stored.getText());
        assertEquals("a line for a person", stored.getHumanText());
        assertEquals("SUCCESS", stored.getSeverity());
        assertEquals("2026-12-01T10:15:30Z", stored.getTimestamp());
        assertEquals(note, stored.toBlock(registry), "and reads back as the note it was");
        InfoBlock bare = new InfoBlock("words alone", null, null, UserNotificationEvent.Severity.INFO, WHEN);
        ContentBlockSnapshot storedBare = ContentBlockSnapshot.fromBlock(bare, registry);
        assertNull(storedBare.getHumanText(), "a note with nothing for a person stores nothing for one");
        assertEquals(bare, storedBare.toBlock(registry));
    }

    @Test
    void aConversationWithANoteRestoresWithTheNoteInItsPlace() {
        ConversationContext conversation = TestModels.conversation(TestModels.small());
        conversation.addUtterance("a question");
        conversation.addInfo("a note for the model", "a line for a person", UserNotificationEvent.Severity.ERROR);
        conversation.addUtterance("the next question");
        List<ContentBlock> live = ((OutgoingMessage<?>) conversation.getMessages().getFirst()).getContentBlocks();
        ConversationContext restored = conversation.toSnapshot().toConversation(StringResponseHandler.instance);
        assertEquals(live, ((OutgoingMessage<?>) restored.getMessages().getFirst()).getContentBlocks(),
                "the same blocks in the same order, the note with its texts, severity and time");
    }

    @Test
    void aMessagesRawContentShowsAPlaceholderForANote() {
        ConversationContext conversation = TestModels.conversation(TestModels.small());
        conversation.addUtterance("a question");
        conversation.addInfo("a note for the model", "a line for a person", UserNotificationEvent.Severity.WARNING);
        String raw = conversation.getMessages().getFirst().getRawContent();
        assertEquals("a question\n\n[Info: WARNING]", raw, "neither the note's JSON nor either of its texts");
    }

    @Test
    void theLegendAsANoteCarriesItsRulesAsTextAndItsExampleAsJson() throws Exception {
        InfoBlock legend = ConversationContext.legendNote(WHEN);
        assertEquals(ConversationContext.LEGEND_RULES, legend.text());
        assertTrue(ConversationContext.SCHEMA_NOTATION_GUIDANCE.startsWith(legend.text()), "the rules are the legend's own, written once");
        assertFalse(legend.text().contains("\"@type\":\"Person\""), "the example is not in the words");
        assertNull(legend.humanText(), "a person is shown nothing of it");
        var example = ai.redouble.nucleo.harness.schema.NucleoJsonSerializer.readTree(legend.detailsJson());
        assertEquals("Person", example.get("schema").get("@type").asText(), "the schema is a JSON value the model reads as one");
        assertEquals("string", example.get("schema").get("@fields").get("home").get("@fields").get("city").get("@type").asText());
        assertEquals("London", example.get("instance").get("home").get("city").asText(), "and so is the instance of it");
        var sent = ai.redouble.nucleo.harness.schema.NucleoJsonSerializer.readTree(legend.modelJson());
        assertEquals(example, sent.get("details"), "the model is sent the example nested in the note, unescaped");
    }
}
