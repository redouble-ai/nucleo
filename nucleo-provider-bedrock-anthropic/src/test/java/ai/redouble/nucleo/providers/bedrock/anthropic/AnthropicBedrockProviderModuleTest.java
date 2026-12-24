/*
 * Copyright 2024-present Redouble AI, Inc. Authors
 *
 * Licensed under the Apache-2.0 license (https://www.apache.org/licenses/LICENSE-2.0).
 */

package ai.redouble.nucleo.providers.bedrock.anthropic;

import ai.redouble.nucleo.harness.llm.*;
import ai.redouble.nucleo.harness.models.*;
import ai.redouble.nucleo.providers.anthropic.*;
import ai.redouble.nucleo.providers.bedrock.*;
import org.junit.jupiter.api.*;

import java.io.*;
import java.net.*;
import java.nio.charset.*;
import java.util.*;

import static org.junit.jupiter.api.Assertions.*;

/**
 * What this artifact adds on top of {@code nucleo-provider-bedrock}: the Anthropic-on-Bedrock and
 * Mantle providers are discovered by key beside the base's Converse and Cohere embeddings, its
 * fragment's Claude entries come up as Anthropic specs through the anthropic artifact it carries,
 * a Claude entry that needs a provider links to an Anthropic surface (they claim Claude) before
 * Converse, resolving a provider never constructs its client, Claude on Bedrock or Mantle
 * counts tokens exactly as Claude does on Anthropic's own API, and the two Anthropic surfaces
 * say their client sends a system message between the turns, which Converse does not.
 *
 * @author Andrey Santrosyan
 * @since 0.1 (2026-09-27)
 */
class AnthropicBedrockProviderModuleTest {

    @Test
    void providersAreDiscoveredByKeyBesideTheBase() {
        assertInstanceOf(AnthropicBedrockProvider.class, ClientProviders.get("anthropic-bedrock"));
        assertInstanceOf(AnthropicBedrockMantleProvider.class, ClientProviders.get("anthropic-bedrock-mantle"));
        assertInstanceOf(BedrockConverseProvider.class, ClientProviders.get("bedrock-converse"));
    }

    @Test
    void theAnthropicSurfacesSayTheirClientSendsASystemMessageBetweenTheTurns_andConverseDoesNot() {
        assertTrue(new AnthropicBedrockProvider().sendsConversationSystemMessages(), "so the discovery asks each of its entries whether the model takes one");
        assertTrue(new AnthropicBedrockMantleProvider().sendsConversationSystemMessages(), "on Mantle too");
        assertFalse(new BedrockConverseProvider().sendsConversationSystemMessages(), "a client that sends none has no entry asked");
    }

    @Test
    void claudeOnBedrockCountsTheWayClaudeDoesOnAnthropicsApi() {
        StandardModelSpec onBedrock = new StandardModelSpec();
        onBedrock.setId("claude-on-bedrock-test");
        onBedrock.setIdentity("claude-test");
        onBedrock.setProviderKey("anthropic-bedrock");
        onBedrock.setWireModelId("anthropic.claude-sonnet-4-5-20250929-v1:0");
        onBedrock.setMaxContextTokens(200_000);
        onBedrock.setMaxOutputTokens(8_000);
        assertSame(AnthropicContextEstimator.INSTANCE, new AnthropicBedrockProvider().contextEstimator(onBedrock), "the same estimator as the direct API");
        assertSame(AnthropicContextEstimator.COUNTER, new AnthropicBedrockMantleProvider().tokenCounter(onBedrock), "and the same counter, on Mantle too");
        assertSame(AnthropicContextEstimator.INSTANCE, onBedrock.contextEstimator(), "reached through the spec by the provider's key");
    }

    @Test
    void anthropicOnBedrockEntriesLoadWithTheirProvidersDefaults() throws IOException {
        // The suite's Models facade runs on the shared test fixture; this test's subject is
        // the shipped fragments themselves, loaded the way the runtime's fallback does.
        List<JsonModelsBackend.Layer> layers = new ArrayList<>();
        for (Enumeration<URL> fragments = getClass().getClassLoader().getResources(JsonModelsBackend.FRAGMENT_RESOURCE); fragments.hasMoreElements(); ) {
            URL fragment = fragments.nextElement();
            try (InputStream in = fragment.openStream()) {
                layers.add(new JsonModelsBackend.Layer(fragment.toString(), new String(in.readAllBytes(), StandardCharsets.UTF_8), true));
            }
        }
        JsonModelsBackend fragmentCatalog = new JsonModelsBackend(layers);
        assertEquals(4, fragmentCatalog.spec("claude-opus-5-bedrock").getCacheBreakpoints(), "the runtime surface's defaults reach its entries");
        assertEquals(4, fragmentCatalog.spec("claude-opus-5-mantle").getCacheBreakpoints(), "and Mantle's reach Mantle's");
    }

    @Test
    void aClaudeEntryLinksToTheAnthropicSurfaceThatClaimsItAndAnyOtherToConverse() {
        Map<String, ClientProvider<?>> providers = ClientProviders.all();
        assertEquals("anthropic-bedrock", ProviderLinks.resolve(providers, "bedrock", ModelKind.LLM, "us.anthropic.claude-opus-5").key(),
                "of the providers addressing bedrock-runtime, the Anthropic runtime surface claims Claude and Converse only serves it");
        assertEquals("bedrock-converse", ProviderLinks.resolve(providers, "bedrock", ModelKind.LLM, "us.amazon.nova-micro-v1:0").key(),
                "no Anthropic surface claims another vendor's model");
        assertEquals("bedrock-cohere-embeddings", ProviderLinks.resolve(providers, "bedrock", ModelKind.EMBEDDINGS, "cohere.embed-v4:0").key());
        assertEquals("bedrock-mantle", ClientProviders.get("anthropic-bedrock-mantle").addressing(), "Mantle spells its ids for its own endpoint");
        assertEquals("anthropic-bedrock-mantle", ProviderLinks.resolve(providers, "bedrock-mantle", ModelKind.LLM, "anthropic.claude-opus-5").key(),
                "an id spelled for Mantle links to the Mantle surface alone");
    }

    @Test
    void providerResolutionDoesNotConstructClient() {
        // Resolving the provider must not build its client, which reads credentials.
        assertDoesNotThrow(() -> ClientProviders.get("anthropic-bedrock"));
    }
}
