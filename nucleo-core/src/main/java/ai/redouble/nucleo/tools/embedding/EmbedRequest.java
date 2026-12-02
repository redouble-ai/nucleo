/*
 * Copyright 2024-present Redouble AI, Inc. Authors
 *
 * Licensed under the Apache-2.0 license (https://www.apache.org/licenses/LICENSE-2.0).
 */

package ai.redouble.nucleo.tools.embedding;

import ai.redouble.nucleo.harness.llm.*;

import java.util.*;

/**
 * The texts of one call to the embeddings model: what an {@link EmbedCall} sends.
 *
 * @param texts the texts of the call, at least one and no more than one call to the model carries
 * @param purpose whether the texts are stored corpus items or live search probes
 * @param firstIndex where the first of the texts stood in the list the call was cut from,
 *        zero for a call made on its own
 *
 * @author Andrey Santrosyan
 * @since 0.1.6 (2026-12-01)
 */
public record EmbedRequest(List<String> texts, EmbeddingPurpose purpose, int firstIndex) {

    public EmbedRequest {
        if (texts == null || texts.isEmpty()) {
            throw new IllegalArgumentException("An embed request carries at least one text");
        }
        if (purpose == null) {
            throw new IllegalArgumentException("An embed request states what its texts are embedded for");
        }
        texts = List.copyOf(texts);
    }
}
