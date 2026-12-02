/*
 * Copyright 2024-present Redouble AI, Inc. Authors
 *
 * Licensed under the Apache-2.0 license (https://www.apache.org/licenses/LICENSE-2.0).
 */

package ai.redouble.nucleo.tools.embedding;

import ai.redouble.nucleo.harness.*;
import ai.redouble.nucleo.harness.errors.*;
import ai.redouble.nucleo.harness.llm.*;
import ai.redouble.nucleo.harness.models.*;
import ai.redouble.nucleo.harness.tokens.*;
import ai.redouble.nucleo.tools.*;

import java.time.*;
import java.util.*;

/**
 * One call to the deployment's embeddings model, as a job: the texts of an
 * {@link EmbedRequest} in, their vectors out. {@link #forTexts} is the way in for any number
 * of texts: it returns the jobs that embed them, one per provider call and as few as the
 * model's catalog entry allows, for the caller to submit.
 *
 * <p>Each job declares the embeddings seat with the tokens of its own texts, so it is
 * admitted on the model's account, retried and recorded on its own, and its record carries
 * what the provider billed for that one call. It holds the embeddings client for the length
 * of one round trip and nothing else.
 *
 * <p>Not a palette tool: it carries no tool name, so no thinker's model can call it.
 *
 * @author Andrey Santrosyan
 * @since 0.1.6 (2026-12-01)
 */
public class EmbedCall extends AbstractTool<EmbedRequest, EmbedResult> {
    /** An embeddings call is one round trip of seconds; two minutes is a hung endpoint. */
    public static final Duration DEFAULT_TIMEOUT = Duration.ofMinutes(2);
    private ModelSpec pinned;
    private ModelBinding binding;

    public EmbedCall(Identifiable parent) {
        super(parent, "embed");
        setTimeout(DEFAULT_TIMEOUT);
    }

    /** With the request in hand. */
    public EmbedCall(Identifiable parent, EmbedRequest request) {
        this(parent);
        setInput(request);
    }

    /**
     * The jobs that embed the texts, however many there are: one per call to the
     * deployment's embeddings model, the texts cut by {@link ModelSpec#embeddingCalls} and
     * kept in order. Nothing is submitted here. The caller submits each job the way it
     * submits any other, and hangs on its handle whatever must wait for its vectors; the
     * handles, read in the order of the jobs, give the vectors in the order of the texts.
     *
     * @param parent the job the calls are made for
     * @param texts the texts to embed
     * @param purpose whether the texts are stored corpus items or live search probes
     * @return the jobs in the order of the texts, none when there are no texts
     * @throws UncorrectableRuntimeLLMException if the deployment declares no embeddings model
     * @throws CorrectableRuntimeLLMException if one text alone is more than a call may carry
     */
    public static List<EmbedCall> forTexts(Identifiable parent, List<String> texts, EmbeddingPurpose purpose) {
        return forTexts(parent, texts, purpose, null);
    }

    /**
     * The same on one exact embeddings entry, each job pinned to it ({@link #pinModel}).
     *
     * @param pinned the embeddings entry to cut by and to call, null for the deployment's declaration
     */
    public static List<EmbedCall> forTexts(Identifiable parent, List<String> texts, EmbeddingPurpose purpose, ModelSpec pinned) {
        List<EmbedCall> calls = new ArrayList<>();
        if (texts.isEmpty()) {
            // no text, no call: the deployment needs no embeddings model for it
            return calls;
        }
        int firstIndex = 0;
        for (List<String> ofOneCall : embeddingsModel(pinned).embeddingCalls(texts)) {
            EmbedCall call = new EmbedCall(parent, new EmbedRequest(ofOneCall, purpose, firstIndex));
            call.pinModel(pinned);
            calls.add(call);
            firstIndex += ofOneCall.size();
        }
        return calls;
    }

    /** Names the exact embeddings entry, skipping the deployment's declaration; the gate still judges it. */
    public void pinModel(ModelSpec pinned) {
        this.pinned = pinned;
    }

    /** The pinned entry, or the embeddings model the deployment declares, which an unpinned embeddings binding resolves to. */
    private static ModelSpec embeddingsModel(ModelSpec pinned) {
        if (pinned != null) {
            return pinned;
        }
        ModelSpec spec = ModelPickers.declaredEmbeddings();
        if (spec == null) {
            throw new UncorrectableRuntimeLLMException("This deployment declares no embeddings model, so there is nothing to embed on");
        }
        return spec;
    }

    /**
     * One embeddings binding, priced from the request and read-only (an embeddings call
     * reads and writes nothing of the deployment's). The request must be set first: the
     * requirements count its texts, so a call without one is refused here with an
     * {@link IllegalStateException}.
     */
    @Override
    public JobRequirements getRequirements() {
        if (input == null) {
            throw new IllegalStateException("An embed call needs its request before its requirements are captured");
        }
        JobRequirements req = new JobRequirements();
        req.setRequiresTransaction(false);
        req.setReadOnly(true);
        TokenCounter counter = embeddingsModel(pinned).tokenCounter();
        int tokens = 0;
        for (String text : input.texts()) {
            tokens += counter.countTokens(text);
        }
        binding = pinned != null ? req.requireEmbeddings(pinned, tokens) : req.requireEmbeddings(tokens);
        return req;
    }

    @Override
    public EmbedResult execute(JobResources resources, JobContext<EmbedResult> context) throws LLMReadableCheckedException {
        try {
            ModelSpec model = binding.getModel();
            List<float[]> vectors = resources.getEmbeddingsClient(model).calculateEmbeddings(input.texts(), input.purpose());
            return new EmbedResult(vectors, input.firstIndex(), model.getId());
        }
        catch (Exception e) {
            throw LLMReadableCheckedException.unwrap(e);
        }
    }
}
