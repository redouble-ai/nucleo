/*
 * Copyright 2024-present Redouble AI, Inc. Authors
 *
 * Licensed under the Apache-2.0 license (https://www.apache.org/licenses/LICENSE-2.0).
 */

package ai.redouble.nucleo.harness.models.discovery;

import ai.redouble.nucleo.harness.*;
import ai.redouble.nucleo.harness.admission.*;
import ai.redouble.nucleo.harness.conversation.*;
import ai.redouble.nucleo.harness.conversation.ContentBlocks.*;
import ai.redouble.nucleo.harness.decision.*;
import ai.redouble.nucleo.harness.errors.*;
import ai.redouble.nucleo.harness.errors.retry.*;
import ai.redouble.nucleo.harness.llm.*;
import ai.redouble.nucleo.harness.llm.encode.*;
import ai.redouble.nucleo.harness.models.*;
import org.junit.jupiter.api.*;

import java.time.*;
import java.util.*;

import static org.junit.jupiter.api.Assertions.*;

/**
 * A chat entry's ping runs as a {@link ProbeCall} through the dispatcher, at IMMEDIATE depth
 * with the 2048-token headroom and the two-minute cap as its timeout: a reachable entry's
 * answer is harvested onto the outcome with the provider's envelope, an entry that cannot
 * answer within the cap is down, and a failing one is a FAILED outcome classified by the
 * signal the provider raised, read through the dispatcher's wrapping, with no retry spent on
 * it. The client is the entry's provider's own, built for the call and closed after it. An
 * embeddings or a decision entry, whose client is not a conversation, is called once straight
 * from its client under the same cap, and its failure is classified and reported by the first
 * signal in its cause chain exactly as a chat entry's is. A ping interrupted while it waits is
 * a FAILED outcome classified OTHER, and the interrupt is raised again. The ping that sends a
 * system message between the turns is two calls on one client, the second with a tool
 * declared after the first answer, and a model's refusal of it is a FAILED outcome that
 * carries the provider's words.
 *
 * @author Andrey Santrosyan
 * @since 0.1 (2026-10-13)
 */
class CatalogPingProbeTest {

    @BeforeAll
    static void boot() {
        JobDispatcher.getInstance().start();
    }

    /** An embeddings client that embeds, raises the given failure, or sleeps past any cap. */
    static final class StubEmbeddings implements EmbeddingsClient {
        private ModelSpec model;
        private final boolean sleeps;
        private final RuntimeException failure;
        int calls;

        StubEmbeddings(ModelSpec model, boolean sleeps) {
            this(model, sleeps, null);
        }

        StubEmbeddings(ModelSpec model, boolean sleeps, RuntimeException failure) {
            this.model = model;
            this.sleeps = sleeps;
            this.failure = failure;
        }

        @Override
        public EmbeddingsResponse embed(String input, EmbeddingPurpose purpose) throws InterruptedException {
            calls++;
            if (sleeps) {
                Thread.sleep(Duration.ofSeconds(30));
            }
            if (failure != null) {
                throw failure;
            }
            EmbeddingsResponse response = new EmbeddingsResponse(model, purpose);
            response.setVector(new float[] {0.1f, 0.2f});
            response.setProviderHeaders(Map.of("x-ratelimit-limit-tokens", "120000"));
            response.setRateLimitInfo(new RateLimitInfo(model.getId(), 120000, 119999, null, 720, 719, null, false));
            response.setSuccessful(true);
            return response;
        }

        @Override
        public ModelSpec getModel() {
            return model;
        }

        @Override
        public void setModel(ModelSpec model) {
            this.model = model;
        }

        @Override
        public String providerRequestId(Exception failure) {
            return null;
        }
    }

    /** A decision client that answers the ping's one question. */
    static final class StubDecision implements DecisionClient {
        private ModelSpec model;
        int calls;

        StubDecision(ModelSpec model) {
            this.model = model;
        }

        @Override
        public DecisionResponse decide(DecisionRequest request) {
            calls++;
            DecisionResponse response = new DecisionResponse(model, request);
            response.setSuccessful(true);
            response.setServedModelId("served-" + model.getId());
            return response;
        }

        @Override
        public ModelSpec getModel() {
            return model;
        }

        @Override
        public void setModel(ModelSpec model) {
            this.model = model;
        }

        @Override
        public String providerRequestId(Exception failure) {
            return null;
        }
    }

    @Test
    void anEmbeddingsEntryIsPingedStraightFromItsClient_underTheSameCap() {
        StandardModelSpec spec = entry("ping-embeddings");
        spec.setProviderKey("stub-embeddings");
        assertTrue(spec.isEmbeddings());
        StubEmbeddings embeddings = new StubEmbeddings(spec, false);
        ProbeOutcome outcome = CatalogPing.ping(new StubProvider(embeddings), spec);
        assertEquals(ProbeOutcome.Status.OK, outcome.getStatus(), "one embedding of one word, answered");
        assertEquals(1, embeddings.calls);
        assertEquals(120000L, outcome.getObservedTokensLimit(), "the limits the response states are recorded, as a chat ping's are");
        assertEquals(720L, outcome.getObservedRequestsLimit());
        assertEquals(Map.of("x-ratelimit-limit-tokens", "120000"), outcome.getHeaders(), "and its headers verbatim");
        StubEmbeddings slow = new StubEmbeddings(spec, true);
        ProbeOutcome late = CatalogPing.ping(new StubProvider(slow), spec, Duration.ofSeconds(1));
        assertEquals(ProbeOutcome.Status.FAILED, late.getStatus());
        assertEquals(ProbeOutcome.Classification.AVAILABILITY, late.getClassification(), "the cap applies to an embeddings entry too");
        assertEquals("no answer within 1s", late.getErrorMessage());
    }

    @Test
    void anEmbeddingsEntrysFailureIsReportedAsTheSignalInsideTheClientsWrapper() {
        StandardModelSpec spec = entry("ping-embeddings-refused");
        spec.setProviderKey("stub-embeddings");
        UnauthorizedException refused = new UnauthorizedException("stub", "invalid api key");
        StubEmbeddings failing = new StubEmbeddings(spec, false,
                new UncorrectableRuntimeLLMException("the embeddings endpoint answered HTTP 401", refused));
        ProbeOutcome outcome = CatalogPing.ping(new StubProvider(failing), spec);
        assertEquals(ProbeOutcome.Status.FAILED, outcome.getStatus());
        assertEquals(ProbeOutcome.Classification.AUTH, outcome.getClassification(), "a rejected credential is a config incident, read through the client's wrapper");
        assertEquals("UnauthorizedException", outcome.getErrorClass(), "reported as the signal, never as the wrapper");
        assertTrue(outcome.getErrorMessage().startsWith("the embeddings endpoint answered HTTP 401"), "the whole account, outermost first: " + outcome.getErrorMessage());
        assertEquals(1, failing.calls, "one call, no retry");
    }

    @Test
    void aDecisionEntryIsPingedStraightFromItsClient() {
        StandardModelSpec spec = entry("ping-decision");
        spec.setProviderKey("stub-decision");
        assertTrue(spec.isDecision());
        StubDecision decision = new StubDecision(spec);
        ProbeOutcome outcome = CatalogPing.ping(new StubProvider(decision), spec);
        assertEquals(ProbeOutcome.Status.OK, outcome.getStatus(), "one question, answered");
        assertEquals("served-ping-decision", outcome.getServedModelId(), "the served model rides the outcome");
        assertEquals(1, decision.calls);
    }

    /**
     * A client that answers once, raises the given signal on every call, or sleeps past any
     * cap; counts its calls and captures the job it was called from and what the call sent.
     */
    static final class ProviderClient extends AbstractLLMClient<String> {
        private final RuntimeException failure;
        private final boolean sleeps;
        int calls;
        boolean closed;
        Job<?> executing;
        Depth depth;
        OutputDeclaration output;
        String prompt;
        /** For each call, the names of the tools whose definitions the turn it sent carried. */
        final List<List<String>> toolsDefinedInTheTurn = new ArrayList<>();
        /** For each call, the names of the tools declared before the conversation's first call. */
        final List<List<String>> toolsFromTheStart = new ArrayList<>();
        /** Raised by a call whose turn carries a tool's definition, as a model that takes no tool addition refuses it. */
        RuntimeException failureOnALateTool;

        ProviderClient(ModelSpec model, RuntimeException failure) {
            this(model, failure, false);
        }

        ProviderClient(ModelSpec model, RuntimeException failure, boolean sleeps) {
            this.failure = failure;
            this.sleeps = sleeps;
            setModel(model);
        }

        @Override
        public APIDialect getDialect() {
            return APIDialect.BEDROCK_CONVERSE;
        }

        @Override
        protected TextWrapper<String> textWrapper() {
            return text -> text;
        }

        @Override
        protected <T> LLMResponse<T> doSingleResponse(LLMRequest<T> request, PreparedConversation prepared) {
            calls++;
            executing = JobContext.getCurrentExecution().getJob();
            depth = request.getContext().resolveDepth();
            output = request.getContext().getOutputDeclaration();
            prompt = request.getContext().getLastOutgoingMessage().getRawContent();
            List<String> defined = prepared.turns().getLast().contentBlocks().stream()
                    .filter(ToolDefinitionBlock.class::isInstance).map(block -> ((ToolDefinitionBlock) block).name()).toList();
            toolsDefinedInTheTurn.add(defined);
            toolsFromTheStart.add(prepared.toolDefinitions().stream().map(ToolDefinitionBlock::name).toList());
            if (failureOnALateTool != null && !defined.isEmpty()) {
                throw failureOnALateTool;
            }
            if (sleeps) {
                try {
                    Thread.sleep(Duration.ofSeconds(30));
                }
                catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw new IllegalStateException("interrupted while answering", e);
                }
            }
            if (failure != null) {
                throw failure;
            }
            LLMResponse<T> response = new LLMResponse<>(request);
            response.setStopReason(LLMStopReason.END_TURN);
            response.setServedModelId("served-" + getModel().getId());
            response.setProviderRequestId("req-1");
            response.setRateLimitInfo(new RateLimitInfo(getModel().getId(), 40000, 39990, null, 500, 499, null, false));
            response.getResponseMessage().overwriteRawContent("pong");
            return response;
        }

        @Override
        public void close() {
            closed = true;
        }

        @Override
        protected boolean is429Error(Exception e) {return false;}

        @Override
        protected boolean isServerError(Exception e) {return false;}

        @Override
        protected boolean isOverloadError(Exception e) {return false;}

        @Override
        protected RateLimitInfo extractRateLimitInfo(Exception e) {return null;}
    }

    static final class StubProvider implements ClientProvider<Client> {
        private final Client client;

        StubProvider(Client client) {
            this.client = client;
        }

        @Override
        public String key() {
            return "stub";
        }

        @Override
        public Client createClient(ModelSpec spec) {
            return client;
        }

        @Override
        public String credentialId() {
            return "stub-key";
        }

        @Override
        public String platform() {
            return "stub";
        }
    }

    private static StandardModelSpec entry(String id) {
        StandardModelSpec spec = new StandardModelSpec();
        spec.setId(id);
        spec.setIdentity(id);
        spec.setProviderKey("stub");
        spec.setWireModelId(id);
        spec.setGrade(Grade.SMALL);
        spec.setMaxContextTokens(100_000);
        spec.setMaxOutputTokens(8_000);
        spec.setTpm(1_000_000);
        spec.setRpm(10_000);
        return spec;
    }

    @Test
    void aReachableEntrysAnswerIsHarvestedWithTheProvidersEnvelope() {
        StandardModelSpec spec = entry("ping-reachable");
        ProviderClient client = new ProviderClient(spec, null);
        ProbeOutcome outcome = CatalogPing.ping(new StubProvider(client), spec);
        assertEquals(ProbeOutcome.Status.OK, outcome.getStatus(), "the entry answered");
        assertEquals("served-ping-reachable", outcome.getServedModelId(), "the served model rides the outcome");
        assertEquals("req-1", outcome.getProviderRequestId());
        assertEquals(40000L, outcome.getObservedTokensLimit(), "the account's limits ride the outcome");
        assertEquals(500L, outcome.getObservedRequestsLimit());
        assertEquals(1, client.calls, "one call");
        assertTrue(client.closed, "the client built for the call is closed after it");
        assertNotNull(outcome.getLatencyMs());
    }

    @Test
    void aChatPingIsAProbeCallAtImmediateDepth_withTheHeadroomAndTheTwoMinuteCap() {
        StandardModelSpec spec = entry("ping-shape");
        ProviderClient client = new ProviderClient(spec, null);
        CatalogPing.ping(new StubProvider(client), spec);
        assertTrue(client.executing instanceof ProbeCall, "a chat entry's ping is a probe call");
        assertSame(spec, ((ProbeCall) client.executing).pinnedModel(), "pinned to the entry under probe");
        assertEquals(0, client.executing.getUpstreamRetries(), "one call, no transparent retries");
        assertEquals(Duration.ofMinutes(2), CatalogPing.PING_CAP, "two minutes is the cap");
        assertEquals(CatalogPing.PING_CAP, client.executing.getTimeout(), "and the cap is the call's timeout");
        assertEquals(Depth.IMMEDIATE, client.depth, "a one-word answer needs no thinking");
        assertEquals(OutputDeclaration.of(CatalogPing.PING_OUTPUT_BUDGET), client.output, "headroom for a reasoning model's preamble");
        assertEquals(2048, CatalogPing.PING_OUTPUT_BUDGET);
        assertEquals(CatalogPing.PING_PROMPT, client.prompt, "the one-word prompt");
    }

    @Test
    void anEntryThatCannotAnswerWithinTheCapIsDown() {
        StandardModelSpec spec = entry("ping-slow");
        ProviderClient client = new ProviderClient(spec, null, true);
        ProbeOutcome outcome = CatalogPing.ping(new StubProvider(client), spec, Duration.ofSeconds(1));
        assertEquals(ProbeOutcome.Status.FAILED, outcome.getStatus());
        assertEquals(ProbeOutcome.Classification.AVAILABILITY, outcome.getClassification(), "a call that cannot answer within the cap IS the answer");
        assertEquals("TimeoutException", outcome.getErrorClass());
        assertEquals("no answer within 1s", outcome.getErrorMessage());
    }

    @Test
    void aPingInterruptedWhileItWaitsIsOther_andTheInterruptIsRaisedAgain() {
        StandardModelSpec spec = entry("ping-interrupted");
        ProviderClient client = new ProviderClient(spec, null, true);
        Thread.currentThread().interrupt();
        ProbeOutcome outcome;
        try {
            outcome = CatalogPing.ping(new StubProvider(client), spec, Duration.ofSeconds(1));
        }
        finally {
            assertTrue(Thread.interrupted(), "the interrupt is raised again for whoever owns the thread");
        }
        assertEquals(ProbeOutcome.Status.FAILED, outcome.getStatus());
        assertEquals(ProbeOutcome.Classification.OTHER, outcome.getClassification(), "an interruption says nothing about the entry");
        assertEquals("InterruptedException", outcome.getErrorClass());
        assertEquals("interrupted", outcome.getErrorMessage());
    }

    @Test
    void aSystemMessagePingIsTwoCallsOnOneClient_theSecondWithAToolDeclaredAfterTheFirstAnswer() {
        StandardModelSpec spec = entry("ping-system-message");
        spec.setSupportsConversationSystemMessages(true);
        ProviderClient client = new ProviderClient(spec, null);
        ProbeOutcome outcome = CatalogPing.systemMessagePing(new StubProvider(client), spec);
        assertEquals(ProbeOutcome.Status.OK, outcome.getStatus(), "both calls were answered");
        assertEquals(2, client.calls, "the plain ping, then the call that follows its answer");
        assertEquals(List.of(List.of(), List.of(CatalogPing.TOOL_ADDED_BY_THE_PING.name())), client.toolsDefinedInTheTurn,
                "the tool is declared after the first answer, so its definition stands in the second turn, where a client adds it inside the conversation");
        List<String> fromTheStart = List.of(CatalogPing.TOOL_OF_THE_PING_FROM_THE_START.name());
        assertEquals(List.of(fromTheStart, fromTheStart), client.toolsFromTheStart,
                "one tool is declared before the first call, because a provider refuses a request all of whose tools are added later");
        assertEquals(Depth.IMMEDIATE, client.depth, "no thinking is asked for");
        assertTrue(client.prompt.contains(CatalogPing.PING_PROMPT), "the second call asks the plain ping's question: " + client.prompt);
        assertTrue(client.closed, "the one client of the exchange is closed after it");
        StandardModelSpec plain = entry("ping-system-message-unwritten");
        assertThrows(IllegalArgumentException.class, () -> CatalogPing.systemMessagePing(new StubProvider(new ProviderClient(plain, null)), plain),
                "an entry read as one that takes no such message would be sent none, and the ping would prove nothing");
    }

    @Test
    void aSystemMessagePingTheModelRefusesIsAFailedOutcomeWithTheProvidersWords() {
        StandardModelSpec spec = entry("ping-system-message-refused");
        spec.setSupportsConversationSystemMessages(true);
        ProviderClient client = new ProviderClient(spec, null);
        client.failureOnALateTool = new UncorrectableRuntimeLLMException("400: tool_addition/tool_removal is not supported on this model");
        ProbeOutcome outcome = CatalogPing.systemMessagePing(new StubProvider(client), spec);
        assertEquals(ProbeOutcome.Status.FAILED, outcome.getStatus());
        assertEquals(ProbeOutcome.Classification.OTHER, outcome.getClassification(), "a refusal of the request itself");
        assertTrue(outcome.getErrorMessage().contains(CatalogDiscovery.SYSTEM_MESSAGE_REFUSALS.getFirst()), "the words the discovery reads: " + outcome.getErrorMessage());
        assertEquals(2, client.calls);
        assertTrue(client.closed);
    }

    @Test
    void aBusyEntryIsAFailedOutcomeClassifiedBusy_withNoRetrySpent() {
        StandardModelSpec spec = entry("ping-busy");
        ProviderClient client = new ProviderClient(spec,
                new RateLimitRetryException("429", null, 1, "rate limited", Duration.ofSeconds(5), null));
        ProbeOutcome outcome = CatalogPing.ping(new StubProvider(client), spec);
        assertEquals(ProbeOutcome.Status.FAILED, outcome.getStatus());
        assertEquals(ProbeOutcome.Classification.THROTTLE, outcome.getClassification(), "busy is not down, read through the dispatcher's wrapping");
        assertEquals("RateLimitRetryException", outcome.getErrorClass(), "reported as the signal the provider raised");
        assertTrue(outcome.getErrorMessage().contains("RateLimitRetryException"), "the account names the signal: " + outcome.getErrorMessage());
        assertEquals(1, client.calls, "a probe asks whether the call succeeds NOW: no transparent retry");
        assertTrue(client.closed, "the client is closed on failure too");
    }
}
