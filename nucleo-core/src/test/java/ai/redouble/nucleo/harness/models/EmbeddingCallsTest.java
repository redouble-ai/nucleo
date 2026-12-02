/*
 * Copyright 2024-present Redouble AI, Inc. Authors
 *
 * Licensed under the Apache-2.0 license (https://www.apache.org/licenses/LICENSE-2.0).
 */

package ai.redouble.nucleo.harness.models;

import ai.redouble.nucleo.harness.errors.*;
import org.junit.jupiter.api.*;

import java.util.*;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Covers {@link ModelSpec#embeddingCalls}: any number of texts come back as the lists that
 * each fill one call to the embeddings endpoint, every text in exactly one and in order. A
 * call closes at whichever limit it reaches first: the texts one call carries
 * ({@code max_inputs_per_call}, one when the entry declares none), the tokens one call
 * carries ({@code max_tokens_per_call}) and the tokens the endpoint admits per minute
 * ({@code tpm}). A text that alone is more than a call may carry is refused, naming its
 * position.
 *
 * @author Andrey Santrosyan
 * @since 0.1.6 (2026-12-01)
 */
class EmbeddingCallsTest {
    private static final String TEXT = "The pump on line four stopped at noon and restarted by itself an hour later.";

    private static StandardModelSpec spec() {
        StandardModelSpec s = new StandardModelSpec();
        s.setId("calls-test");
        s.setIdentity("calls-test");
        s.setProviderKey("fake-embeddings");
        s.setWireModelId("calls-test");
        s.setMaxContextTokens(100_000);
        s.setMaxOutputTokens(100);
        s.setTpm(1_000_000);
        s.setRpm(100);
        return s;
    }

    private static List<String> texts(int count) {
        List<String> texts = new ArrayList<>();
        for (int i = 0; i < count; i++) {
            texts.add(i + ": " + TEXT);
        }
        return texts;
    }

    private static List<Integer> sizes(List<List<String>> calls) {
        List<Integer> sizes = new ArrayList<>();
        for (List<String> call : calls) {
            sizes.add(call.size());
        }
        return sizes;
    }

    private static List<String> flattened(List<List<String>> calls) {
        List<String> texts = new ArrayList<>();
        for (List<String> call : calls) {
            texts.addAll(call);
        }
        return texts;
    }

    @Test
    void anEntryThatDeclaresNoLimitIsSentOneTextPerCall() {
        List<List<String>> calls = spec().embeddingCalls(texts(3));
        assertEquals(List.of(1, 1, 1), sizes(calls));
        assertEquals(texts(3), flattened(calls), "every text once, in order");
    }

    @Test
    void aCallClosesAtTheTextsOneCallCarries() {
        StandardModelSpec spec = spec();
        spec.setMaxInputsPerCall(3);
        List<List<String>> calls = spec.embeddingCalls(texts(7));
        assertEquals(List.of(3, 3, 1), sizes(calls), "as few calls as the limit allows");
        assertEquals(texts(7), flattened(calls), "every text once, in order");
    }

    @Test
    void aCallClosesAtTheTokensOneCallCarries() {
        StandardModelSpec spec = spec();
        spec.setMaxInputsPerCall(100);
        int perText = spec.tokenCounter().countTokens(texts(1).get(0));
        // room for two texts and most of a third
        spec.setMaxTokensPerCall(perText * 3 - 1);
        List<List<String>> calls = spec.embeddingCalls(texts(5));
        assertEquals(List.of(2, 2, 1), sizes(calls), "a third text would pass the call's token limit");
        assertEquals(texts(5), flattened(calls));
    }

    @Test
    void aCallClosesAtTheTokensTheEndpointAdmitsPerMinute() {
        StandardModelSpec spec = spec();
        spec.setMaxInputsPerCall(100);
        int perText = spec.tokenCounter().countTokens(texts(1).get(0));
        spec.setTpm(perText * 3 - 1);
        List<List<String>> calls = spec.embeddingCalls(texts(5));
        assertEquals(List.of(2, 2, 1), sizes(calls), "a call that reserves more than a minute's allowance is never admitted");
    }

    @Test
    void theSmallerOfTheTwoTokenLimitsCloses() {
        StandardModelSpec spec = spec();
        spec.setMaxInputsPerCall(100);
        int perText = spec.tokenCounter().countTokens(texts(1).get(0));
        spec.setMaxTokensPerCall(perText * 10);
        spec.setTpm(perText * 2);
        assertEquals(List.of(2, 2), sizes(spec.embeddingCalls(texts(4))));
    }

    @Test
    void aTextThatAloneIsMoreThanACallCarriesIsRefusedByItsPosition() {
        StandardModelSpec spec = spec();
        spec.setMaxInputsPerCall(3);
        int perText = spec.tokenCounter().countTokens(texts(1).get(0));
        spec.setMaxContextTokens(perText * 2);
        List<String> texts = texts(3);
        texts.set(1, TEXT + " " + TEXT + " " + TEXT + " " + TEXT);
        CorrectableRuntimeLLMException refusal = assertThrows(CorrectableRuntimeLLMException.class, () -> spec.embeddingCalls(texts));
        assertTrue(refusal.getMessage().startsWith("Text 1 of 3"), "the position of the text: " + refusal.getMessage());
        assertTrue(refusal.getMessage().contains("calls-test"), "and the entry: " + refusal.getMessage());
    }

    @Test
    void noTextsAreNoCalls() {
        assertTrue(spec().embeddingCalls(List.of()).isEmpty());
    }
}
