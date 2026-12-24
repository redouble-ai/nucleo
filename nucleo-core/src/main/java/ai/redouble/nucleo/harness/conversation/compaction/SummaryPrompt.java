/*
 * Copyright 2024-present Redouble AI, Inc. Authors
 *
 * Licensed under the Apache-2.0 license (https://www.apache.org/licenses/LICENSE-2.0).
 */

package ai.redouble.nucleo.harness.conversation.compaction;

import java.util.*;

/**
 * What one compaction summary is asked with: the material to summarize, in order, between
 * the text that introduces it and the text that says what to do with it. The material is
 * kept apart from the instruction so that a summary too large for one request can be read
 * in several ({@link LLMContextCompactor#summarize}): every request carries the same
 * instruction, a run of consecutive pieces, and the summary of the pieces read before it.
 * A piece is written out exactly as it is, so the pieces of the requests, put together,
 * are the material.
 *
 * @param opening  the text ahead of the material
 * @param material the pieces to summarize, in order, each ending as the next should begin
 * @param closing  the text after the material
 * @author Andrey Santrosyan
 * @since 0.1.8 (2026-12-23)
 */
record SummaryPrompt(String opening, List<String> material, String closing) {
    /** What every request of a summary read in parts begins with. */
    static final String READ_IN_PARTS = "What is to be summarized below is too long to read at once, so it is read in parts, in order.\n\n";
    /** What introduces the summary of the parts already read. */
    static final String READ_BEFORE = "Summary of the parts read before this one:\n";
    /** What a request says after a part that is not the last. */
    static final String MORE_FOLLOWS = "\n\nMore parts follow this one. Write one summary of everything read so far, the earlier summary and this part together:"
            + " the next part is read with it in place of what it summarizes.";
    /** What a request says after the last part. */
    static final String LAST_PART = "\n\nThis is the last part. Write one summary of everything, the earlier summary and this part together.";

    /** The prompt that asks for the summary in one request. */
    String whole() {
        return opening + String.join("", material) + closing;
    }

    /**
     * The prompt of one request of a summary read in parts.
     *
     * @param readBefore the summary of the pieces before these, or null for the first part
     * @param pieces     the consecutive pieces this request reads
     * @param more       whether pieces remain after these
     */
    String part(String readBefore, List<String> pieces, boolean more) {
        return READ_IN_PARTS + (readBefore != null ? READ_BEFORE + readBefore + "\n\n" : "") + opening + String.join("", pieces) + closing
                + (more ? MORE_FOLLOWS : LAST_PART);
    }
}
