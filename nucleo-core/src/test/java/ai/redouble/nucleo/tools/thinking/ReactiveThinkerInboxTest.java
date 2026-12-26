/*
 * Copyright 2024-present Redouble AI, Inc. Authors
 *
 * Licensed under the Apache-2.0 license (https://www.apache.org/licenses/LICENSE-2.0).
 */

package ai.redouble.nucleo.tools.thinking;

import ai.redouble.nucleo.events.*;
import ai.redouble.nucleo.harness.conversation.ContentBlocks.*;
import org.junit.jupiter.api.*;

import java.time.*;
import java.util.*;
import java.util.concurrent.atomic.*;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Pins the turn inbox handshake: a message offered to a turn is either accepted (and
 * the turn processes it) or refused (and the caller starts a new turn) - never
 * silently lost. The close commits atomically against concurrent offers and is
 * permanent, so there is no window in which two turns both believe they own the
 * conversation's inbox. A message is a block, and the inbox hands each one back as
 * the block it was offered as.
 *
 * @author Andrey Santrosyan
 * @since 0.1 (2026-08-25)
 */
public class ReactiveThinkerInboxTest {

    @Test
    void offersDrainInOrderEachAsTheBlockItWasOfferedAs() {
        ReactiveThinker.Inbox inbox = new ReactiveThinker.Inbox();
        InfoBlock note = new InfoBlock("a note for the model", null, "a note for a person", UserNotificationEvent.Severity.INFO, Instant.now());
        assertTrue(inbox.offer(text("first")));
        assertTrue(inbox.offer(note));
        assertTrue(inbox.offer(text("third")));
        assertEquals(text("first"), inbox.pollOrClose());
        assertSame(note, inbox.pollOrClose(), "a note comes out of the inbox as the note it went in as");
        assertEquals(text("third"), inbox.pollOrClose());
    }

    @Test
    void emptyPollCommitsCloseAndOffersAreRefusedForever() {
        ReactiveThinker.Inbox inbox = new ReactiveThinker.Inbox();
        assertNull(inbox.pollOrClose());
        assertFalse(inbox.offer(text("late")));
        assertNull(inbox.pollOrClose());
        assertFalse(inbox.offer(text("later still")));
    }

    @Test
    void explicitCloseIsIdempotentAndRefusesOffers() {
        ReactiveThinker.Inbox inbox = new ReactiveThinker.Inbox();
        assertTrue(inbox.offer(text("queued before close")));
        inbox.close();
        inbox.close();
        assertFalse(inbox.offer(text("after close")));
        // a message accepted before the close is still delivered, then the poll
        // confirms the committed close with null
        assertEquals(text("queued before close"), inbox.pollOrClose());
        assertNull(inbox.pollOrClose());
    }

    @Test
    void drainForInjectionTakesEverythingWithoutClosing() {
        ReactiveThinker.Inbox inbox = new ReactiveThinker.Inbox();
        assertNull(inbox.drainForInjection());
        assertTrue(inbox.offer(text("a")));
        assertTrue(inbox.offer(text("b")));
        List<ContentBlock> drained = inbox.drainForInjection();
        assertEquals(List.of(text("a"), text("b")), drained);
        assertNull(inbox.drainForInjection());
        // the drain must not close the inbox: the exchange is still running
        assertTrue(inbox.offer(text("c")));
        assertEquals(text("c"), inbox.pollOrClose());
    }

    /**
     * The load-bearing race: offers hammering the inbox while the consumer drains to
     * the committed close. The atomic commit guarantees exactly the accepted messages
     * are polled - an accepted-but-unpolled message would have made pollOrClose return
     * it instead of committing the close, and a post-close offer must be refused.
     */
    @Test
    void racedOfferIsAcceptedOrRefusedNeverLost() throws Exception {
        for (int round = 0; round < 500; round++) {
            ReactiveThinker.Inbox inbox = new ReactiveThinker.Inbox();
            AtomicInteger accepted = new AtomicInteger();
            Thread offerer = new Thread(() -> {
                for (int i = 0; i < 20; i++) {
                    if (inbox.offer(text("m" + i))) {
                        accepted.incrementAndGet();
                    }
                    else {
                        return;  // closed: every later offer would be refused too
                    }
                }
            });
            offerer.start();
            int polled = 0;
            while (inbox.pollOrClose() != null) {
                polled++;
            }
            offerer.join();
            assertFalse(inbox.offer(text("straggler")), "the close must be permanent");
            assertEquals(accepted.get(), polled, "every accepted message is polled, every refused one is not");
        }
    }

    private static TextBlock text(String words) {
        return new TextBlock(words);
    }
}
