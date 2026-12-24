/*
 * Copyright 2024-present Redouble AI, Inc. Authors
 *
 * Licensed under the Apache-2.0 license (https://www.apache.org/licenses/LICENSE-2.0).
 */

package ai.redouble.nucleo.harness.llm.encode;

import ai.redouble.nucleo.harness.conversation.ContentBlocks.*;
import ai.redouble.nucleo.harness.tokens.*;

/**
 * Default {@link ReplyFormatBlock} encoder: the definition of a reply format first asked for
 * after the conversation's first call, as text of the turn that asks for it. The definition
 * of a format asked for at the first call is system content and reaches no encoder.
 *
 * @author Andrey Santrosyan
 * @since 0.1.8 (2026-12-23)
 */
public class ReplyFormatBlockEncoder<B> extends BlockEncoder<B> {
    @Override
    public B encode(ContentBlock block) {
        return textWrapper.wrap(ModelText.render(block));
    }
}
