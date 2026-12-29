/*
 * Copyright 2024-present Redouble AI, Inc. Authors
 *
 * Licensed under the Apache-2.0 license (https://www.apache.org/licenses/LICENSE-2.0).
 */

package ai.redouble.nucleo.harness.conversation;

/**
 * The mark of a message: the first level of compaction that may shorten it. The values are
 * in the order of the levels, mildest first, so a later value keeps a message longer.
 *
 * <p>Each level shortens in its own way, whatever the mark: {@code LIGHT} a tool result
 * inside its message, {@code MODERATE} an exchange as one summary, {@code AGGRESSIVE} and
 * {@code MAXIMUM} everything they may touch as one summary. The mark says only from which
 * level on a message is theirs to shorten
 * ({@link ai.redouble.nucleo.harness.conversation.compaction.CompactionLevel#reaches}). A
 * call and its result travel together, so an exchange is shortened at the latest mark among
 * its messages ({@link #later}).
 *
 * @author Andrey Santrosyan
 * @since 0.1.8 (2026-12-29)
 */
public enum CompactFrom {
    /** Any level may shorten the message. The mark of a message nobody marked. */
    LIGHT,
    /** {@code LIGHT} leaves the message's tool results as the tools returned them. */
    MODERATE,
    /** {@code LIGHT} and {@code MODERATE} leave the message word for word. */
    AGGRESSIVE,
    /** Only the last level before a refusal summarizes the message. */
    MAXIMUM,
    /** No level shortens the message: it is sent word for word for as long as the conversation lasts. */
    NEVER;

    /** The one of two marks that keeps a message longer. */
    public static CompactFrom later(CompactFrom one, CompactFrom other) {
        return one.compareTo(other) >= 0 ? one : other;
    }
}
