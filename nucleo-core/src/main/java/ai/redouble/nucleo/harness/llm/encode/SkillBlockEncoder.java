/*
 * Copyright 2024-present Redouble AI, Inc. Authors
 *
 * Licensed under the Apache-2.0 license (https://www.apache.org/licenses/LICENSE-2.0).
 */

package ai.redouble.nucleo.harness.llm.encode;

import ai.redouble.nucleo.harness.conversation.ContentBlocks.*;
import ai.redouble.nucleo.prompt.skill.*;

/**
 * Default {@link SkillBlock} encoder: the skill's body rendering, wrapped as a provider text block.
 * A skill admitted before the conversation's first call is the system prefix's; this encodes
 * one admitted later, which its turn carries.
 *
 * @author Andrey Santrosyan
 * @since 0.1 (2026-06-18)
 */
public class SkillBlockEncoder<B> extends BlockEncoder<B> {
    @Override
    public B encode(ContentBlock block) {
        return textWrapper.wrap(Skill.renderBody(((SkillBlock) block).skill()));
    }
}
