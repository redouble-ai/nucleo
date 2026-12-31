/*
 * Copyright 2024-present Redouble AI, Inc. Authors
 *
 * Licensed under the Apache-2.0 license (https://www.apache.org/licenses/LICENSE-2.0).
 */

package ai.redouble.nucleo.harness.conversation.compaction;

import ai.redouble.nucleo.harness.conversation.*;
import java.util.*;

/**
 * Interface for compacting conversation contexts to reduce token count.
 *
 * <p>Compaction rewrites the context's MESSAGE list in place - the returned context is
 * the one passed in. The main objective, declared tools and artifact registry are never
 * touched: compaction is a message-history operation.
 *
 * <p>{@link CompactionLevel#LIGHT}, {@link CompactionLevel#MODERATE} and
 * {@link CompactionLevel#AGGRESSIVE} are best-effort: a summary that fails keeps the
 * original messages, and the caller's compaction goes on. {@link CompactionLevel#MAXIMUM}
 * is not - its failures propagate as LLM-readable exceptions.
 *
 * @author Andrey Santrosyan
 * @since 0.1 (2025-11-15)
 */
public interface ContextCompactor {
    /**
     * Compacts a conversation context to reduce token count.
     *
     * <p>Replaces the messages the level reaches with summaries, preserving semantic meaning
     * and conversation continuity; a message whose mark the level does not reach
     * ({@link ai.redouble.nucleo.harness.conversation.Message#getCompactFrom()},
     * {@link CompactionLevel#reaches}) survives verbatim.
     *
     * @param context the context to compact, its message list rewritten in place
     * @param level how aggressively to compact
     * @return the same context, its message list compacted
     */
    ConversationContext compact(ConversationContext context, CompactionLevel level);

    /**
     * {@link CompactionLevel#MODERATE} for the given exchanges alone: each of them that has a
     * turn of the model and may be compacted becomes one summary, and every other exchange
     * stays as it is. Best-effort, as MODERATE is.
     *
     * @param context   the context to compact, its message list rewritten in place
     * @param exchanges the place in the message list of the model's turn that opens each exchange to summarize; the newest exchange is never summarized
     * @return the same context
     */
    ConversationContext summarizeExchanges(ConversationContext context, List<Integer> exchanges);
}