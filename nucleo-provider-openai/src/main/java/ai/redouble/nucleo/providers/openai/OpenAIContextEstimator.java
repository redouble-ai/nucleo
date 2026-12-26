/*
 * Copyright 2024-present Redouble AI, Inc. Authors
 *
 * Licensed under the Apache-2.0 license (https://www.apache.org/licenses/LICENSE-2.0).
 */

package ai.redouble.nucleo.providers.openai;

import ai.redouble.nucleo.harness.conversation.ContentBlocks.*;
import ai.redouble.nucleo.harness.tokens.*;
import com.knuddels.jtokkit.api.*;

/**
 * How an endpoint speaking OpenAI's APIs counts a conversation before the call. OpenAI's
 * current chat models tokenize with {@code o200k_base}, which JTokkit ships, so OpenAI's own
 * endpoints count exactly; an OpenAI-compatible endpoint serves models of other families,
 * whose tokenizers are not known here, and counts with the provider-neutral encoding. Tool
 * calls and tool results go as native JSON and are counted as their text form. A tool
 * definition goes as native JSON too; OpenAI's own endpoints bill it below its text form and
 * it is counted at that share ({@link #TOOL_DEFINITION_BILLED_SHARE}), a compatible endpoint
 * counts it as its text form. An image costs what OpenAI publishes, 85 tokens plus 170 per 512-pixel tile after
 * scaling ({@link OpenAITokenCounter}).
 *
 * <p>A thinking block is never sent, so it costs nothing. A reasoning item the Responses API
 * returned ({@link RedactedThinkingBlock}) is replayed on later turns. Its content is encrypted,
 * so no encoding says what it costs: it is counted by its length, at the characters OpenAI
 * bills as one token ({@link #REASONING_ITEM_CHARS_PER_TOKEN}).
 *
 * @author Andrey Santrosyan
 * @since 0.1 (2026-10-09)
 */
public class OpenAIContextEstimator extends AbstractContextEstimator {
    /** The counter for OpenAI's own chat models: exact {@code o200k_base} text and OpenAI's image rule. */
    public static final OpenAITokenCounter O200K_COUNTER = new OpenAITokenCounter();

    /**
     * The characters of a replayed reasoning item, as the JSON it is sent in, that OpenAI bills
     * as one input token. The item's content is base64 of ciphertext, which an encoding counts
     * at about one token per 1.3 characters, while OpenAI bills the reasoning it stands for.
     * Measured against billed input on recorded requests of two reasoning models, 147 and 183
     * requests that carry such items, with the rest of each request counted exactly: 28.48 and
     * 28.67 characters per billed token. The lower of the two is not taken: an estimate leans
     * under what is billed, and the higher divisor gives the lower count.
     */
    public static final double REASONING_ITEM_CHARS_PER_TOKEN = 28.67;

    /**
     * What OpenAI bills for a tool definition, over the tokens of its JSON text form. OpenAI
     * does not show a model the JSON: it rewrites the definitions into a shorter form of its
     * own. Measured against billed input on recorded requests of three models that carry tools
     * and no reasoning item, with the rest of each request counted exactly: 0.77, 0.78 and
     * 0.90. The least is taken, so that the count leans under what is billed.
     */
    public static final double TOOL_DEFINITION_BILLED_SHARE = 0.77;
    /** For OpenAI's own endpoints, direct or on Azure. */
    public static final OpenAIContextEstimator OPENAI = new OpenAIContextEstimator(O200K_COUNTER, TOOL_DEFINITION_BILLED_SHARE);
    /** For an OpenAI-compatible endpoint serving models of unknown tokenization, where a tool definition counts as its text form. */
    public static final OpenAIContextEstimator COMPATIBLE = new OpenAIContextEstimator(TiktokenCounter.DEFAULT, 1.0);
    private final double toolDefinitionShare;

    /**
     * @param counter             the counter of the models this estimator serves
     * @param toolDefinitionShare what the endpoint bills for a tool definition, over the tokens of its text form
     */
    public OpenAIContextEstimator(TokenCounter counter, double toolDefinitionShare) {
        super(new OpenAIContentFormatter(), counter);
        this.toolDefinitionShare = toolDefinitionShare;
    }

    @Override
    protected int countToolDefinition(ToolDefinitionBlock definition) {
        return (int) (super.countToolDefinition(definition) * toolDefinitionShare);
    }

    @Override
    protected int countBlock(ContentBlock block, TurnPlace place) {
        return switch (block) {
            case RedactedThinkingBlock rt -> (int) (rt.data().length() / REASONING_ITEM_CHARS_PER_TOKEN);
            default -> super.countBlock(block, place);
        };
    }
}
