/*
 * Copyright 2024-present Redouble AI, Inc. Authors
 *
 * Licensed under the Apache-2.0 license (https://www.apache.org/licenses/LICENSE-2.0).
 */

package ai.redouble.nucleo.harness.llm;

import ai.redouble.nucleo.*;
import ai.redouble.nucleo.harness.admission.*;
import ai.redouble.nucleo.harness.errors.*;
import ai.redouble.nucleo.harness.errors.http.*;
import ai.redouble.nucleo.harness.errors.retry.*;
import ai.redouble.nucleo.harness.tokens.*;

import java.io.*;
import java.net.*;
import java.time.*;
import java.util.*;

/**
 * Abstract base class for embeddings client implementations.
 * Provides rate limiting infrastructure for embedding API calls.
 * <p>
 * Extends AbstractRateLimitedClient to inherit common rate limiting behavior.
 * Subclasses implement the actual API integration for specific providers.
 *
 * @author Andrey Santrosyan
 * @since 0.1 (2025-01-17)
 */
public abstract class AbstractEmbeddingsClient extends AbstractRateLimitedClient implements EmbeddingsClient {

    /**
     * What one provider call returned: the vector at the provider's native width and the
     * input tokens the provider says it billed, null where the provider reports none. The
     * headers are the response headers of the call, lowercase names and the first value of
     * each, null from a client that has none to hand over.
     */
    public record RawEmbedding(float[] vector, Integer inputTokens, Map<String, String> headers) {

        /** A call whose client hands over no response headers. */
        public RawEmbedding(float[] vector, Integer inputTokens) {
            this(vector, inputTokens, null);
        }
    }

    /**
     * What one provider call that carried several texts returned: one vector per text, in
     * the order of the texts and at the provider's native width, the input tokens the
     * provider says it billed for the call as a whole, null where the provider reports
     * none, and the response headers as {@link RawEmbedding} holds them.
     */
    public record RawEmbeddings(List<float[]> vectors, Integer inputTokens, Map<String, String> headers) {
    }

    /** One text is a call of one text: the same template, the same accounting. */
    @Override
    public final EmbeddingsResponse embed(String input, EmbeddingPurpose purpose) throws IOException, InterruptedException {
        return embed(List.of(input), purpose);
    }

    /**
     * Embeds the texts in one provider call, with rate limiting. Template method that
     * handles rate limiting, records the call on the response and delegates the wire call
     * to the implementation. A list longer than the model's {@code max_inputs_per_call}
     * (one text, on an entry that declares none) is refused before anything is sent.
     *
     * @param inputs the texts of the call, at least one
     * @param purpose whether these are stored corpus items or live search probes
     * @throws IOException if API call fails
     * @throws InterruptedException if interrupted while waiting
     */
    @Override
    public final EmbeddingsResponse embed(List<String> inputs, EmbeddingPurpose purpose) throws IOException, InterruptedException {
        if (inputs.isEmpty()) {
            throw new UncorrectableRuntimeLLMException("An embeddings call carries at least one text");
        }
        int maxInputs = model.getMaxInputsPerCall() != null ? model.getMaxInputsPerCall() : 1;
        if (inputs.size() > maxInputs) {
            throw new UncorrectableRuntimeLLMException("One call to " + model.getId() + " carries at most " + maxInputs
                    + (maxInputs == 1 ? " text" : " texts") + " and was given " + inputs.size()
                    + "; ModelSpec.embeddingCalls cuts a list into the lists one call carries");
        }
        EmbeddingsResponse response = new EmbeddingsResponse(model, purpose);
        RawEmbeddings raw;
        try {
            raw = executeWithRateLimit(() -> {
                try {
                    return doCalculateEmbeddings(inputs, purpose);
                } catch (IOException | InterruptedException e) {
                    if (e instanceof IOException && isQuotaError(e)) {
                        throw quotaExhausted(e);
                    }
                    if (e instanceof IOException && is429Error(e)) {
                        RateLimitInfo info = extractRateLimitInfo(e);
                        // the signals built here state the provider's request id, as the chat template's do
                        String words = statingRequestId(e.getMessage(), e);
                        throw new RateLimitRetryException(
                            "Rate limit exceeded: " + words,
                            info,
                            0,
                            words,
                            info != null ? info.getRetryAfter() : null,
                            e
                        );
                    }
                    // Deployment configuration, not weather: the wrong region or endpoint builds
                    // names DNS has never heard of, and no retry changes DNS. A client that
                    // already refined the failure into a typed one keeps its own words.
                    UnknownHostException unknownHost = e instanceof LLMReadable ? null : AbstractLLMClient.findUnknownHost(e);
                    if (unknownHost != null) {
                        throw new UncorrectableRuntimeLLMException("The endpoint does not exist: " + unknownHost.getMessage()
                                + ". " + (model != null ? model.getId() : "This model")
                                + " is not served where this deployment points. Not retried: no retry changes DNS.", e);
                    }
                    if (e instanceof IOException && isServerError(e)) {
                        // 5xx is transient and the provider marks it retryable; signal the dispatcher's
                        // backoff retry instead of failing the embedding, the same discipline as the
                        // LLM clients.
                        String provider = model != null ? model.getId() : "unknown";
                        String details = statingRequestId(UpstreamRetryException.details(e), e);
                        throw new TransientErrorRetryException("Server error: " + details, provider, details, 0, 0, e);
                    }
                    throw new RuntimeException(e);
                }
            });
        } catch (UpstreamRetryException | QuotaExhaustedException e) {
            // Framework control signals the dispatcher acts on by type, so they
            // must propagate as themselves rather than be unwrapped to the
            // IOException cause below: an UpstreamRetryException is a transparent
            // retry signal (re-run with backoff); QuotaExhaustedException is its
            // opposite, an out-of-money failure that must surface clearly and
            // never be retried.
            throw e;
        } catch (RuntimeException e) {
            if (e.getCause() instanceof IOException) {
                throw (IOException) e.getCause();
            }
            if (e.getCause() instanceof InterruptedException) {
                throw (InterruptedException) e.getCause();
            }
            throw e;
        }
        // A spec that pins its native output dimension is coerced to that width, so a
        // native-width vector is normalized in place rather than round-tripped through
        // a lossy expand/fold against the framework canonical dimension.
        if (raw.vectors().size() != inputs.size()) {
            throw new IOException(model.getId() + " returned " + raw.vectors().size() + " vectors for " + inputs.size() + " texts");
        }
        Integer specDimensions = model.getEmbeddingDimensions();
        int dimensions = specDimensions != null ? specDimensions : EmbeddingsClient.DIMENSIONS;
        List<float[]> vectors = new ArrayList<>();
        for (float[] vector : raw.vectors()) {
            vectors.add(DimensionAdapter.coerce(vector, dimensions));
        }
        response.setVectors(vectors);
        // an embedding generates nothing: input as the provider reported it, output zero, no cache;
        // a provider that reported no count gives the response no ledger, as a chat client does
        if (raw.inputTokens() != null) {
            response.setUsage(new DefaultTokenLedger(model, raw.inputTokens(), null, null, 0));
        }
        if (raw.headers() != null) {
            recordEnvelope(response, raw.headers());
        }
        response.setEndTime(Instant.now());
        response.setSuccessful(true);
        return response;
    }

    /**
     * Records on the response what the provider's response headers say. This records the
     * headers verbatim; a client overrides it to also read its provider's own header family,
     * the stated rate limits among them, onto the response.
     *
     * @param response the response of the call that just succeeded
     * @param headers the response headers, lowercase names and the first value of each
     */
    protected void recordEnvelope(EmbeddingsResponse response, Map<String, String> headers) {
        response.setProviderHeaders(headers);
    }

    /**
     * Implementation-specific method to calculate embeddings.
     * Subclasses implement this to make their actual API calls. The returned
     * vector is the provider's native output; the template method coerces it
     * to the canonical dimension. The token count is what the provider billed
     * for the input, which is what the call costs.
     *
     * @param input the text to embed
     * @param purpose whether this is a stored corpus item or a live search probe
     * @return the raw provider embedding and its billed input tokens
     * @throws IOException if API call fails
     * @throws InterruptedException if interrupted
     */
    protected abstract RawEmbedding doCalculateEmbedding(String input, EmbeddingPurpose purpose) throws IOException, InterruptedException;

    /**
     * The wire call for the texts of one call. A client whose provider takes several texts
     * in one request overrides this and sends them together, returning the vectors in the
     * order of the texts. As written here it serves a provider that takes one text per
     * request: one text goes through {@link #doCalculateEmbedding}, and more than one is
     * refused, which the template never asks of a model whose entry declares no
     * {@code max_inputs_per_call}.
     *
     * @param inputs the texts of the call, at least one
     * @param purpose whether these are stored corpus items or live search probes
     * @return the raw provider vectors and the billed input tokens of the call
     * @throws IOException if API call fails
     * @throws InterruptedException if interrupted
     */
    protected RawEmbeddings doCalculateEmbeddings(List<String> inputs, EmbeddingPurpose purpose) throws IOException, InterruptedException {
        if (inputs.size() != 1) {
            throw new UnsupportedOperationException(getClass().getSimpleName() + " sends one text per call and was given " + inputs.size());
        }
        RawEmbedding raw = doCalculateEmbedding(inputs.get(0), purpose);
        return new RawEmbeddings(List.of(raw.vector()), raw.inputTokens(), raw.headers());
    }

    /**
     * Checks if the given exception represents a rate limit error (HTTP 429).
     * Subclasses must implement based on their HTTP client/SDK.
     *
     * @param e the exception to check
     * @return true if this is a rate limit error
     */
    protected abstract boolean is429Error(Exception e);

    /**
     * True if the failure (or any cause) is an HTTP 5xx from the embeddings API - a transient
     * server error that should be retried with backoff (providers explicitly mark these
     * retryable) - or a failure to reach the API at all. Clients on the framework's own HTTP
     * transport ({@code AbstractApiClient}) fail with a typed {@link HttpErrorResponse} for any
     * status the service answered and with an {@link ExternalServiceException} carrying no
     * status when the service was not reached, so the verdict is read off the types. A provider
     * on another transport (an SDK) overrides.
     */
    protected boolean isServerError(Exception e) {
        boolean answered = false;
        boolean serviceFailure = false;
        for (Throwable c = e; c != null; c = c.getCause()) {
            if (c instanceof HttpErrorResponse http) {
                answered = true;
                if (http.getStatusCode() >= 500) {
                    return true;
                }
            }
            if (c instanceof ExternalServiceException) {
                serviceFailure = true;
            }
        }
        return serviceFailure && !answered;
    }

    /**
     * Extracts rate limit information from an exception if possible.
     * May return null if the information is not available.
     *
     * @param e the exception containing rate limit info
     * @return rate limit info or null
     */
    protected abstract RateLimitInfo extractRateLimitInfo(Exception e);
}
