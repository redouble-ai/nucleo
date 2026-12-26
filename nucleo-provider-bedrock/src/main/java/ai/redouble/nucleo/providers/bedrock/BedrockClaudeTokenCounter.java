/*
 * Copyright 2024-present Redouble AI, Inc. Authors
 *
 * Licensed under the Apache-2.0 license (https://www.apache.org/licenses/LICENSE-2.0).
 */

package ai.redouble.nucleo.providers.bedrock;

import ai.redouble.nucleo.harness.conversation.ContentBlocks.*;
import ai.redouble.nucleo.harness.models.*;
import ai.redouble.nucleo.harness.tokens.*;
import com.knuddels.jtokkit.api.*;

import java.util.*;
import java.util.concurrent.*;

/**
 * The counter for Claude served through Bedrock Converse: {@code cl100k_base} at the density
 * of the model's tokenizer, which its catalog entry may state ({@code token_density}), and
 * Anthropic's image rule, which Bedrock bills the same way. An image whose long
 * side exceeds 1568 pixels is scaled down to it, and the image then costs its pixel count over
 * 750, at most 1600 tokens. An image whose size cannot be read from its header falls back to
 * the generic rule with the ceiling as its floor.
 *
 * @author Andrey Santrosyan
 * @since 0.1 (2026-10-13)
 */
public class BedrockClaudeTokenCounter extends TiktokenCounter {
    /**
     * Claude tokens per cl100k token on the tokenizer Anthropic introduced with Claude Opus 4.7
     * and every later model shares, the same density as on the Anthropic SDK: measured there
     * against billed input tokens, where the typical request is billed 1.36 times what
     * {@code cl100k_base} at 1.10 gives it. It is the density of an entry that states no
     * {@code token_density}; an entry of a model on the earlier tokenizer states its own.
     */
    public static final double CLAUDE_DENSITY = 1.50;
    private static final Map<Double, BedrockClaudeTokenCounter> BY_DENSITY = new ConcurrentHashMap<>();
    public static final int IMAGE_MAX_TOKENS = 1600;
    public static final int IMAGE_PIXELS_PER_TOKEN = 750;
    public static final int LONG_SIDE_LIMIT = 1568;

    /** @param density Claude tokens per cl100k token for the tokenizer of the models this counter serves */
    public BedrockClaudeTokenCounter(double density) {
        super(EncodingType.CL100K_BASE, density, IMAGE_MAX_TOKENS, DEFAULT_PDF_TOKENS_PER_KB);
    }

    /** The counter at the density the entry states, or at {@link #CLAUDE_DENSITY} when it states none. One counter serves every entry of a density. */
    public static BedrockClaudeTokenCounter forSpec(ModelSpec spec) {
        Double stated = spec.getTokenDensity();
        return BY_DENSITY.computeIfAbsent(stated != null ? stated : CLAUDE_DENSITY, BedrockClaudeTokenCounter::new);
    }

    @Override
    public int countImageTokens(ImageBlock image) {
        ImageDimensions size = ImageDimensions.of(image);
        if (size == null) {
            return super.countImageTokens(image);
        }
        return imageTokens(size.width(), size.height());
    }

    /** Anthropic's image price for an image of the given pixel size. */
    public static int imageTokens(int width, int height) {
        double w = width;
        double h = height;
        double longSide = Math.max(w, h);
        if (longSide > LONG_SIDE_LIMIT) {
            double scale = LONG_SIDE_LIMIT / longSide;
            w *= scale;
            h *= scale;
        }
        return (int)Math.min(IMAGE_MAX_TOKENS, Math.ceil(w * h / IMAGE_PIXELS_PER_TOKEN));
    }
}
