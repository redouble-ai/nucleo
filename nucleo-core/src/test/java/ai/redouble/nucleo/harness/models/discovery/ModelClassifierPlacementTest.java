/*
 * Copyright 2024-present Redouble AI, Inc. Authors
 *
 * Licensed under the Apache-2.0 license (https://www.apache.org/licenses/LICENSE-2.0).
 */

package ai.redouble.nucleo.harness.models.discovery;

import ai.redouble.nucleo.harness.llm.*;
import ai.redouble.nucleo.harness.schema.*;
import com.fasterxml.jackson.databind.node.*;
import org.junit.jupiter.api.*;

import java.util.*;

import static org.junit.jupiter.api.Assertions.*;

/**
 * A classifier's proposal that names a provider the application does not have is placed on a
 * provider it has: one that listed the model, of the kind the proposal named, the first in key
 * order that claims the model, else the first that serves it. A proposal whose provider is
 * here stays where the classifier put it, and one no provider here fits stays as written and
 * is refused by the gate. The classifier is told the application's provider keys.
 *
 * @author Andrey Santrosyan
 * @since 0.1.7 (2026-12-22)
 */
class ModelClassifierPlacementTest {
    private static final String WIRE_ID = "vendor.model-1";

    private static Map<String, ClientProvider<?>> providers(StubProvider... stubs) {
        Map<String, ClientProvider<?>> map = new HashMap<>();
        for (StubProvider stub : stubs) {
            map.put(stub.key(), stub);
        }
        return map;
    }

    private static Map<String, List<DiscoveredModel>> listedBy(String... keys) {
        Map<String, List<DiscoveredModel>> unknown = new HashMap<>();
        for (String key : keys) {
            unknown.put(key, new ArrayList<>(List.of(DiscoveredModel.of(WIRE_ID))));
        }
        return unknown;
    }

    private static ObjectNode proposalOn(String providerKey) {
        ObjectNode proposal = NucleoJsonSerializer.createObjectNode();
        proposal.put("id", "model-1");
        proposal.put("identity", "model-1");
        proposal.put("grade", "SMALL");
        proposal.put("provider_key", providerKey);
        proposal.put("wire_model_id", WIRE_ID);
        proposal.put("max_context_tokens", 200000);
        proposal.put("max_output_tokens", 64000);
        proposal.put("input_price_per_million", 1.0);
        proposal.put("output_price_per_million", 5.0);
        return proposal;
    }

    @Test
    void aProposalOnAnAbsentProviderIsPlacedOnTheProviderThatListsAndServesTheModel() {
        Map<String, ClientProvider<?>> providers = providers(new StubProvider("cloud-generic", "cloud", null, null));
        Map<String, List<DiscoveredModel>> unknown = listedBy("cloud-generic");
        ObjectNode proposal = proposalOn("cloud-vendor");
        assertEquals("provider_key cloud-vendor is not a registered provider", ModelClassifier.rejection(proposal, unknown, Map.of(), providers),
                "as written, the proposal names a provider the application does not have");
        assertEquals("cloud-generic", ModelClassifier.placeOnListingProvider(proposal, unknown, providers));
        assertEquals("cloud-generic", proposal.get("provider_key").asText(), "the entry is written on the provider that can call the model");
        assertNull(ModelClassifier.rejection(proposal, unknown, Map.of(), providers), "placed, the proposal passes the gate");
    }

    @Test
    void aProposalOnAProviderTheApplicationHasStaysWhereTheClassifierPutIt() {
        Map<String, ClientProvider<?>> providers = providers(new StubProvider("cloud-generic", "cloud", null, null),
                new StubProvider("cloud-vendor", "cloud", "vendor.", "vendor."));
        Map<String, List<DiscoveredModel>> unknown = listedBy("cloud-generic", "cloud-vendor");
        ObjectNode proposal = proposalOn("cloud-vendor");
        assertNull(ModelClassifier.placeOnListingProvider(proposal, unknown, providers));
        assertEquals("cloud-vendor", proposal.get("provider_key").asText());
    }

    @Test
    void amongTheProvidersThatListTheModelOneThatClaimsItComesBeforeOneThatOnlyServesIt() {
        Map<String, ClientProvider<?>> providers = providers(new StubProvider("a-generic", "cloud", null, null),
                new StubProvider("b-vendor", "cloud", "vendor.", "vendor."));
        ObjectNode proposal = proposalOn("vendor-direct");
        assertEquals("b-vendor", ModelClassifier.placeOnListingProvider(proposal, listedBy("a-generic", "b-vendor"), providers));
    }

    @Test
    void aProviderThatDidNotListTheModelIsNeverChosen() {
        Map<String, ClientProvider<?>> providers = providers(new StubProvider("a-generic", "cloud", null, null),
                new StubProvider("b-vendor", "cloud", "vendor.", "vendor."));
        ObjectNode proposal = proposalOn("vendor-direct");
        assertEquals("a-generic", ModelClassifier.placeOnListingProvider(proposal, listedBy("a-generic"), providers),
                "b-vendor claims the family and did not list this model");
    }

    @Test
    void aProposalNoProviderHereFitsStaysAsWrittenAndIsRefused() {
        Map<String, ClientProvider<?>> providers = providers(new StubProvider("cloud-other", "cloud", null, "other."),
                new StubProvider("cloud-embeddings", "cloud", null, null));
        Map<String, List<DiscoveredModel>> unknown = listedBy("cloud-other", "cloud-embeddings");
        ObjectNode proposal = proposalOn("cloud-vendor");
        assertNull(ModelClassifier.placeOnListingProvider(proposal, unknown, providers),
                "one lister serves another family, the other is of another kind");
        assertEquals("cloud-vendor", proposal.get("provider_key").asText());
        assertEquals("provider_key cloud-vendor is not a registered provider", ModelClassifier.rejection(proposal, unknown, Map.of(), providers));
    }

    @Test
    void theClassifierIsToldTheApplicationsProviderKeys() {
        Map.Entry<String, DiscoveredModel> listing = Map.entry("cloud-generic", DiscoveredModel.of(WIRE_ID));
        String prompt = ModelClassifier.prompt("[]", Set.of("cloud-generic", "cloud-embeddings"), listing, List.of(listing));
        assertTrue(prompt.contains("The application's provider keys, one per line:\ncloud-embeddings\ncloud-generic\n"), prompt);
        assertTrue(prompt.endsWith("cloud-generic  " + WIRE_ID + "\n"), "the model to classify stays last, so every call shares its prefix");
    }
}
