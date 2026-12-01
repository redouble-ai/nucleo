/*
 * Copyright 2024-present Redouble AI, Inc. Authors
 *
 * Licensed under the Apache-2.0 license (https://www.apache.org/licenses/LICENSE-2.0).
 */

package ai.redouble.nucleo.harness.llm.encode;

import ai.redouble.nucleo.harness.conversation.ContentBlocks.*;
import ai.redouble.nucleo.harness.errors.*;

/**
 * {@link InfoBlock} encoder: an invariant guard. An InfoBlock must be lowered to the text of
 * its JSON by ContentProcessor before reaching a client, so that every provider is sent text;
 * one arriving here is a programming error, surfaced loudly rather than silently dropped.
 * Uncorrectable - the model cannot fix an upstream lowering bug.
 *
 * @author Andrey Santrosyan
 * @since 0.1.6 (2026-12-01)
 */
public class InfoBlockEncoder<B> extends BlockEncoder<B> {
    @Override
    public B encode(ContentBlock block) {
        throw new UncorrectableRuntimeLLMException("InfoBlock must be processed by ContentProcessor before reaching the client: "
                + ((InfoBlock) block).severity());
    }
}
