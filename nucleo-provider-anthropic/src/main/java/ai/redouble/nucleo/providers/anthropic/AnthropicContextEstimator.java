/*
 * Copyright 2024-present Redouble AI, Inc. Authors
 *
 * Licensed under the Apache-2.0 license (https://www.apache.org/licenses/LICENSE-2.0).
 */

package ai.redouble.nucleo.providers.anthropic;

import ai.redouble.nucleo.harness.conversation.ContentBlocks.*;
import ai.redouble.nucleo.harness.models.*;
import ai.redouble.nucleo.harness.tokens.*;

import java.util.*;
import java.util.concurrent.*;

/**
 * How Anthropic counts a conversation before the call. Claude's tokenizer is not public, so
 * text is counted with {@code cl100k_base} at the density of the model's tokenizer
 * ({@link AnthropicTokenCounter}): Anthropic changed tokenizers between generations, so the
 * density is the catalog entry's ({@code token_density}), and an entry that states none is
 * counted at the density of the current one. Tool calls, tool results and tool definitions go
 * to Anthropic as native blocks and are counted as their text form, the name or id with the
 * JSON they carry. An image costs what Anthropic publishes, its pixels over 750 up to 1600
 * tokens, and a PDF 450 per KB.
 *
 * <p>Thinking blocks, redacted or not, are replayed on every assistant turn
 * ({@link AnthropicThinkingBlockEncoder}). Anthropic keeps them all and bills them as input,
 * so a thinking block counts on every turn. A model whose entry declares
 * {@code strips_earlier_thinking} is one where Anthropic drops the thinking of every turn but
 * the newest, and there a thinking block counts on the last assistant turn and nowhere else.
 *
 * @author Andrey Santrosyan
 * @since 0.1 (2026-10-09)
 */
public class AnthropicContextEstimator extends AbstractContextEstimator {
    private static final Map<AnthropicTokenCounter, AnthropicContextEstimator> KEEPING = new ConcurrentHashMap<>();
    private static final Map<AnthropicTokenCounter, AnthropicContextEstimator> STRIPPING = new ConcurrentHashMap<>();
    private final boolean stripsEarlierThinking;

    /**
     * @param counter               the counter at the density of the models this estimator serves
     * @param stripsEarlierThinking whether Anthropic drops the thinking of every turn but the newest on those models
     */
    public AnthropicContextEstimator(AnthropicTokenCounter counter, boolean stripsEarlierThinking) {
        super(new AnthropicContentFormatter(), counter);
        this.stripsEarlierThinking = stripsEarlierThinking;
    }

    /** The estimator for the entry's density and its way with earlier thinking. One estimator serves every entry that shares both. */
    public static AnthropicContextEstimator forSpec(ModelSpec spec) {
        boolean strips = spec.stripsEarlierThinking();
        return (strips ? STRIPPING : KEEPING).computeIfAbsent(AnthropicTokenCounter.forSpec(spec), counter -> new AnthropicContextEstimator(counter, strips));
    }

    @Override
    protected int countBlock(ContentBlock block, TurnPlace place) {
        boolean billed = !stripsEarlierThinking || place == TurnPlace.LAST_ASSISTANT;
        return switch (block) {
            case ThinkingBlock th -> billed ? counter().countTokens(th.text()) : 0;
            case RedactedThinkingBlock rt -> billed ? counter().countTokens(rt.data()) : 0;
            default -> super.countBlock(block, place);
        };
    }
}
