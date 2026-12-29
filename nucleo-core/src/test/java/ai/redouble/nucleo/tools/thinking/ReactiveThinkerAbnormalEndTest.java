/*
 * Copyright 2024-present Redouble AI, Inc. Authors
 *
 * Licensed under the Apache-2.0 license (https://www.apache.org/licenses/LICENSE-2.0).
 */

package ai.redouble.nucleo.tools.thinking;

import ai.redouble.nucleo.events.*;
import ai.redouble.nucleo.harness.*;
import ai.redouble.nucleo.harness.conversation.*;
import ai.redouble.nucleo.harness.conversation.ContentBlocks.*;
import ai.redouble.nucleo.harness.errors.*;
import ai.redouble.nucleo.harness.models.*;
import ai.redouble.nucleo.tools.*;
import org.junit.jupiter.api.*;

import java.time.*;
import java.util.*;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Pins the abnormal-end discipline: the conversation rolls back to the LAST user
 * utterance - the failed exchange's partial turns (possibly an unpaired tool_use,
 * which a provider rejects wholesale on the next call) must survive neither in the
 * live context nor in the store - and the exchange's outcome is recorded as a
 * marker: the LLM-readable message when the failure carries one, the generic
 * fallback otherwise, so a resumed model never sees a user message hanging
 * unanswered without explanation. The marker is a note on the user side, added to
 * the turn of the utterance that went unanswered, where the next utterance joins
 * it; the thinker never writes an assistant turn the model did not give. The note is
 * an {@code InfoBlock}: it keeps what a person is shown of the end beside what the
 * model reads, and is never a text block, which a replay takes for the person's words.
 *
 * @author Andrey Santrosyan
 * @since 0.1 (2026-08-25)
 */
public class ReactiveThinkerAbnormalEndTest {

    @Test
    void rollsBackToTheUtteranceAndAddsTheMarkerToItsTurn() {
        ProbeReactive thinker = new ProbeReactive(root());
        ConversationContext conversation = TestModels.conversation(TestModels.small());
        thinker.appendUserMessage(conversation, new TextBlock("first question"));
        conversation.getMessages().add(reply("first answer"));
        thinker.appendUserMessage(conversation, new TextBlock("second question"));
        conversation.getMessages().add(reply("partial tool_use turn"));
        conversation.getMessages().add(debris("half-written results"));
        Instant before = Instant.now();
        thinker.saveAbnormalEnd(conversation, "MARKER-TEXT", UserNotificationEvent.Severity.ERROR, "HUMAN-TEXT");
        List<Message> messages = conversation.getMessages();
        assertEquals(3, messages.size(), "everything after the second question is gone, and no message took its place");
        OutgoingMessage<?> unanswered = (OutgoingMessage<?>) messages.get(2);
        assertEquals("user", unanswered.getRole(), "the marker is a note on the user side, never an assistant turn the model did not give");
        assertEquals(List.of("second question", "note:MARKER-TEXT"), written(unanswered),
                "the marker follows the utterance it is about, in that utterance's turn, and is a note, never a text block a replay takes for the person's words");
        InfoBlock note = (InfoBlock) unanswered.getContentBlocks().get(1);
        assertEquals("HUMAN-TEXT", note.humanText(), "what a person is shown of the end is kept beside what the model reads");
        assertEquals(UserNotificationEvent.Severity.ERROR, note.severity());
        assertNull(note.detailsJson());
        assertFalse(note.timestamp().isBefore(before), "the note is stamped when it is added");
        assertFalse(note.timestamp().isAfter(Instant.now()));
    }

    @Test
    void aCancelledEndLeavesANoteWithNothingForAPerson() {
        ProbeReactive thinker = new ProbeReactive(root());
        ConversationContext conversation = TestModels.conversation(TestModels.small());
        thinker.appendUserMessage(conversation, new TextBlock("the question"));
        thinker.saveAbnormalEnd(conversation, "MARKER-TEXT", UserNotificationEvent.Severity.WARNING, null);
        InfoBlock note = (InfoBlock) ((OutgoingMessage<?>) conversation.getMessages().getFirst()).getContentBlocks().get(1);
        assertNull(note.humanText(), "nothing is published to a person for a cancellation, so nothing is stored for one");
        assertEquals(UserNotificationEvent.Severity.WARNING, note.severity());
        assertEquals("MARKER-TEXT", note.text());
    }

    /** The blocks of a turn in order: a person's text as it is, and a note as "note:" and what the model reads of it. */
    private static List<String> written(OutgoingMessage<?> turn) {
        return turn.getContentBlocks().stream().map(block -> switch (block) {
            case TextBlock text -> text.text();
            case InfoBlock info -> "note:" + info.text();
            default -> block.getClass().getSimpleName();
        }).toList();
    }

    @Test
    void theNextUtteranceJoinsTheTurnOfTheUnansweredOne() {
        ProbeReactive thinker = new ProbeReactive(root());
        ConversationContext conversation = TestModels.conversation(TestModels.small());
        thinker.appendUserMessage(conversation, new TextBlock("the question"));
        conversation.getMessages().add(reply("partial tool_use turn"));
        thinker.saveAbnormalEnd(conversation, "MARKER-TEXT", UserNotificationEvent.Severity.ERROR, "HUMAN-TEXT");
        thinker.appendUserMessage(conversation, new TextBlock("the next question"));
        List<Message> messages = conversation.getMessages();
        assertEquals(1, messages.size(), "one user turn: what went unanswered, why, and what is asked now");
        OutgoingMessage<?> turn = (OutgoingMessage<?>) messages.getFirst();
        assertEquals(List.of("the question", "note:MARKER-TEXT", "the next question"), written(turn),
                "the two questions are text blocks and the note between them is not");
        assertEquals(CompactFrom.MAXIMUM, turn.getCompactFrom(), "a turn carrying a person's words stays verbatim until the last level of compaction");
    }

    @Test
    void injectedUtteranceAdvancesTheRollbackAnchor() {
        ProbeReactive thinker = new ProbeReactive(root());
        ConversationContext conversation = TestModels.conversation(TestModels.small());
        thinker.appendUserMessage(conversation, new TextBlock("trigger"));
        // an injection lands at an iteration boundary, after the model's turn: it opens a user turn of its own
        conversation.getMessages().add(reply("iteration one"));
        thinker.appendUserMessage(conversation, new TextBlock("steering injection"));
        conversation.getMessages().add(reply("iteration two"));
        thinker.saveAbnormalEnd(conversation, "MARKER-TEXT", UserNotificationEvent.Severity.ERROR, "HUMAN-TEXT");
        List<Message> messages = conversation.getMessages();
        assertEquals(3, messages.size(), "only the debris after the injected utterance goes");
        assertEquals(List.of("steering injection", "note:MARKER-TEXT"),
                written((OutgoingMessage<?>) messages.getLast()),
                "the injected utterance is the anchor - it survives, and the marker joins its turn");
    }

    @Test
    void aNoteThatStartsAnExchangeIsTheRollbackAnchorAndStaysANote() {
        ProbeReactive thinker = new ProbeReactive(root());
        ConversationContext conversation = TestModels.conversation(TestModels.small());
        thinker.appendUserMessage(conversation, new TextBlock("the question"));
        conversation.getMessages().add(reply("the answer"));
        InfoBlock note = new InfoBlock("PAGE-NOTE", null, "The page found a broken link", UserNotificationEvent.Severity.WARNING, Instant.now());
        thinker.appendUserMessage(conversation, note);
        conversation.getMessages().add(reply("partial tool_use turn"));
        thinker.saveAbnormalEnd(conversation, "MARKER-TEXT", UserNotificationEvent.Severity.ERROR, "HUMAN-TEXT");
        List<Message> messages = conversation.getMessages();
        assertEquals(3, messages.size(), "the conversation rolls back to the note, the message that started the failed exchange");
        OutgoingMessage<?> anchored = (OutgoingMessage<?>) messages.getLast();
        assertEquals(List.of("note:PAGE-NOTE", "note:MARKER-TEXT"), written(anchored), "the note stays a note, never a person's text");
        assertEquals(CompactFrom.MAXIMUM, anchored.getCompactFrom(), "a turn started by a note stays verbatim until the last level of compaction, as a person's words do");
    }

    @Test
    void aBlockOnlyTheConversationWritesIsRefusedAsAMessage() {
        ProbeReactive thinker = new ProbeReactive(root());
        assertThrows(IllegalArgumentException.class, () -> thinker.addMessage(new ToolResultBlock("call-1", "{}", false, false)));
        assertThrows(IllegalArgumentException.class, () -> thinker.addMessage(new ThinkingBlock("thought", "signature")));
        assertTrue(thinker.addMessage(new ImageBlock("aGk=", "image/png", "a picture")), "an open turn accepts a message of any block from outside the conversation");
        assertFalse(thinker.addMessage(new TextBlock("   ")), "a blank text block is refused as blank words are");
    }

    @Test
    void markerCarriesTheLlmReadableMessageWhenThereIsOne() {
        String marker = ReactiveThinker.markerFor(new RuntimeException(new CorrectableRuntimeLLMException("the index is rebuilding")), "FALLBACK");
        assertTrue(marker.contains("the index is rebuilding"), "the LLM-readable cause reaches the conversation: " + marker);
        assertEquals("FALLBACK", ReactiveThinker.markerFor(new RuntimeException("internal detail"), "FALLBACK"),
                "a raw exception leaves only the generic marker - internals stay out of model context");
    }

    @Test
    void cancellationIsLlmReadable() {
        String marker = ReactiveThinker.markerFor(new JobContext.CancellationException("user pressed stop"), "FALLBACK");
        assertTrue(marker.contains("cancelled"), "on resume the model knows the attempt was cut short: " + marker);
        assertTrue(marker.contains("user pressed stop"));
    }

    private static Identifiable root() {
        return Job.workflow("abnormal-end-test-user", "abnormal-end-test");
    }

    /** A reply of the model, stored the way the client stores one. */
    private static IncomingMessage<String> reply(String text) {
        IncomingMessage<String> message = new IncomingMessage<>(StringResponseHandler.instance);
        message.overwriteRawContent(text);
        return message;
    }

    private static OutgoingMessage<String> debris(String text) {
        OutgoingMessage<String> message = new OutgoingMessage<>(StringResponseHandler.instance);
        message.setRole("user");
        message.addText(text);
        return message;
    }

    private static final class ProbeReactive extends ReactiveThinker<ChatAnswer> {
        ProbeReactive(Identifiable parent) {
            super(parent, new ThinkerDeclaration(Grade.SMALL, OutputSize.COMPACT), ChatAnswer.class);
        }

        @Override
        protected List<Class<? extends Tool>> declareDefaultTools() {
            return List.of();
        }

        @Override
        protected void initializeConversation(ConversationContext conversation, JobContext<VoidThinkerOutput> context) {
            // Not used - the abnormal-end discipline is exercised directly.
        }
    }
}
