/*
 * Copyright 2024-present Redouble AI, Inc. Authors
 *
 * Licensed under the Apache-2.0 license (https://www.apache.org/licenses/LICENSE-2.0).
 */

package ai.redouble.nucleo.providers.openai;

import ai.redouble.nucleo.*;
import ai.redouble.nucleo.harness.admission.*;
import ai.redouble.nucleo.harness.llm.*;
import ai.redouble.nucleo.harness.models.*;
import com.sun.net.httpserver.*;
import org.junit.jupiter.api.*;

import java.io.*;
import java.net.*;
import java.nio.charset.*;
import java.util.*;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Pins {@link OpenAICompatibleEmbeddingsClient}'s response parsing without a transport, mirroring
 * the Bedrock artifact's {@code BedrockCohereEmbeddingsClientTest}: the vector rides {@code data[0].embedding},
 * and anything else fails loud rather than producing a wrong-width vector. Also what a call
 * against a local endpoint carries of the endpoint's response headers: all of them verbatim,
 * and the stated rate limits when the endpoint states any.
 *
 * @author Andrey Santrosyan
 * @since 0.1 (2026-08-30)
 */
public class OpenAICompatibleEmbeddingsClientTest {

    @Test
    void parsesTheEmbeddingsResponseShape() throws IOException {
        List<float[]> v = OpenAICompatibleEmbeddingsClient.parseEmbeddings(
                "{\"object\":\"list\",\"data\":[{\"object\":\"embedding\",\"index\":0,"
                        + "\"embedding\":[0.25,-0.5,1.0]}],\"model\":\"text-embedding-3-small\"}");
        assertEquals(1, v.size());
        assertArrayEquals(new float[]{0.25f, -0.5f, 1.0f}, v.get(0));
    }

    @Test
    void eachVectorLandsAtTheIndexItsItemStates() throws IOException {
        List<float[]> v = OpenAICompatibleEmbeddingsClient.parseEmbeddings(
                "{\"data\":[{\"index\":1,\"embedding\":[0.0,1.0]},{\"index\":0,\"embedding\":[1.0,0.0]}]}");
        assertArrayEquals(new float[]{1.0f, 0.0f}, v.get(0), "the item that states index 0 is the first text's");
        assertArrayEquals(new float[]{0.0f, 1.0f}, v.get(1));
        List<float[]> unindexed = OpenAICompatibleEmbeddingsClient.parseEmbeddings(
                "{\"data\":[{\"embedding\":[1.0,0.0]},{\"embedding\":[0.0,1.0]}]}");
        assertArrayEquals(new float[]{0.0f, 1.0f}, unindexed.get(1), "an item that states no index keeps the position it arrived in");
    }

    @Test
    void responseWithoutDataFailsLoud() {
        assertThrows(RuntimeException.class,
                () -> OpenAICompatibleEmbeddingsClient.parseEmbeddings("{\"error\":{\"message\":\"boom\"}}"));
    }

    @Test
    void nonJsonBodyFailsLoud() {
        assertThrows(IOException.class,
                () -> OpenAICompatibleEmbeddingsClient.parseEmbeddings("<html>gateway error</html>"));
    }

    /** The request bodies a local endpoint received for one call of the given texts, and the call's response. */
    private static String bodySentFor(List<String> texts, List<EmbeddingsResponse> answered) throws IOException, InterruptedException {
        List<String> received = new ArrayList<>();
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> {
            received.add(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            StringBuilder data = new StringBuilder();
            for (int i = 0; i < texts.size(); i++) {
                data.append(i > 0 ? "," : "").append("{\"index\":").append(i).append(",\"embedding\":[").append(i + 1).append(".0,0.0]}");
            }
            byte[] body = ("{\"data\":[" + data + "],\"usage\":{\"prompt_tokens\":" + 5 * texts.size() + "}}").getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });
        server.start();
        try {
            StandardModelSpec spec = new StandardModelSpec();
            spec.setId("list-embed-test");
            spec.setIdentity("list-embed-test");
            spec.setProviderKey("openai-compatible-embeddings");
            spec.setWireModelId("list-embed-test");
            spec.setMaxContextTokens(8191);
            spec.setMaxOutputTokens(8191);
            spec.setTpm(1000000);
            spec.setRpm(3000);
            spec.setMaxInputsPerCall(3);
            OpenAIDialectEndpoint endpoint = new OpenAIDialectEndpoint("stub", "http://127.0.0.1:" + server.getAddress().getPort(), "key");
            answered.add(new OpenAICompatibleEmbeddingsClient(endpoint, "/embeddings", spec).embed(texts, EmbeddingPurpose.DOCUMENT));
        }
        finally {
            server.stop(0);
        }
        assertEquals(1, received.size(), "one request for the call");
        return received.get(0);
    }

    @Test
    void theTextsOfACallGoInOneRequestAsAnArray() throws IOException, InterruptedException {
        List<EmbeddingsResponse> answered = new ArrayList<>();
        String body = bodySentFor(List.of("first", "second", "third"), answered);
        assertTrue(body.contains("\"input\":[\"first\",\"second\",\"third\"]"), "the three texts in one array, in order: " + body);
        EmbeddingsResponse response = answered.get(0);
        assertEquals(3, response.getVectors().size(), "one vector per text");
        assertEquals(15, response.getUsage().inputTokens(), "what the endpoint billed for the call as a whole");
    }

    @Test
    void oneTextGoesAsTheStringItAlwaysWas() throws IOException, InterruptedException {
        String body = bodySentFor(List.of("only"), new ArrayList<>());
        assertTrue(body.contains("\"input\":\"only\""), "an endpoint that speaks the dialect in part may take nothing else: " + body);
    }

    /** One embeddings call against a local endpoint that answers with the given headers. */
    private static EmbeddingsResponse embedAgainst(Map<String, String> headers) throws IOException, InterruptedException {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> {
            byte[] body = "{\"data\":[{\"embedding\":[0.6,0.8]}],\"usage\":{\"prompt_tokens\":3}}".getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            headers.forEach((name, value) -> exchange.getResponseHeaders().add(name, value));
            exchange.sendResponseHeaders(200, body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });
        server.start();
        try {
            OpenAIDialectEndpoint endpoint = new OpenAIDialectEndpoint("stub", "http://127.0.0.1:" + server.getAddress().getPort(), "key");
            return new OpenAICompatibleEmbeddingsClient(endpoint, "/embeddings", Models.spec("text-embedding-3-small"))
                    .embed("ping", EmbeddingPurpose.QUERY);
        }
        finally {
            server.stop(0);
        }
    }

    @Test
    void aCallCarriesTheLimitsItsEndpointStates() throws IOException, InterruptedException {
        EmbeddingsResponse response = embedAgainst(Map.of(
                "X-RateLimit-Limit-Tokens", "120000",
                "x-ratelimit-remaining-tokens", "119997",
                "x-ratelimit-limit-requests", "720",
                "x-ratelimit-remaining-requests", "719",
                "x-request-id", "req-1"));
        assertEquals("120000", response.getProviderHeaders().get("x-ratelimit-limit-tokens"), "headers verbatim, names lowercase");
        assertEquals("req-1", response.getProviderRequestId());
        RateLimitInfo limits = response.getRateLimitInfo();
        assertEquals(120000, limits.getTokensLimit());
        assertEquals(119997, limits.getTokensRemaining());
        assertEquals(720, limits.getRequestsLimit());
        assertEquals(719, limits.getRequestsRemaining());
        assertEquals("text-embedding-3-small", limits.getModel(), "under the catalog id");
        assertEquals(3, response.getUsage().inputTokens(), "the accounting is as before");
        assertTrue(response.isSuccessful());
    }

    @Test
    void anEndpointThatStatesNoLimitLeavesTheCallWithoutLimits() throws IOException, InterruptedException {
        EmbeddingsResponse response = embedAgainst(Map.of("x-ratelimit-remaining-tokens", "119997"));
        assertEquals("119997", response.getProviderHeaders().get("x-ratelimit-remaining-tokens"), "what it did send is kept");
        assertNull(response.getRateLimitInfo(), "a remaining count alone states no limit");
    }
}
