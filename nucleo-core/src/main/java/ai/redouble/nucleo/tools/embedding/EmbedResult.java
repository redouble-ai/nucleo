/*
 * Copyright 2024-present Redouble AI, Inc. Authors
 *
 * Licensed under the Apache-2.0 license (https://www.apache.org/licenses/LICENSE-2.0).
 */

package ai.redouble.nucleo.tools.embedding;

import java.util.*;

/**
 * What an {@link EmbedCall} returns: one vector per text of its request, in the order of
 * the texts.
 *
 * @param vectors the vectors, canonical-dimension and L2-normalized
 * @param firstIndex the request's own, so that vector {@code i} here belongs to text
 *        {@code firstIndex + i} of the list the call was cut from
 * @param modelId the catalog id of the embeddings model that produced the vectors
 *
 * @author Andrey Santrosyan
 * @since 0.1.6 (2026-12-01)
 */
public record EmbedResult(List<float[]> vectors, int firstIndex, String modelId) {
}
