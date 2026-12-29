/*
 * Copyright 2024-present Redouble AI, Inc. Authors
 *
 * Licensed under the Apache-2.0 license (https://www.apache.org/licenses/LICENSE-2.0).
 */

package ai.redouble.nucleo.harness.conversation.compaction;

import ai.redouble.nucleo.harness.conversation.*;

/**
 * Gives up the tools and skills a conversation can do without after a compaction replaced
 * its history with one summary: those the model took from a catalog and can take again.
 * {@link ContextWindowManager#ensureFits} calls it after the {@code AGGRESSIVE} step and
 * after the {@code MAXIMUM} step, before the conversation is measured. The owner of the
 * catalog decides which may go: only it knows which of them the model can get back.
 *
 * @author Andrey Santrosyan
 * @since 0.1.8 (2026-12-29)
 */
@FunctionalInterface
public interface CatalogReleaser {

    /**
     * Releases what can be released from the conversation as the compaction left it, and
     * from wherever else it is held.
     *
     * @param conversation the conversation after the compaction step
     */
    void release(ConversationContext conversation);
}
