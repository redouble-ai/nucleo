/*
 * Copyright 2024-present Redouble AI, Inc. Authors
 *
 * Licensed under the Apache-2.0 license (https://www.apache.org/licenses/LICENSE-2.0).
 */

package ai.redouble.nucleo.tools.embedding;

import ai.redouble.nucleo.harness.*;
import ai.redouble.nucleo.harness.llm.*;
import ai.redouble.nucleo.harness.models.*;
import org.junit.jupiter.api.*;

import java.util.*;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Covers {@link EmbedCall}: {@link EmbedCall#forTexts} turns any number of texts into the
 * jobs that embed them, one per provider call and in the order of the texts, each knowing
 * where its first text stood in the list; and each job declares one embeddings binding that
 * reserves the tokens of its own texts and nothing else.
 *
 * @author Andrey Santrosyan
 * @since 0.1.6 (2026-12-01)
 */
class EmbedCallTest {

    private static StandardModelSpec spec(Integer maxInputsPerCall) {
        StandardModelSpec s = new StandardModelSpec();
        s.setId("embed-call-test");
        s.setIdentity("embed-call-test");
        s.setProviderKey("fake-embeddings");
        s.setWireModelId("embed-call-test");
        s.setMaxContextTokens(8000);
        s.setMaxOutputTokens(8000);
        s.setTpm(1_000_000);
        s.setRpm(100);
        s.setMaxInputsPerCall(maxInputsPerCall);
        return s;
    }

    private static List<String> texts(int count) {
        List<String> texts = new ArrayList<>();
        for (int i = 0; i < count; i++) {
            texts.add("chunk " + i + " of the manual");
        }
        return texts;
    }

    @Test
    void anyNumberOfTextsBecomeOneJobPerProviderCallInOrder() {
        List<EmbedCall> calls = EmbedCall.forTexts(Job.workflow("test-user", "embed-call"), texts(7), EmbeddingPurpose.DOCUMENT, spec(3));
        assertEquals(3, calls.size(), "seven texts at three a call are three jobs");
        List<String> seen = new ArrayList<>();
        for (EmbedCall call : calls) {
            assertEquals(seen.size(), call.getInput().firstIndex(), "each job knows where its first text stood in the list");
            assertEquals(EmbeddingPurpose.DOCUMENT, call.getInput().purpose());
            seen.addAll(call.getInput().texts());
        }
        assertEquals(texts(7), seen, "every text in exactly one job, in order");
        assertEquals(List.of(3, 3, 1), List.of(calls.get(0).getInput().texts().size(), calls.get(1).getInput().texts().size(), calls.get(2).getInput().texts().size()));
    }

    @Test
    void anEntryThatDeclaresNoLimitGetsOneJobPerText() {
        List<EmbedCall> calls = EmbedCall.forTexts(Job.workflow("test-user", "embed-call"), texts(3), EmbeddingPurpose.QUERY, spec(null));
        assertEquals(3, calls.size());
        assertEquals(2, calls.get(2).getInput().firstIndex());
    }

    @Test
    void noTextsAreNoJobs() {
        assertTrue(EmbedCall.forTexts(Job.workflow("test-user", "embed-call"), List.of(), EmbeddingPurpose.DOCUMENT, spec(3)).isEmpty());
    }

    @Test
    void eachJobDeclaresOneEmbeddingsBindingForTheTokensOfItsOwnTexts() {
        StandardModelSpec spec = spec(3);
        List<EmbedCall> calls = EmbedCall.forTexts(Job.workflow("test-user", "embed-call"), texts(4), EmbeddingPurpose.DOCUMENT, spec);
        for (EmbedCall call : calls) {
            JobRequirements requirements = call.getRequirements();
            assertEquals(1, requirements.getModelBindings().size(), "one provider call, one binding");
            ModelBinding binding = requirements.getModelBindings().get(0);
            assertTrue(binding.isEmbeddings());
            assertTrue(binding.isPinned(), "cut by an entry, called on that entry");
            assertSame(spec, binding.getPinnedSpec());
            assertTrue(requirements.isReadOnly(), "an embeddings call reads and writes nothing of the deployment's");
            int tokens = 0;
            for (String text : call.getInput().texts()) {
                tokens += spec.tokenCounter().countTokens(text);
            }
            binding.resolve(spec);
            binding.price();
            assertEquals(tokens, binding.getReservedTokens(), "the reservation is the tokens of the job's own texts");
        }
        assertEquals(EmbedCall.DEFAULT_TIMEOUT, calls.get(0).getTimeout());
    }

    @Test
    void aCallWithoutItsRequestIsRefusedWhenTheRequirementsAreCaptured() {
        EmbedCall call = new EmbedCall(Job.workflow("test-user", "embed-call"));
        IllegalStateException refusal = assertThrows(IllegalStateException.class, call::getRequirements);
        assertTrue(refusal.getMessage().contains("request"), refusal.getMessage());
    }

    @Test
    void anEmbedCallCarriesNoToolNameSoNoModelCanCallIt() {
        assertNull(EmbedCall.class.getAnnotation(ai.redouble.nucleo.tools.ToolName.class));
    }

    @Test
    void aRequestCarriesAtLeastOneTextAndItsPurpose() {
        assertThrows(IllegalArgumentException.class, () -> new EmbedRequest(List.of(), EmbeddingPurpose.DOCUMENT, 0));
        assertThrows(IllegalArgumentException.class, () -> new EmbedRequest(List.of("a"), null, 0));
    }
}
