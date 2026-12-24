/*
 * Copyright 2024-present Redouble AI, Inc. Authors
 *
 * Licensed under the Apache-2.0 license (https://www.apache.org/licenses/LICENSE-2.0).
 */

package ai.redouble.nucleo.harness.tokens;

import java.util.*;
import java.util.function.*;

/**
 * Cuts a text that is too large for one request into pieces that fit, every piece counted
 * by the tokenizer of the model that will read it: on paragraph boundaries, a paragraph too
 * large on sentence boundaries, a sentence too large on word boundaries, and a word too
 * large into characters. Any text over the limit yields two or more pieces, each within it,
 * and nothing but whitespace at the cut points is lost. The one exception is a single
 * character that the tokenizer counts above the limit: it is returned as it is, since
 * nothing smaller exists.
 *
 * @author Andrey Santrosyan
 * @since 0.1.8 (2026-12-23)
 */
public final class TextSplitter {
    private TextSplitter() {
    }

    /**
     * The text in pieces of at most {@code maxTokens} each, in order.
     *
     * @param text      the text to cut
     * @param maxTokens the most tokens one piece may count
     * @param counter   the tokenizer of the model that reads the pieces
     */
    public static List<String> split(String text, int maxTokens, TokenCounter counter) {
        return packUnits(text.split("\n\n+"), "\n\n", maxTokens, counter, paragraph -> splitBySentences(paragraph, maxTokens, counter));
    }

    /** Splits a paragraph by sentences when it is too large; a sentence too large goes to the word step. */
    private static List<String> splitBySentences(String text, int maxTokens, TokenCounter counter) {
        return packUnits(text.split("(?<=[.!?])\\s+"), " ", maxTokens, counter, sentence -> splitByWords(sentence, maxTokens, counter));
    }

    /** Splits a sentence by words when it is too large; a word too large is cut into characters. */
    private static List<String> splitByWords(String text, int maxTokens, TokenCounter counter) {
        return packUnits(text.split("\\s+"), " ", maxTokens, counter, word -> splitIntoCharacters(word, maxTokens, counter));
    }

    /**
     * Cuts a run with no boundary inside it into pieces that fit, halving by characters until
     * the tokenizer says each half fits: the one step that needs no boundary, so the cascade
     * ends for any text.
     */
    private static List<String> splitIntoCharacters(String run, int maxTokens, TokenCounter counter) {
        if (run.length() <= 1 || counter.countTokens(run) <= maxTokens) {
            return List.of(run);
        }
        int half = run.length() / 2;
        List<String> pieces = new ArrayList<>(splitIntoCharacters(run.substring(0, half), maxTokens, counter));
        pieces.addAll(splitIntoCharacters(run.substring(half), maxTokens, counter));
        return pieces;
    }

    /**
     * Packs units into pieces under the limit, joined by the separator, each unit counted by
     * the tokenizer; a unit over the limit by itself is handed to the finer split.
     */
    private static List<String> packUnits(String[] units, String separator, int maxTokens, TokenCounter counter, Function<String, List<String>> finer) {
        List<String> pieces = new ArrayList<>();
        StringBuilder current = new StringBuilder();
        int currentTokens = 0;
        for (String unit : units) {
            if (unit.isEmpty()) {
                continue;
            }
            int unitTokens = counter.countTokens(unit);
            if (unitTokens > maxTokens) {
                if (!current.isEmpty()) {
                    pieces.add(current.toString().trim());
                    current = new StringBuilder();
                    currentTokens = 0;
                }
                pieces.addAll(finer.apply(unit));
            }
            else if (currentTokens + unitTokens > maxTokens) {
                if (!current.isEmpty()) {
                    pieces.add(current.toString().trim());
                }
                current = new StringBuilder(unit);
                currentTokens = unitTokens;
            }
            else {
                if (!current.isEmpty()) {
                    current.append(separator);
                }
                current.append(unit);
                currentTokens += unitTokens;
            }
        }
        if (!current.isEmpty()) {
            pieces.add(current.toString().trim());
        }
        return pieces;
    }
}
