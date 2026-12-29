/*
 * Copyright 2024-present Redouble AI, Inc. Authors
 *
 * Licensed under the Apache-2.0 license (https://www.apache.org/licenses/LICENSE-2.0).
 */

package ai.redouble.nucleo.harness.models.discovery;

import ai.redouble.nucleo.harness.*;
import ai.redouble.nucleo.harness.admission.*;
import ai.redouble.nucleo.harness.models.*;
import ai.redouble.nucleo.harness.conversation.*;
import ai.redouble.nucleo.harness.conversation.ContentBlocks.*;
import ai.redouble.nucleo.harness.decision.*;
import ai.redouble.nucleo.harness.errors.*;
import ai.redouble.nucleo.harness.errors.retry.*;
import ai.redouble.nucleo.harness.llm.*;
import ai.redouble.nucleo.harness.tokens.*;
import java.time.*;
import java.util.*;
import java.util.concurrent.*;

/**
 * One availability observation of one catalog entry: one minimal call, and a
 * {@link ProbeOutcome} whatever happens. A chat entry is probed by a {@link ProbeCall}, a
 * model-dependent tool pinned to the entry with no transparent retries and a two-minute cap;
 * an embeddings or decision entry, whose client is not a conversation, is called straight
 * from its provider under the same cap. This is the probe recipe the platform's scheduled
 * sweep uses as well.
 *
 * <p>The call: a one-word prompt at {@code Depth.IMMEDIATE} with 2048 tokens of output
 * headroom, because reasoning-effort models spend output budget on reasoning before any text
 * and a tiny ceiling truncates every one of them into a false failure; the answer stops at the
 * first real token, so the headroom is never spent. An embeddings entry embeds one word, a
 * decision entry answers one question. Two minutes is the cap: a one-token call that cannot
 * answer in two minutes IS the answer.
 *
 * <p>A failed call is a RESULT. Upstream signals and the LLM-readable family become
 * {@code FAILED} outcomes with a classification, because the question is "does this succeed
 * right now", and a transparent retry would answer a different question later. A call past the
 * cap is {@code AVAILABILITY}, "no answer within" the cap; any other failure is judged by the
 * first exception in its cause chain that classifies and reported as that exception, on every
 * kind of entry, so a signal the dispatcher or a client wrapped is read as itself. A ping
 * interrupted while it waits is {@code FAILED} and {@code OTHER}, reported as the interruption,
 * and the thread's interrupt flag is raised again for whoever owns the thread. The rate-limit
 * headers a provider sends on the response ride the outcome verbatim, which is how the
 * discovery learns an account's real limits where the provider has no quota API.
 *
 * @author Andrey Santrosyan
 * @since 0.1 (2026-09-12)
 */
public final class CatalogPing {
    static final String PING_PROMPT = "Reply with the single word: pong";
    static final int PING_OUTPUT_BUDGET = 2048;
    /**
     * A question of a few steps: a model that can reason has something to reason about, and
     * answers well inside the cap. A harder puzzle runs a reasoning model past it.
     */
    static final String THINKING_PROMPT = "A train leaves at 9:40 and arrives at 13:05. On the way it stands for 7 minutes at one"
            + " station and 12 minutes at another. For how many minutes was it moving? Reply with the number alone.";
    static final Duration PING_CAP = Duration.ofMinutes(2);

    private CatalogPing() {}

    /** Pings the entry through its provider and returns what happened, never throwing. */
    public static ProbeOutcome ping(ClientProvider<?> provider, ModelSpec spec) {
        return ping(provider, spec, PING_CAP);
    }

    /**
     * The ping asked to think: one call at the depth given, {@code Depth.STANDARD} first and
     * another depth where a model refuses the reasoning effort that one sends, where a chat
     * entry's thinking mode is sent as an application's call would send it, with a question that
     * takes a few steps to answer, so that a model that can reason does. The plain ping runs
     * with thinking off, so it answers alike whatever mode the entry states; this one is
     * refused by a model that does not think the way the entry says, and its outcome says
     * whether the answer carried reasoning ({@link ProbeOutcome#isReasoned()}). A failed call
     * is an outcome, never an exception; the one thing refused is {@code Depth.IMMEDIATE},
     * the depth that asks for no thinking.
     */
    public static ProbeOutcome thinkingPing(ClientProvider<?> provider, ModelSpec spec, Depth depth) {
        if (depth == Depth.IMMEDIATE) {
            throw new IllegalArgumentException("a thinking ping asks a model to think, and IMMEDIATE is the depth that does not");
        }
        ProbeOutcome outcome = new ProbeOutcome();
        outcome.setSpecId(spec.getId());
        outcome.setProvider(spec.getProviderKey());
        outcome.setProbedAt(Instant.now());
        long start = System.currentTimeMillis();
        pingModel(provider, spec, outcome, PING_CAP, depth);
        outcome.setLatencyMs(System.currentTimeMillis() - start);
        return outcome;
    }

    /**
     * The tool the system message ping declares after the model's first answer. The model is
     * not asked to call it: its being offered from inside the conversation is the test.
     */
    static final ToolDefinitionBlock TOOL_ADDED_BY_THE_PING = new ToolDefinitionBlock("current_time", "Returns the current time",
            "{\"type\":\"object\",\"properties\":{}}");
    /**
     * The tool the system message ping declares before its first call. A provider refuses a
     * request all of whose tools are added later, so the conversation the ping adds a tool to
     * has one from its start, as the conversation of an agent that works with tools has.
     */
    static final ToolDefinitionBlock TOOL_OF_THE_PING_FROM_THE_START = new ToolDefinitionBlock("current_date", "Returns the current date",
            "{\"type\":\"object\",\"properties\":{}}");

    /**
     * The ping that sends a system message between the turns of a conversation: the plain
     * ping with one tool declared, then, once the model has answered, a second tool declared to the conversation and the
     * plain ping's question again. The entry is asked as one that says it takes such a
     * message ({@code supports_conversation_system_messages}), so its provider's client adds
     * the tool inside the conversation; a model that takes none refuses the second call. Two
     * calls of a word each, at {@code Depth.IMMEDIATE}. A failed call is an outcome, never an
     * exception.
     */
    public static ProbeOutcome systemMessagePing(ClientProvider<?> provider, ModelSpec spec) {
        if (!spec.supportsConversationSystemMessages()) {
            throw new IllegalArgumentException("a system message ping asks the entry as one that takes a system message between the turns, and "
                    + spec.getId() + " is not written so");
        }
        ProbeOutcome outcome = new ProbeOutcome();
        outcome.setSpecId(spec.getId());
        outcome.setProvider(spec.getProviderKey());
        outcome.setProbedAt(Instant.now());
        long start = System.currentTimeMillis();
        ProbeCall call = new ProbeCall(Job.workflow("catalog-discovery", "catalog-ping"), provider, spec,
                Depth.IMMEDIATE, PING_OUTPUT_BUDGET, PING_PROMPT, PING_CAP);
        call.setToolAddedAfterTheAnswer(TOOL_OF_THE_PING_FROM_THE_START, TOOL_ADDED_BY_THE_PING, PING_PROMPT);
        run(call, outcome, PING_CAP);
        outcome.setLatencyMs(System.currentTimeMillis() - start);
        return outcome;
    }

    /** The ping under a cap of the caller's. Package-private so a test can observe the timeout without waiting two minutes. */
    static ProbeOutcome ping(ClientProvider<?> provider, ModelSpec spec, Duration cap) {
        ProbeOutcome outcome = new ProbeOutcome();
        outcome.setSpecId(spec.getId());
        outcome.setProvider(spec.getProviderKey());
        outcome.setProbedAt(Instant.now());
        long start = System.currentTimeMillis();
        if (spec.isEmbeddings() || spec.isDecision()) {
            pingClient(provider, spec, outcome, cap);
        }
        else {
            pingModel(provider, spec, outcome, cap, Depth.IMMEDIATE);
        }
        outcome.setLatencyMs(System.currentTimeMillis() - start);
        return outcome;
    }

    /** A chat entry's ping: one {@link ProbeCall}, its answer harvested or its failure classified. */
    private static void pingModel(ClientProvider<?> provider, ModelSpec spec, ProbeOutcome outcome, Duration cap, Depth depth) {
        ProbeCall call = new ProbeCall(Job.workflow("catalog-discovery", "catalog-ping"), provider, spec,
                depth, PING_OUTPUT_BUDGET, depth == Depth.IMMEDIATE ? PING_PROMPT : THINKING_PROMPT, cap);
        run(call, outcome, cap);
    }

    /** Runs a probe call to its end and writes what happened into the outcome: its answer harvested or its failure classified. */
    private static void run(ProbeCall call, ProbeOutcome outcome, Duration cap) {
        JobHandle<String> handle = JobDispatcher.getInstance().submit(call);
        try {
            handle.get();
            harvest(outcome, call.response());
        }
        catch (ExecutionException e) {
            Throwable cause = e.getCause() != null ? e.getCause() : e;
            outcome.setStatus(ProbeOutcome.Status.FAILED);
            // the job's state says it timed out, whatever the interrupted call surfaced as
            if (handle.getContext().getState() == JobState.TIMED_OUT) {
                outcome.setClassification(ProbeOutcome.Classification.AVAILABILITY);
                outcome.setErrorClass(TimeoutException.class.getSimpleName());
                outcome.setErrorMessage("no answer within " + cap.toSeconds() + "s");
                return;
            }
            Throwable significant = significant(cause);
            outcome.setClassification(classify(significant));
            outcome.setErrorClass(significant.getClass().getSimpleName());
            outcome.setErrorMessage(describe(cause));
        }
        catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            outcome.setStatus(ProbeOutcome.Status.FAILED);
            outcome.setClassification(ProbeOutcome.Classification.OTHER);
            outcome.setErrorClass(e.getClass().getSimpleName());
            outcome.setErrorMessage("interrupted");
        }
    }

    /** An embeddings or decision entry's ping: its client called once under the cap. */
    private static void pingClient(ClientProvider<?> provider, ModelSpec spec, ProbeOutcome outcome, Duration cap) {
        try (ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor()) {
            Future<?> call = executor.submit(() -> {
                call(provider, spec, outcome);
                return null;
            });
            try {
                call.get(cap.toMillis(), TimeUnit.MILLISECONDS);
            }
            catch (TimeoutException e) {
                call.cancel(true);
                outcome.setStatus(ProbeOutcome.Status.FAILED);
                outcome.setClassification(ProbeOutcome.Classification.AVAILABILITY);
                outcome.setErrorClass(e.getClass().getSimpleName());
                outcome.setErrorMessage("no answer within " + cap.toSeconds() + "s");
            }
            catch (ExecutionException e) {
                Throwable cause = e.getCause() != null ? e.getCause() : e;
                Throwable significant = significant(cause);
                outcome.setStatus(ProbeOutcome.Status.FAILED);
                outcome.setClassification(classify(significant));
                outcome.setErrorClass(significant.getClass().getSimpleName());
                outcome.setErrorMessage(describe(cause));
            }
            catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                outcome.setStatus(ProbeOutcome.Status.FAILED);
                outcome.setClassification(ProbeOutcome.Classification.OTHER);
                outcome.setErrorClass(e.getClass().getSimpleName());
                outcome.setErrorMessage("interrupted");
            }
        }
    }

    /**
     * A failure's whole account, outermost first: the framework's message, then each cause's
     * own words where they add something. A client composes its LLM-facing message from what
     * the process knows (the status, the model) and leaves the provider's body in the cause; a
     * discovery report is read by a person deciding what to do about the entry, and the body
     * is the part that tells them.
     */
    static String describe(Throwable failure) {
        StringBuilder sb = new StringBuilder();
        String last = null;
        for (Throwable current = failure; current != null; current = current.getCause()) {
            String message = current.getMessage();
            if (message == null || message.isBlank() || message.equals(last) || (last != null && last.contains(message))) {
                continue;
            }
            if (!sb.isEmpty()) {
                sb.append(" <- ").append(current.getClass().getSimpleName()).append(": ");
            }
            sb.append(message);
            last = message;
        }
        return sb.isEmpty() ? failure.getClass().getSimpleName() : sb.toString();
    }

    private static void call(ClientProvider<?> provider, ModelSpec spec, ProbeOutcome outcome) throws Exception {
        Client client = provider.createClient(spec);
        if (spec.isEmbeddings()) {
            if (!(client instanceof EmbeddingsClient embeddings)) {
                throw new UncorrectableRuntimeLLMException("Provider '" + spec.getProviderKey()
                        + "' built " + client.getClass().getSimpleName() + " for embeddings entry " + spec.getId());
            }
            harvest(outcome, embeddings.embed("ping", EmbeddingPurpose.QUERY));
            return;
        }
        if (!(client instanceof DecisionClient decision)) {
            throw new UncorrectableRuntimeLLMException("Provider '" + spec.getProviderKey()
                    + "' built " + client.getClass().getSimpleName() + " for decision entry " + spec.getId());
        }
        LinkedHashMap<String, Question> questions = new LinkedHashMap<>();
        questions.put("ping", new Noul("Is this a ping?", null, null));
        DecisionResponse response = decision.decide(new DecisionRequest("ping", questions));
        outcome.setStatus(response.isSuccessful() ? ProbeOutcome.Status.OK : ProbeOutcome.Status.FAILED);
        outcome.setServedModelId(response.getServedModelId());
        outcome.setProviderRequestId(response.getProviderRequestId());
        if (response.getUsage() != null && response.getUsage().inputTokens() != null) {
            outcome.setInputTokens(Long.valueOf(response.getUsage().inputTokens()));
        }
    }

    /**
     * A ping's response onto its outcome: success or a failure classified OTHER, and every fact
     * the response carries, the served model, the request id, the headers verbatim, the usage,
     * the stop reason and the rate limits the provider reported. The platform's scheduled probe
     * reads its responses the same way.
     */
    public static void harvest(ProbeOutcome outcome, LLMResponse<?> response) {
        if (response.isSuccessful()) {
            outcome.setStatus(ProbeOutcome.Status.OK);
        }
        else {
            outcome.setStatus(ProbeOutcome.Status.FAILED);
            outcome.setClassification(ProbeOutcome.Classification.OTHER);
            outcome.setErrorClass(response.getLastError() != null ? response.getLastError().getClass().getSimpleName() : null);
            outcome.setErrorMessage(response.getReasonForFailure());
        }
        outcome.setServedModelId(response.getServedModelId());
        outcome.setProviderRequestId(response.getProviderRequestId());
        outcome.setHeaders(response.getProviderHeaders());
        // the model reasoned when its message carries a thinking block or its provider says so
        boolean thinkingBlock = response.getResponseMessage() != null && response.getResponseMessage().hasContentBlocks()
                && response.getResponseMessage().getContentBlocks().stream()
                        .anyMatch(b -> b instanceof ContentBlocks.ThinkingBlock || b instanceof ContentBlocks.RedactedThinkingBlock);
        outcome.setReasoned(thinkingBlock || Boolean.TRUE.equals(response.getReasoned()));
        TokenLedger usage = response.getUsage();
        if (usage != null && usage.inputTokens() != null) {
            outcome.setInputTokens(usage.inputTokens().longValue());
        }
        if (usage != null && usage.outputTokens() != null) {
            outcome.setOutputTokens(usage.outputTokens().longValue());
        }
        if (response.getStopReason() != null) {
            outcome.setStopReason(response.getStopReason().name());
        }
        RateLimitInfo limits = response.getRateLimitInfo();
        if (limits != null) {
            if (limits.getTokensLimit() != null) {
                outcome.setObservedTokensLimit(limits.getTokensLimit().longValue());
            }
            if (limits.getRequestsLimit() != null) {
                outcome.setObservedRequestsLimit(limits.getRequestsLimit().longValue());
            }
        }
    }

    /**
     * Availability-shaped failures mean "down"; a rate limit and an overload both mean "busy",
     * the model answering that it has no capacity for this call, and a rejected credential
     * means "the configuration is wrong" - each is reported as such, never as the model
     * being unavailable. The failure is judged by the first exception in its cause chain that
     * says one of these, so a signal the dispatcher wrapped on its way out is read as itself.
     */
    public static ProbeOutcome.Classification classify(Throwable failure) {
        for (Throwable current = failure; current != null; current = current.getCause()) {
            ProbeOutcome.Classification classification = classifyOne(current);
            if (classification != ProbeOutcome.Classification.OTHER) {
                return classification;
            }
        }
        return ProbeOutcome.Classification.OTHER;
    }

    /** The exception a failure is reported as: the first in its cause chain that classifies, else the outermost. */
    static Throwable significant(Throwable failure) {
        for (Throwable current = failure; current != null; current = current.getCause()) {
            if (classifyOne(current) != ProbeOutcome.Classification.OTHER) {
                return current;
            }
        }
        return failure;
    }

    private static ProbeOutcome.Classification classifyOne(Throwable e) {
        return switch (e) {
            case RateLimitRetryException rateLimited -> ProbeOutcome.Classification.THROTTLE;
            case OverloadRetryException overloaded -> ProbeOutcome.Classification.THROTTLE;
            case TransientErrorRetryException transientError -> ProbeOutcome.Classification.AVAILABILITY;
            case UnauthorizedException unauthorized -> ProbeOutcome.Classification.AUTH;
            case ExternalServiceException external -> ProbeOutcome.Classification.AVAILABILITY;
            case ResourceNotFoundException notFound -> ProbeOutcome.Classification.AVAILABILITY;
            default -> ProbeOutcome.Classification.OTHER;
        };
    }

}
