/*
 * Copyright 2024-present Redouble AI, Inc. Authors
 *
 * Licensed under the Apache-2.0 license (https://www.apache.org/licenses/LICENSE-2.0).
 */

package ai.redouble.nucleo.harness.conversation.compaction;

import ai.redouble.nucleo.harness.conversation.*;

/**
 * Interface for compacting conversation contexts to reduce token count.
 *
 * <p>Compaction rewrites the context's MESSAGE list in place - the returned context is
 * the one passed in. The main objective, declared tools and artifact registry are never
 * touched: compaction is a message-history operation.
 *
 * <p>{@link CompactionLevel#LIGHT}, {@link CompactionLevel#MODERATE} and
 * {@link CompactionLevel#AGGRESSIVE} are best-effort: a summary that fails keeps the
 * original messages, and the caller's ladder moves on. {@link CompactionLevel#MAXIMUM}
 * is not - its failures propagate as LLM-readable exceptions.
 *
 * @author Andrey Santrosyan
 * @since 0.1 (2025-11-15)
 */
public interface ContextCompactor {
    /**
     * Compacts a conversation context to reduce token count.
     *
     * <p>Replaces compactable messages with summaries per the level, preserving
     * semantic meaning and conversation continuity; non-compactable messages
     * ({@link ai.redouble.nucleo.harness.conversation.Message#isCompactable()})
     * survive verbatim.
     *
     * @param context the context to compact, its message list rewritten in place
     * @param level how aggressively to compact
     * @return the same context, its message list compacted
     */
    ConversationContext compact(ConversationContext context, CompactionLevel level);

    /**
     * {@link CompactionLevel#MODERATE} for the oldest exchanges alone: each of the given
     * number of oldest exchanges that have a turn of the model and may be compacted becomes
     * one summary, and every later exchange stays as it is. Best-effort, as MODERATE is.
     *
     * @param context the context to compact, its message list rewritten in place
     * @param count   how many of the oldest such exchanges to summarize; the newest exchange is never one of them
     * @return the same context
     */
    ConversationContext summarizeOldestExchanges(ConversationContext context, int count);

    /**
     * Merges what stands before the model's first turn into one summary: the summaries earlier
     * compactions left there, one per exchange, with any other message there that may be
     * compacted. Messages that may not be compacted keep their place. With fewer than two
     * messages to merge nothing is asked of a model and the context is returned as it is.
     *
     * @param context the context to compact, its message list rewritten in place
     * @return the same context
     */
    ConversationContext mergeOpeningSummaries(ConversationContext context);
}