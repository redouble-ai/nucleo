/*
 * Copyright 2024-present Redouble AI, Inc. Authors
 *
 * Licensed under the Apache-2.0 license (https://www.apache.org/licenses/LICENSE-2.0).
 */

package ai.redouble.demo.concepts;

import ai.redouble.demo.*;
import ai.redouble.examples.agent.*;
import ai.redouble.examples.artifacts.*;
import ai.redouble.examples.workflowscope.*;
import ai.redouble.nucleo.harness.*;
import ai.redouble.nucleo.harness.models.*;
import ai.redouble.nucleo.tools.benchmark.*;

import java.util.*;

/**
 * The runs behind the concepts page ({@code concepts.html}), one per concept, each running the
 * examples' code and streaming it as it happens through the demo engine's {@link AgentTrace}, or
 * its {@link BenchmarkRace} for the benchmark. Every host serves the page over this one class and
 * adds only its framework's routes, so a section does the same thing wherever it runs.
 *
 * <p>A request a run cannot serve is refused before it starts: an {@link IllegalArgumentException}
 * names what is wrong with the request, an {@link IllegalStateException} what the deployment lacks.
 *
 * @author Andrey Santrosyan
 * @since 0.1.7 (2026-12-16)
 */
public class ConceptRuns {
    private final String setupPage;

    /**
     * @param setupPage where in this application a person sets up a credential and a catalog, as the
     *                  concepts page links to it; null in an application that has no such page
     */
    public ConceptRuns(String setupPage) {
        this.setupPage = setupPage;
    }

    /** Where the page sends a person whose models are not set up yet. */
    public Setup setup() {
        return new Setup(setupPage);
    }

    /**
     * Scope: the reply to customer Smith's email, from the examples' workflow scope, written as
     * customer support, who may read every customer's orders. Unbound, or bound to Smith.
     */
    public RunLines scope(ScopeRun input) {
        if (input.bound() == null) {
            throw new IllegalArgumentException("bound: true to bind the reply to customer Smith, false to run it unbound");
        }
        if (input.email() == null || input.email().isBlank()) {
            throw new IllegalArgumentException("email: the email from Smith to answer");
        }
        Identifiable workflow = Job.workflow(OrderHistoryTool.SUPPORT, "email-reply");
        ReplyAgent agent = input.bound() ? new BoundReplyAgent(workflow, "Smith") : new ReplyAgent(workflow);
        agent.setInput(new CustomerEmail(input.email()));
        return traced(workflow, agent, "scope", false, false);
    }

    /**
     * Artifacts, by copy: the examples' one model call that reads a customer's orders as text and
     * writes the ones the question asks for back out itself.
     */
    public RunLines artifactsByCopy(CustomerQuestionRun input, String userId) {
        if (input.customerId() == null || input.customerId().isBlank()) {
            throw new IllegalArgumentException("customerId: the customer whose orders to list, like C-400");
        }
        if (input.question() == null || input.question().isBlank()) {
            throw new IllegalArgumentException("question: which orders to pass on");
        }
        Identifiable workflow = Job.workflow(userId, "artifacts-copy");
        PassByCopyDoer doer = new PassByCopyDoer(workflow);
        doer.setInput(new CustomerQuestion(input.customerId(), input.question()));
        return traced(workflow, doer, "artifacts-copy", false, false);
    }

    /**
     * Artifacts, by handoff: the examples' handoff agent hands the orders the question asks for
     * to the delay-notice agent by reference. Every model turn's line carries the request as it
     * was sent, so the page shows what the notice agent's model was given, from the runtime's own
     * record of it.
     */
    public RunLines artifactsByHandoff(QueryRun input, String userId) {
        Identifiable workflow = Job.workflow(userId, "artifacts-handoff");
        HandoffAgent agent = new HandoffAgent(workflow);
        agent.setInput(new OrderQuestion(query(input)));
        return traced(workflow, agent, "artifacts-handoff", true, false);
    }

    /**
     * Exceptions: one question that meets a malformed number, a missing order and a broken service.
     * A failed call's line carries the stack trace, so the page sets the log beside what the model read.
     */
    public RunLines exceptions(QueryRun input, String userId) {
        Identifiable workflow = Job.workflow(userId, "exceptions");
        ShipmentAgent agent = new ShipmentAgent(workflow);
        agent.setInput(new OrderQuestion(query(input)));
        return traced(workflow, agent, "exceptions", false, true);
    }

    /** The batch both sides of the admission section run and the model's limit, so the page draws its board and gauges before it starts. */
    public AdmissionSetup admissionSetup() {
        return new AdmissionSetup(CallBatch.demo().getItems(), FakeModel.TOKENS_PER_MINUTE);
    }

    /** Admission: the batch submitted at once against a fake model's tokens per minute, each call reserved before it is sent. */
    public RunLines admission(String userId) {
        Identifiable workflow = Job.workflow(userId, "admission");
        AdmissionDrill drill = new AdmissionDrill(workflow);
        drill.setInput(CallBatch.demo());
        return traced(workflow, drill, "admission", false, false);
    }

    /** The same batch the usual way: sent at once from a pool of threads, or from virtual threads, and retried on a 429. */
    public RunLines admissionByRetry(RetryInput input) {
        if (input.workers() != null && input.workers() < 1) {
            throw new IllegalArgumentException("workers: the size of the thread pool, at least 1, or null for virtual threads");
        }
        return (dispatcher, toJson, line, onEnd) ->
                new RetryRun(CallBatch.demo(), input.workers(), values -> line.accept(toJson.apply(values) + "\n"), onEnd).start();
    }

    /**
     * The catalog ids of the models a benchmark races now: every model of every grade this
     * deployment can call, the same list {@link #benchmark} hands the race.
     */
    public List<String> benchmarkModels() {
        List<String> ids = new ArrayList<>();
        for (ModelSpec spec : DemoBenchmark.everyRung()) {
            ids.add(spec.getId());
        }
        return ids;
    }

    /**
     * Benchmark: the examples' order agent raced on every model of every grade this deployment
     * can call, {@code runs} times each, judged blind by the strongest, as the engine's race
     * streams it.
     */
    public RunLines benchmark(BenchmarkRequest input, String userId) {
        if (input.query() == null || input.query().isBlank()) {
            throw new IllegalArgumentException("A question to race the agent on");
        }
        if (input.runs() == null || input.runs() < 1) {
            throw new IllegalArgumentException("runs: how many times each model answers, at least 1");
        }
        List<ModelSpec> raced = DemoBenchmark.everyRung();
        if (raced.isEmpty()) {
            throw new IllegalStateException("No model to race: a benchmark needs at least one open entry whose provider is configured;"
                    + " provide a provider's credential and run the discovery");
        }
        Identifiable workflow = Job.workflow(userId, "benchmark");
        Benchmark<OrderQuestion, OrderAnswer> benchmark = new Benchmark<>(workflow, () -> new RacedOrderAgent(workflow), input.runs());
        benchmark.setCandidates(raced);
        benchmark.setInput(new OrderQuestion(input.query()));
        return (dispatcher, toJson, line, onEnd) ->
                new BenchmarkRace(toJson, workflow.getWorkflowId(), benchmark.getId(), line, onEnd).start(dispatcher, benchmark, raced, input.runs());
    }

    /**
     * One run streamed through the engine's trace, ending with the run's answer or its failure;
     * with {@code requests}, every model turn carries the request as sent, and with
     * {@code stackTraces}, every failed job its exception's stack trace.
     */
    private static RunLines traced(Identifiable workflow, Job<?> root, String name, boolean requests, boolean stackTraces) {
        return (dispatcher, toJson, line, onEnd) -> {
            AgentTrace trace = new AgentTrace(toJson, workflow.getWorkflowId(), root.getId(), line, onEnd);
            trace.setIncludeRequests(requests);
            trace.setIncludeStackTraces(stackTraces);
            RunStream.start(dispatcher, root, trace, name);
        };
    }

    private static String query(QueryRun input) {
        if (input.query() == null || input.query().isBlank()) {
            throw new IllegalArgumentException("A question to run the agent on");
        }
        return input.query();
    }

    /** {@code setupPage} is null in an application that has no page to set models up on. */
    public record Setup(String setupPage) {}

    public record ScopeRun(Boolean bound, String email) {}

    public record QueryRun(String query) {}

    public record CustomerQuestionRun(String customerId, String question) {}

    public record RetryInput(Integer workers) {}

    public record AdmissionSetup(List<BatchItem> items, int tokensPerMinute) {}
}
