/*
 * Copyright 2024-present Redouble AI, Inc. Authors
 *
 * Licensed under the Apache-2.0 license (https://www.apache.org/licenses/LICENSE-2.0).
 */

package ai.redouble.nucleo.harness.llm;

import ai.redouble.nucleo.harness.models.*;

/**
 * A provider that builds nothing: a key, a platform, which wire ids it claims and serves, and
 * the addressing its ids are spelled in. For tests of the rules that choose a provider for a
 * model, which read these facts and never call a client.
 *
 * @author Andrey Santrosyan
 * @since 0.1.7 (2026-12-22)
 * @param key           the provider key
 * @param platform      the platform its listings belong to
 * @param claimsPrefix  the wire ids it claims start with this, null when it claims none
 * @param servesPrefix  the wire ids it serves start with this, null when it serves all
 * @param addressing    the endpoint family its wire ids are spelled for
 */
public record StubProvider(String key, String platform, String claimsPrefix, String servesPrefix, String addressing) implements ClientProvider<Client> {
    /** Addressed the way its platform is, as every provider is by default. */
    public StubProvider(String key, String platform, String claimsPrefix, String servesPrefix) {
        this(key, platform, claimsPrefix, servesPrefix, platform);
    }

    @Override
    public Client createClient(ModelSpec spec) {
        throw new UnsupportedOperationException("a stub builds no client");
    }

    @Override
    public String credentialId() {
        return key + "-key";
    }

    @Override
    public boolean claims(String wireModelId) {
        return claimsPrefix != null && wireModelId.startsWith(claimsPrefix);
    }

    @Override
    public boolean serves(String wireModelId) {
        return servesPrefix == null || wireModelId.startsWith(servesPrefix);
    }
}
