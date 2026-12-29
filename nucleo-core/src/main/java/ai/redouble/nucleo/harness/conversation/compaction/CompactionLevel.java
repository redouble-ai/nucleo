/*
 * Copyright 2024-present Redouble AI, Inc. Authors
 *
 * Licensed under the Apache-2.0 license (https://www.apache.org/licenses/LICENSE-2.0).
 */

package ai.redouble.nucleo.harness.conversation.compaction;

import ai.redouble.nucleo.harness.conversation.*;

/**
 * Defines the aggressiveness of context/message compaction.
 * Higher levels remove more content but preserve less detail.
 *
 * <p>The first three levels are BEST-EFFORT: a summary that fails is not fatal - the
 * original messages are kept and the ladder moves on to the next level. MAXIMUM is not:
 * it is the last line before {@link ai.redouble.nucleo.harness.conversation.ContextOverflowException},
 * so its failures surface loudly instead of degrading.
 *
 * @author Andrey Santrosyan
 * @since 0.1 (2025-09-22)
 */
public enum CompactionLevel {
    /**
     * Light compaction - summarize tool results only. Every tool result of an exchange the
     * level reaches shrinks to a summary inside its own block, unless it is no longer than
     * a summary is counted as; every other message, and every exchange held by a message
     * marked for a later level, is preserved verbatim.
     */
    LIGHT,
    /**
     * Moderate compaction - whole exchanges collapse into summaries. Each exchange the level
     * reaches (an assistant turn and the outgoing turns that answer it) becomes one
     * summary message, with age-weighted detail: the older the exchange, the terser its
     * summary. Messages marked for a later level survive verbatim, with their exchange.
     */
    MODERATE,
    /**
     * Aggressive compaction - keep only essential information. Every message the level
     * reaches before the newest exchange collapses into one comprehensive summary, behind the
     * messages marked for a later level, kept verbatim; the newest exchange stays as it is, because
     * its results are what the model is about to read. May lose nuance but preserves core
     * meaning.
     */
    AGGRESSIVE,
    /**
     * Maximum compaction - AGGRESSIVE, and the newest exchange is summarized on its own too
     * when it may be compacted and carries tool results, so the model continues from a
     * summary of results it never read. The level whose outcome must be a guaranteed fit,
     * so that {@code ContextWindowManager.ensureFits} can promise what its name says. Unlike
     * the best-effort levels below it, a MAXIMUM failure propagates loudly.
     *
     * <p>After it, only what no compaction touches is left as it was: the content of the
     * system part and the tool definitions, a message the application marked
     * {@link CompactFrom#NEVER}, and a newest exchange that carries no tool results.
     */
    MAXIMUM;

    /**
     * Whether this level may shorten a message that carries the given mark: the mark names
     * the first level that may, and every level after it may too. No level reaches
     * {@link CompactFrom#NEVER}.
     */
    public boolean reaches(CompactFrom mark) {
        return switch (mark) {
            case LIGHT -> true;
            case MODERATE -> this != LIGHT;
            case AGGRESSIVE -> this == AGGRESSIVE || this == MAXIMUM;
            case MAXIMUM -> this == MAXIMUM;
            case NEVER -> false;
        };
    }
}
