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
        float[] v = OpenAICompatibleEmbeddingsClient.parseEmbedding(
                "{\"object\":\"list\",\"data\":[{\"object\":\"embedding\",\"index\":0,"
                        + "\"embedding\":[0.25,-0.5,1.0]}],\"model\":\"text-embedding-3-small\"}");
        assertArrayEquals(new float[]{0.25f, -0.5f, 1.0f}, v);
    }

    @Test
    void responseWithoutDataFailsLoud() {
        assertThrows(RuntimeException.class,
                () -> OpenAICompatibleEmbeddingsClient.parseEmbedding("{\"error\":{\"message\":\"boom\"}}"));
    }

    @Test
    void nonJsonBodyFailsLoud() {
        assertThrows(IOException.class,
                () -> OpenAICompatibleEmbeddingsClient.parseEmbedding("<html>gateway error</html>"));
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
