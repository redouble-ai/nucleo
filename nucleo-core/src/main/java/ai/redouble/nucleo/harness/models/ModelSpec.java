/*
 * Copyright 2024-present Redouble AI, Inc. Authors
 *
 * Licensed under the Apache-2.0 license (https://www.apache.org/licenses/LICENSE-2.0).
 */

package ai.redouble.nucleo.harness.models;

import ai.redouble.nucleo.harness.conversation.*;
import ai.redouble.nucleo.harness.errors.*;
import ai.redouble.nucleo.harness.llm.*;
import ai.redouble.nucleo.harness.observability.*;
import ai.redouble.nucleo.harness.tokens.*;

import java.util.*;

/**
 * Capability and account metadata for one concrete (provider, model) deployment.
 *
 * <p>Each spec is a single endpoint of a model: the same logical model served on two
 * providers is two specs with distinct {@link #getId() ids} (e.g. {@code claude-opus-5-direct}
 * and {@code claude-opus-5-bedrock}) that share an {@link #getIdentity() identity}
 * ({@code opus-5}). Capability fields (context window, vision, thinking) are intrinsic to
 * the model; {@link #getProviderKey() providerKey}, {@link #getWireModelId() wireModelId},
 * {@link #getTpm() tpm}/{@link #getRpm() rpm}, and the cache multipliers are properties of
 * the endpoint/account this spec represents.
 *
 * <p>Identity is the {@link #getId() id} alone. A spec's tpm/rpm are learned from provider
 * response headers at runtime through {@code Models.updateSpec}, so they are mutable; the id
 * never changes, which is why it is the sole basis of {@code equals}/{@code hashCode} (a spec
 * is a stable map key even as its limits move).
 *
 * @author Andrey Santrosyan
 * @since 0.1 (2026-06-21)
 */
public interface ModelSpec {
    /** Unique catalog key, endpoint-suffixed (e.g. {@code claude-opus-5-bedrock}). */
    String getId();

    /** Logical model shared across provider variants (e.g. {@code opus-5}). */
    String getIdentity();

    /** Key of the {@link ClientProvider} that serves this spec. */
    String getProviderKey();

    /** Provider-specific model identifier sent on the wire. */
    String getWireModelId();

    int getMaxContextTokens();

    int getMaxOutputTokens();

    boolean supportsVision();

    /** Whether the model reads a file sent whole, a PDF as a document; the catalog's {@code supports_documents}. */
    boolean supportsDocuments();

    /**
     * Whether the model's API takes a system message between the turns of a conversation; the
     * catalog's {@code supports_conversation_system_messages}. A provider client sends what
     * joins a running conversation, a skill or a tool, that way for a model that says so, and
     * leaves the system prompt and the tools it sent before as they were.
     */
    boolean supportsConversationSystemMessages();

    /** Whether the model accepts the input: images when it supports vision, documents when it supports documents. */
    default boolean accepts(Input input) {
        return switch (input) {
            case IMAGES -> supportsVision();
            case DOCUMENTS -> supportsDocuments();
        };
    }

    /**
     * What the model takes, in the provider's own words ({@code TEXT}, {@code IMAGE},
     * {@code VIDEO}, {@code SPEECH}, ...), as the discovery recorded them from the account's
     * listing; null when never recorded, which every hand-written LLM entry is. The loader
     * reads it to decide whether the entry has a seat, which {@link #hasSeat()} then reflects.
     */
    List<String> getInputModalities();

    /**
     * What the model produces, in the provider's own words ({@code TEXT}, {@code IMAGE},
     * {@code EMBEDDING}, ...), as the discovery recorded them; null when never recorded.
     */
    List<String> getOutputModalities();

    /**
     * Whether the runtime has a seat for this entry: an LLM entry carries a {@link #getGrade()
     * grade}, an embeddings entry rides an embeddings key, a decision entry a decision key. An
     * entry with none is one no picker, pool or benchmark lands on - a model the account offers
     * in a modality the runtime has no client for (image generation, speech, video), written by
     * the discovery with its modalities so the catalog states what the account has, or a text
     * entry a person wrote without a grade, reachable by id alone.
     */
    default boolean hasSeat() {
        return getGrade() != null || isEmbeddings() || isDecision();
    }

    ThinkingMode getThinkingMode();

    /**
     * The reasoning tokens a call at this depth books on this entry. Two sources: the entry's
     * own {@code thinking_budgets} declaration in the catalog (the four non-IMMEDIATE depths for
     * an Anthropic mode, all five for a reasoning-effort model, or none), else the framework
     * ladder scaled to the output ceiling (QUICK a sixteenth, STANDARD an eighth, THOROUGH and
     * ULTRA_THOROUGH a quarter, floor 1024; IMMEDIATE the floor on a reasoning-effort model and
     * zero otherwise). The declaration is a fine-tuning knob for the entry that knows better;
     * the ladder works without it.
     *
     * <p>What the number does depends on {@link #getThinkingMode()}: for EXTENDED it is the
     * {@code budget_tokens} sent and the reservation; for ADAPTIVE the provider picks its own
     * budget from the effort word and the number is wire headroom plus reservation; for
     * REASONING_EFFORT the model reasons inside the ordinary completion ceiling, so the number
     * is the headroom added above the answer and the reservation, at every depth including
     * IMMEDIATE (which maps to the lowest effort, never to no reasoning). For NONE, and for the
     * Anthropic modes at IMMEDIATE, it is zero.
     */
    int getThinkingBudget(Depth depth);

    /**
     * The output tokens an {@link OutputSize} rung means on this entry. Two sources: the entry's
     * own {@code output_budgets} declaration in the catalog (all four sized rungs, or none),
     * else the framework table; either way capped at {@link #getMaxOutputTokens()}, and
     * {@link OutputSize#MAX} is the ceiling itself. A rung is the seat's vocabulary; this is
     * the entry's translation, which may differ per entry because tokenizers differ in density.
     */
    int getOutputBudget(OutputSize size);

    /**
     * The prompt size past which this entry's answers are observed to degrade, or null when the
     * entry declares none. An empirical number we own, distinct from the provider's hard
     * {@link #getMaxContextTokens()}; {@code ContextWindowManager} resolves the window as
     * thinker override, then this, then its framework default.
     */
    Integer getComfortContextTokens();

    /**
     * This identity's rung on the capability ladder, or null for embeddings specs, which
     * are not on the ladder. Stamped per entry in {@code models.json} and identity-uniform
     * across endpoint variants; the same curation judgment as {@link #getStatus()}.
     * The picker serves a seat from this rung when it can, else from the nearest it can.
     */
    Grade getGrade();

    /**
     * Whether this spec is an embeddings model - a different client family entirely,
     * never on the capability ladder. Keyed off the provider registry's naming
     * convention (embeddings {@link ClientProvider}s are registered under
     * {@code *-embeddings} keys); {@link #getEmbeddingDimensions()} is NOT a kind
     * marker - it is null for embeddings specs that rely on the framework canonical
     * dimension.
     */
    default boolean isEmbeddings() {
        return getProviderKey() != null && ModelKind.ofProviderKey(getProviderKey()) == ModelKind.EMBEDDINGS;
    }

    /**
     * Whether this spec is a decision model - the third client family, in the shape of
     * TypeSafe's Jev and its open replicas: state and typed questions in, a probability per
     * declared option out, no text generated. Keyed off the provider registry's naming
     * convention exactly as {@link #isEmbeddings()} is: decision {@link ClientProvider}s are
     * registered under {@code *-decision} keys. Never on the capability ladder.
     */
    default boolean isDecision() {
        return getProviderKey() != null && ModelKind.ofProviderKey(getProviderKey()) == ModelKind.DECISION;
    }

    /** The client family this entry belongs to; see {@link ModelKind}. */
    default ModelKind kind() {
        if (isEmbeddings()) {
            return ModelKind.EMBEDDINGS;
        }
        if (isDecision()) {
            return ModelKind.DECISION;
        }
        return ModelKind.LLM;
    }

    /**
     * How many requests this endpoint takes in flight at once, or null when the endpoint is
     * bounded by a quota window instead. A hosted model publishes tokens and requests per
     * minute ({@link #getTpm()}, {@link #getRpm()}) and is accounted by a token bucket that
     * the clock refills. A model served from a machine the deployment owns has no quota: its
     * bound is how many requests its server works on at once, one for a server that runs
     * them serially, and past that callers only queue. Such an entry declares this instead,
     * and admission accounts it as a counting gate held for the request, the same account a
     * database pool is. An entry declares one bound or the other, never both.
     */
    Integer getMaxConcurrent();

    /**
     * Whether this spec is served from AWS Bedrock, on any of its surfaces (native
     * anthropic-bedrock, Mantle, Converse). The overload-failover default confines
     * itself to Bedrock-hosted routes - a provider-key fact, same convention as
     * {@link #isEmbeddings()}.
     */
    default boolean isBedrockHosted() {
        return getProviderKey() != null && getProviderKey().contains("bedrock");
    }

    /**
     * Native output dimension this embeddings endpoint is pinned to, or null for LLM specs
     * and for embeddings specs that rely on the framework canonical dimension. When present,
     * {@link AbstractEmbeddingsClient} coerces to this dimension instead of
     * {@code EmbeddingsClient.DIMENSIONS}, so a native-width vector is never round-tripped
     * through a lossy expand/fold against the canonical width.
     */
    Integer getEmbeddingDimensions();

    /**
     * The most texts one call to this embeddings endpoint may carry, declared in the catalog
     * ({@code max_inputs_per_call}); null on an entry that declares none, which is sent one
     * text per call. A fact of the provider's API: Cohere Embed on Bedrock takes 96, OpenAI
     * 2048.
     */
    default Integer getMaxInputsPerCall() {
        return null;
    }

    /**
     * The most input tokens one call to this embeddings endpoint may carry over all its
     * texts, declared in the catalog ({@code max_tokens_per_call}); null on an entry whose
     * provider states no such limit.
     */
    default Integer getMaxTokensPerCall() {
        return null;
    }

    /**
     * A list of texts as the lists that each fill one call to this embeddings endpoint, in
     * the order given. A call closes at whichever limit it reaches first: the texts one call
     * may carry ({@link #getMaxInputsPerCall()}, one when the entry declares none), the
     * tokens one call may carry ({@link #getMaxTokensPerCall()}), and the tokens the
     * endpoint admits per minute ({@link #getTpm()}), since a call that reserves more than a
     * minute's allowance is never admitted. Tokens are counted by {@link #tokenCounter()}.
     *
     * @param texts the texts to embed, however many
     * @return the texts of each call, every text in exactly one, in order
     * @throws CorrectableRuntimeLLMException if one text alone exceeds what a call may carry
     *         ({@link #getMaxContextTokens()}, the token limit of a call or the tokens per
     *         minute), naming its position
     */
    default List<List<String>> embeddingCalls(List<String> texts) {
        int maxInputs = getMaxInputsPerCall() != null ? getMaxInputsPerCall() : 1;
        long maxTokens = Math.min(getTpm(), getMaxTokensPerCall() != null ? getMaxTokensPerCall() : Integer.MAX_VALUE);
        long maxTextTokens = Math.min(maxTokens, getMaxContextTokens());
        TokenCounter counter = tokenCounter();
        List<List<String>> calls = new ArrayList<>();
        List<String> call = new ArrayList<>();
        long callTokens = 0;
        for (int i = 0; i < texts.size(); i++) {
            String text = texts.get(i);
            int tokens = counter.countTokens(text);
            if (tokens > maxTextTokens) {
                throw new CorrectableRuntimeLLMException("Text " + i + " of " + texts.size() + " counts " + tokens
                        + " tokens, more than the " + maxTextTokens + " one call to " + getId() + " may carry");
            }
            if (!call.isEmpty() && (call.size() == maxInputs || callTokens + tokens > maxTokens)) {
                calls.add(call);
                call = new ArrayList<>();
                callTokens = 0;
            }
            call.add(text);
            callTokens += tokens;
        }
        if (!call.isEmpty()) {
            calls.add(call);
        }
        return calls;
    }

    /**
     * Whether this spec may be served, and who said it may not: {@link ModelStatus#OPEN} is
     * picked and pinged, {@link ModelStatus#DISABLED} is the deployment's own decision and
     * {@link ModelStatus#DEPRECATED} the vendor's.
     *
     * <p>Neither closed status removes the entry: the call record holds the id of whatever
     * served each logged call, and {@code Models.findSpec} reverse-looks-up that id to price it.
     * Dropping an entry would silently unprice every historical row that used it. So the spec
     * stays resolvable for billing and replay, while the resolution gate
     * ({@code ModelPickers.resolve}) refuses to serve it and no picker routes new traffic there.
     */
    ModelStatus getStatus();

    /**
     * A person's or the discovery's free-text remark on the entry, or null: where it came
     * from, what was inherited, why it is disabled. Never read by the runtime.
     */
    String getNote();

    /**
     * Whether this model cannot run at zero retention: its {@code allowed_modes} exclude
     * {@code none}, so the STRICT project's mode is refused for it and the only project the runtime
     * can route it through is the LAX one, whose mode is {@code provider_data_share}. The Mantle
     * client refuses to route such a spec unless the application has opted in and the deployment
     * has a LAX project configured; see {@code AnthropicBedrockMantleSDKClient}. Fable 5 today
     * allows {@code aws_review} and {@code provider_data_share} and not {@code none}.
     *
     * <p>This is a property of the (model, account) pair and changes over time in both directions:
     * new sharing-required models arrive with it set, and an account granted ZDR eligibility for a
     * model by the provider clears it. Ground truth is the model's {@code allowed_modes} in the
     * Bedrock Mantle catalog for the deployment's account.
     */
    boolean requiresLax();

    /**
     * Whether the entry was written by the discovery's inference and no person has confirmed it:
     * a classifier's judgment, or a shape inherited from an older relative. Its grade, and its
     * prices unless the provider publishes a price list the discovery read them from, are then
     * the runtime's best guess, shown as such until a person edits or confirms them
     * ({@code unverified} in the catalog file). An entry a person wrote, a shipped fragment's
     * entry and a confirmed one carry {@code false}.
     */
    boolean unverified();

    /**
     * Whether a turn that carries tools must go out without a reasoning effort: the model's
     * surface refuses the two together ({@code 400 Function tools with reasoning_effort are not
     * supported ... set reasoning_effort to 'none'}), so a client sends {@code none} on those
     * turns and the seat's depth on the rest. A fact of the model on that surface, declared in
     * the catalog ({@code tools_suspend_reasoning}); the GPT-5.6 family on Chat Completions is the
     * first with it, on OpenAI and on Foundry alike, where GPT-5 took both.
     */
    boolean toolsSuspendReasoning();

    /**
     * The highest reasoning effort word this endpoint accepts, declared in the catalog
     * ({@code top_effort}): a call at {@link Depth#ULTRA_THOROUGH} sends it. Providers extend
     * their effort ladders model by model ({@code xhigh}, {@code max}), so how far it goes is
     * a fact of the model on that surface. Null on an entry that declares none, whose
     * {@link Depth#ULTRA_THOROUGH} call sends {@code high}, the word of {@link Depth#THOROUGH}.
     */
    String getTopEffort();

    /**
     * The density of this model's tokenizer over the encoding its provider counts text with,
     * declared in the catalog ({@code token_density}): the tokens the provider meters for a
     * text, over the tokens that encoding gives it. A provider changes tokenizers between
     * generations of a family, so the density is a fact of the model. Null on an entry that
     * declares none, which is counted at the density of its provider's current tokenizer.
     * Read by the counters of a family whose tokenizer is not public, Claude's; a provider
     * that counts with the model's own encoding has no density to state.
     */
    Double getTokenDensity();

    /**
     * Whether the provider drops the thinking of every turn but the newest before it meters a
     * request, declared in the catalog ({@code strips_earlier_thinking}). Where it does, an
     * estimate counts thinking on the newest turn alone; where it does not, the thinking of
     * every turn is input and is counted.
     */
    boolean stripsEarlierThinking();

    /**
     * How many prompt-cache breakpoints one request to this endpoint may carry, declared in
     * the catalog ({@code cache_breakpoints}). Zero is an endpoint that takes none: it caches
     * by itself or not at all, and its client marks nothing. A client whose provider writes
     * its cache by breakpoints places no more than this many on a request.
     */
    int getCacheBreakpoints();

    /** Tokens-per-minute limit for this endpoint/account. Seeded from the catalog, learned at runtime. */
    int getTpm();

    /** Requests-per-minute limit for this endpoint/account. Seeded from the catalog, learned at runtime. */
    int getRpm();

    /** Billing multiplier applied to cache-read input tokens for this endpoint. */
    double getCacheReadMultiplier();

    /** Billing multiplier applied to cache-creation input tokens for this endpoint. */
    double getCacheWriteMultiplier();

    /**
     * The currency every price on this entry is stated in, as an ISO 4217 code ({@code USD},
     * {@code EUR}, {@code CNY}), or null for an entry that carries no price. No provider reports
     * cost on the wire, only tokens; a price is what a person typed from a list page or an
     * invoice, in whatever currency that page bills in, or what the catalog discovery read from
     * the provider's published price list where there is one (AWS publishes Bedrock's). The
     * runtime accounts cost per call in the entry's currency and never converts: a rollup sums
     * per currency, and a cap stated in one currency refuses a call priced in another rather
     * than guessing a rate.
     */
    String getCurrency();

    /**
     * List price per million input tokens for this endpoint in {@link #getCurrency()}, or null
     * when no price is configured. The rate applies to the base (uncached) input token. Bedrock
     * and direct variants of the same model can differ, which is why pricing lives per spec id,
     * not per identity.
     */
    Double getInputPricePerMillion();

    /** List price per million output tokens for this endpoint in {@link #getCurrency()}, or null when unset. */
    Double getOutputPricePerMillion();

    /**
     * List price per million cache-read input tokens, or null to derive it from
     * {@link #getInputPricePerMillion()} x {@link #getCacheReadMultiplier()}. Set explicitly only
     * when the provider's cache-read price is not that simple multiple of the base input rate
     * (e.g. OpenAI's GPT-5 family caches at 0.1x while its billing multiplier is 0.5).
     */
    Double getCacheReadPricePerMillion();

    /**
     * List price per million cache-write (cache-creation) input tokens, or null to derive it
     * from {@link #getInputPricePerMillion()} x {@link #getCacheWriteMultiplier()}.
     */
    Double getCacheWritePricePerMillion();

    /**
     * Every rate per token the provider's published price list states for this model, as the
     * catalog discovery last read it: the row's name exactly as the provider writes it (AWS's
     * {@code usagetype}, Azure's {@code meterName}) to its rate per million tokens in
     * {@link #getCurrency()}, in the order the entry holds them. The standard rates are among them beside
     * every tier, long-context rate and deployment type the provider lists; no name is
     * interpreted. Null for an entry the discovery read no row for: a provider that publishes
     * no list, or a model its list does not name.
     *
     * <p>Nothing in the runtime prices a call from these: the four prices above are what the
     * shipped rule of {@link #cost} reads. They are the record of what the provider charges,
     * and what a spec class of one's own prices a call from.
     */
    Map<String, Double> getListedRates();

    /**
     * Whether the entry carries what a call's cost needs: a currency and an input price, and
     * an output price unless the entry is an embeddings or a decision model, whose calls have
     * no output the provider bills.
     */
    default boolean isPriced() {
        return getInputPricePerMillion() != null && getCurrency() != null
                && (getOutputPricePerMillion() != null || isEmbeddings() || isDecision());
    }

    /**
     * What one call with this usage costs on this model, in {@link #getCurrency()}, or null
     * when the entry carries no price, which a rollup reports as unpriced rather than as zero.
     * The rule here is the one every shipped spec prices by: uncached input at the input
     * price, cache writes and reads at the entry's effective cache multipliers, output at the
     * output price, a facet the usage does not state counted as zero.
     *
     * <p>A model its provider bills by another rule (a higher rate above a prompt length, a
     * rate per deployment zone or service tier, a cache write priced by how long it is held)
     * is priced by a spec class of its own that overrides this method and claims the entry
     * ({@link AbstractModelSpec#match()}); the rates such a rule needs are the entry's
     * {@link #getListedRates() listed rates} and any field of its own the class reads. The
     * usage is the provider's own ledger class, so a provider's spec can read a fact its
     * ledger carries beyond the four counts. The usage is always one call's and never a sum
     * of calls, because a provider applies its rule to a request; a total is a sum of costs.
     * An estimate is priced by the same method, so a reservation and a spending cap follow
     * the rule too.
     */
    default Cost cost(TokenLedger usage) {
        if (!isPriced()) {
            return null;
        }
        long input = usage.inputTokens() != null ? usage.inputTokens() : 0;
        long cacheWrite = usage.cacheWriteTokens() != null ? usage.cacheWriteTokens() : 0;
        long cacheRead = usage.cacheReadTokens() != null ? usage.cacheReadTokens() : 0;
        long output = usage.outputTokens() != null ? usage.outputTokens() : 0;
        double in = getInputPricePerMillion();
        // an embeddings entry prices input alone; its calls produce no billed output
        double out = getOutputPricePerMillion() != null ? getOutputPricePerMillion() : 0.0;
        double amount = (input - cacheWrite - cacheRead) / 1_000_000.0 * in
                + cacheWrite / 1_000_000.0 * in * getEffectiveCacheWriteMultiplier()
                + cacheRead / 1_000_000.0 * in * getEffectiveCacheReadMultiplier()
                + output / 1_000_000.0 * out;
        return new Cost(amount, getCurrency());
    }

    /**
     * Cache-read billing weight relative to the base input rate, used both for billable-token
     * accounting and cost. When an explicit cache-read price is configured this is the exact ratio
     * {@code cacheReadPricePerMillion / inputPricePerMillion}; otherwise it falls back to the stored
     * {@link #getCacheReadMultiplier()}. The explicit price is authoritative when present, so this
     * is the single source of truth that keeps token accounting and cost consistent.
     */
    default double getEffectiveCacheReadMultiplier() {
        Double cache = getCacheReadPricePerMillion();
        Double in = getInputPricePerMillion();
        return cache != null && in != null && in > 0.0 ? cache / in : getCacheReadMultiplier();
    }

    /** Cache-write billing weight relative to the base input rate; see {@link #getEffectiveCacheReadMultiplier()}. */
    default double getEffectiveCacheWriteMultiplier() {
        Double cache = getCacheWritePricePerMillion();
        Double in = getInputPricePerMillion();
        return cache != null && in != null && in > 0.0 ? cache / in : getCacheWriteMultiplier();
    }

    /**
     * The estimator for this model: the one its provider module supplies through
     * {@link ClientProvider#contextEstimator}, or the core default when no provider is
     * registered for {@link #getProviderKey()}. Resolved by key, so it needs no credential and
     * no client, and runs before either exists.
     */
    default ContextEstimator contextEstimator() {
        ClientProvider<?> provider = ClientProviders.find(getProviderKey());
        return provider != null ? provider.contextEstimator(this) : DefaultContextEstimator.INSTANCE;
    }

    /**
     * What the next call on this conversation costs this model: the ledger of input by part
     * and the output reserve, counted by the provider over the conversation as its client will
     * send it. The one door for every purpose: the compaction trigger and fit check, the
     * admission reservation, the client's pre-flight.
     */
    default TokenLedger estimate(ConversationContext conversation) {
        return contextEstimator().estimate(conversation, this);
    }

    /**
     * The density of this model's tokenizer, for a text that is not a conversation: a prompt
     * counted for a flat reservation, a chunk sized for a summary. The provider's counter, or the
     * core default when no provider is registered for the key.
     */
    default TokenCounter tokenCounter() {
        ClientProvider<?> provider = ClientProviders.find(getProviderKey());
        return provider != null ? provider.tokenCounter(this) : TiktokenCounter.DEFAULT;
    }
}
