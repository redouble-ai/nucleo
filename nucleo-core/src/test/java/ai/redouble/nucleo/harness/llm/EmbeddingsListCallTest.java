/*
 * Copyright 2024-present Redouble AI, Inc. Authors
 *
 * Licensed under the Apache-2.0 license (https://www.apache.org/licenses/LICENSE-2.0).
 */

package ai.redouble.nucleo.harness.llm;

import ai.redouble.nucleo.harness.admission.*;
import ai.redouble.nucleo.harness.errors.*;
import ai.redouble.nucleo.harness.models.*;
import org.junit.jupiter.api.*;

import java.io.*;
import java.util.*;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Covers a call that carries several texts: {@link EmbeddingsClient#embed(List, EmbeddingPurpose)}
 * sends its list as one provider call and answers one vector per text in the order of the
 * texts, with what the provider billed for the call as a whole; a list longer than the
 * entry's {@code max_inputs_per_call} is refused before anything is sent, and an entry that
 * declares none takes one text per call. A client that sends one text per request serves
 * such an entry without overriding anything.
 *
 * @author Andrey Santrosyan
 * @since 0.1.6 (2026-12-01)
 */
class EmbeddingsListCallTest {

    /** A provider that takes several texts in one request: text {@code i} of a request comes back as the vector {@code [i + 1, 0]}. */
    static class ListClient extends AbstractEmbeddingsClient {
        final List<List<String>> requests = new ArrayList<>();

        @Override
        protected RawEmbedding doCalculateEmbedding(String input, EmbeddingPurpose purpose) {
            RawEmbeddings raw = doCalculateEmbeddings(List.of(input), purpose);
            return new RawEmbedding(raw.vectors().get(0), raw.inputTokens(), raw.headers());
        }

        @Override
        protected RawEmbeddings doCalculateEmbeddings(List<String> inputs, EmbeddingPurpose purpose) {
            requests.add(inputs);
            List<float[]> vectors = new ArrayList<>();
            for (int i = 0; i < inputs.size(); i++) {
                vectors.add(new float[]{i + 1, 0f});
            }
            return new RawEmbeddings(vectors, 10 * inputs.size(), Map.of("x-served-by", "a"));
        }

        @Override
        protected boolean is429Error(Exception e) {return false;}

        @Override
        protected RateLimitInfo extractRateLimitInfo(Exception e) {return null;}
    }

    /** A provider that takes one text per request and implements nothing more than that. */
    static class OneTextClient extends AbstractEmbeddingsClient {
        int requests;

        @Override
        protected RawEmbedding doCalculateEmbedding(String input, EmbeddingPurpose purpose) {
            requests++;
            return new RawEmbedding(new float[]{3f, 4f}, 7);
        }

        @Override
        protected boolean is429Error(Exception e) {return false;}

        @Override
        protected RateLimitInfo extractRateLimitInfo(Exception e) {return null;}
    }

    private static StandardModelSpec spec(Integer maxInputsPerCall) {
        StandardModelSpec s = new StandardModelSpec();
        s.setId("list-test-" + maxInputsPerCall);
        s.setIdentity("list-test");
        s.setProviderKey("fake-embeddings");
        s.setWireModelId("list-test");
        s.setMaxContextTokens(1000);
        s.setMaxOutputTokens(100);
        s.setTpm(1000);
        s.setRpm(100);
        s.setEmbeddingDimensions(2);
        s.setMaxInputsPerCall(maxInputsPerCall);
        return s;
    }

    @Test
    void aListIsOneProviderCallAnsweredWithOneVectorPerTextInOrder() throws IOException, InterruptedException {
        ListClient client = new ListClient();
        client.setModel(spec(3));
        EmbeddingsResponse response = client.embed(List.of("a", "b", "c"), EmbeddingPurpose.DOCUMENT);
        assertEquals(List.of(List.of("a", "b", "c")), client.requests, "the three texts went out in one request");
        assertEquals(3, response.getVectors().size(), "one vector per text");
        for (int i = 0; i < 3; i++) {
            assertArrayEquals(new float[]{1f, 0f}, response.getVectors().get(i), 1e-6f, "vector " + i + " is normalized like any other");
        }
        assertEquals(30, response.getUsage().inputTokens(), "what the provider billed for the call as a whole");
        assertEquals(Map.of("x-served-by", "a"), response.getProviderHeaders());
        assertTrue(response.isSuccessful());
        assertEquals(EmbeddingPurpose.DOCUMENT, response.getPurpose());
    }

    @Test
    void theVectorsAloneComeFromTheSameCall() throws IOException, InterruptedException {
        ListClient client = new ListClient();
        client.setModel(spec(3));
        List<float[]> vectors = client.calculateEmbeddings(List.of("a", "b"), EmbeddingPurpose.QUERY);
        assertEquals(2, vectors.size());
        assertEquals(1, client.requests.size(), "one request");
    }

    @Test
    void aListLongerThanTheEntryAllowsIsRefusedBeforeAnythingIsSent() {
        ListClient client = new ListClient();
        client.setModel(spec(3));
        UncorrectableRuntimeLLMException refusal = assertThrows(UncorrectableRuntimeLLMException.class,
                () -> client.embed(List.of("a", "b", "c", "d"), EmbeddingPurpose.DOCUMENT));
        assertTrue(refusal.getMessage().contains("at most 3 texts") && refusal.getMessage().contains("was given 4"),
                "the refusal names the limit and what it was given: " + refusal.getMessage());
        assertTrue(refusal.getMessage().contains("embeddingCalls"), "and what cuts a list: " + refusal.getMessage());
        assertTrue(client.requests.isEmpty(), "nothing was sent");
    }

    @Test
    void anEmptyListIsRefused() {
        ListClient client = new ListClient();
        client.setModel(spec(3));
        assertThrows(UncorrectableRuntimeLLMException.class, () -> client.embed(List.of(), EmbeddingPurpose.DOCUMENT));
        assertTrue(client.requests.isEmpty(), "nothing was sent");
    }

    @Test
    void anEntryThatDeclaresNoLimitTakesOneTextPerCall() throws IOException, InterruptedException {
        ListClient client = new ListClient();
        client.setModel(spec(null));
        UncorrectableRuntimeLLMException refusal = assertThrows(UncorrectableRuntimeLLMException.class,
                () -> client.embed(List.of("a", "b"), EmbeddingPurpose.DOCUMENT));
        assertTrue(refusal.getMessage().contains("at most 1 text "), "one text per call: " + refusal.getMessage());
        assertTrue(client.requests.isEmpty(), "nothing was sent");
        assertEquals(1, client.embed(List.of("a"), EmbeddingPurpose.DOCUMENT).getVectors().size(), "a list of one is a call of one");
    }

    @Test
    void aClientThatSendsOneTextPerRequestServesAListOfOneThroughItsOwnMethod() throws IOException, InterruptedException {
        OneTextClient client = new OneTextClient();
        client.setModel(spec(null));
        EmbeddingsResponse response = client.embed(List.of("a"), EmbeddingPurpose.DOCUMENT);
        assertEquals(1, client.requests);
        assertArrayEquals(new float[]{0.6f, 0.8f}, response.getVector(), 1e-6f);
        assertEquals(7, response.getUsage().inputTokens());
    }

    @Test
    void aClientThatSendsOneTextPerRequestRefusesSeveralEvenWhenTheEntryAllowsThem() {
        OneTextClient client = new OneTextClient();
        client.setModel(spec(3));
        UnsupportedOperationException refusal = assertThrows(UnsupportedOperationException.class,
                () -> client.embed(List.of("a", "b"), EmbeddingPurpose.DOCUMENT));
        assertTrue(refusal.getMessage().contains("one text per call"), refusal.getMessage());
        assertEquals(0, client.requests, "nothing was sent");
    }

    @Test
    void oneTextIsACallOfOneText() throws IOException, InterruptedException {
        ListClient client = new ListClient();
        client.setModel(spec(3));
        EmbeddingsResponse response = client.embed("a", EmbeddingPurpose.DOCUMENT);
        assertEquals(List.of(List.of("a")), client.requests);
        assertArrayEquals(new float[]{1f, 0f}, response.getVector(), 1e-6f);
        assertEquals(1, response.getVectors().size());
    }

    @Test
    void theSingleVectorOfACallThatCarriedSeveralTextsIsRefused() throws IOException, InterruptedException {
        ListClient client = new ListClient();
        client.setModel(spec(3));
        EmbeddingsResponse response = client.embed(List.of("a", "b"), EmbeddingPurpose.DOCUMENT);
        IllegalStateException refusal = assertThrows(IllegalStateException.class, response::getVector);
        assertTrue(refusal.getMessage().contains("getVectors"), refusal.getMessage());
    }

    @Test
    void aProviderThatAnswersFewerVectorsThanTextsFailsTheCall() {
        ListClient client = new ListClient() {
            @Override
            protected RawEmbeddings doCalculateEmbeddings(List<String> inputs, EmbeddingPurpose purpose) {
                return new RawEmbeddings(List.of(new float[]{1f, 0f}), 10, null);
            }
        };
        client.setModel(spec(3));
        IOException failure = assertThrows(IOException.class, () -> client.embed(List.of("a", "b"), EmbeddingPurpose.DOCUMENT));
        assertTrue(failure.getMessage().contains("1 vectors for 2 texts"), failure.getMessage());
    }

    @Test
    void aClientThatEmbedsNoListsRefusesOne() {
        FakeEmbeddingsClient client = new FakeEmbeddingsClient();
        client.setModel(spec(3));
        assertThrows(UnsupportedOperationException.class, () -> client.embed(List.of("a", "b"), EmbeddingPurpose.DOCUMENT));
    }
}
