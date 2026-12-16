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
import ai.redouble.nucleo.spring.*;
import ai.redouble.nucleo.tools.benchmark.*;
import org.springframework.http.*;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.*;
import org.springframework.web.servlet.mvc.method.annotation.*;
import tools.jackson.databind.*;

import java.io.*;
import java.net.*;
import java.security.*;
import java.util.*;
import java.util.function.*;

/**
 * The doors of the concepts demo, one per concept, each running a run of the examples' code
 * and streaming it as it happens, one JSON line per event of the run and of every job under
 * it, through the demo engine's {@link AgentTrace} (or its {@link BenchmarkRace} for the
 * benchmark). The page at {@code /} ({@code concepts.html}) draws each stream in its section.
 *
 * @author Andrey Santrosyan
 * @since 0.1.6 (2026-11-30)
 */
@RestController
public class ConceptsController {
    private final NucleoRuntime runtime;
    private final DemoCatalog catalog;
    private final DemoCorpus corpus;
    /** Boot's own mapper, so a streamed run's lines have the shape the same objects have on the wire. */
    private final ObjectMapper json;

    public ConceptsController(NucleoRuntime runtime, DemoCatalog catalog, DemoCorpus corpus, ObjectMapper json) {
        this.runtime = runtime;
        this.catalog = catalog;
        this.corpus = corpus;
        this.json = json;
    }

    /** The concepts page; the engine's own page stays at {@code /index.html}, which this demo does not link. */
    @GetMapping("/")
    public ResponseEntity<Void> page() {
        return redirect("/concepts.html");
    }

    /** The documentation site the engine carries, at its front page. */
    @GetMapping("/docs")
    public ResponseEntity<Void> docs() {
        return redirect("/docs/index.html");
    }

    /** What this process can do: the providers and their credentials, the catalog and who serves each grade. */
    @GetMapping("/status")
    public RuntimeStatus status() {
        return DemoApi.status(catalog, corpus, id -> false);
    }

    /**
     * Scope: the reply to customer Smith's email, from the examples' workflow scope, written as
     * customer support, who may read every customer's orders. Unbound, or bound to Smith.
     */
    @PostMapping(value = "/scope", produces = MediaType.APPLICATION_NDJSON_VALUE)
    public ResponseBodyEmitter scope(@RequestBody ScopeRun input) {
        if (input.bound() == null) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "bound: true to bind the reply to customer Smith, false to run it unbound");
        }
        if (input.email() == null || input.email().isBlank()) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "email: the email from Smith to answer");
        }
        Identifiable workflow = Job.workflow(OrderHistoryTool.SUPPORT, "email-reply");
        ReplyAgent agent = input.bound() ? new BoundReplyAgent(workflow, "Smith") : new ReplyAgent(workflow);
        agent.setInput(new CustomerEmail(input.email()));
        return stream(workflow, agent, "scope");
    }

    /**
     * Artifacts, by copy: the examples' one model call that reads a customer's orders as text and
     * writes the ones the question asks for back out itself.
     */
    @PostMapping(value = "/artifacts/copy", produces = MediaType.APPLICATION_NDJSON_VALUE)
    public ResponseBodyEmitter artifactsByCopy(@RequestBody CustomerQuestionRun input, Principal principal) {
        if (input.customerId() == null || input.customerId().isBlank()) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "customerId: the customer whose orders to list, like C-400");
        }
        if (input.question() == null || input.question().isBlank()) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "question: which orders to pass on");
        }
        Identifiable workflow = Job.workflow(user(principal), "artifacts-copy");
        PassByCopyDoer doer = new PassByCopyDoer(workflow);
        doer.setInput(new CustomerQuestion(input.customerId(), input.question()));
        return stream(workflow, doer, "artifacts-copy");
    }

    /**
     * Artifacts, by handoff: the examples' handoff agent hands the orders the question asks for
     * to the delay-notice agent by reference. Every model turn's line carries the request as it
     * was sent, so the page shows what the notice agent's model was given, from the runtime's own
     * record of it.
     */
    @PostMapping(value = "/artifacts/handoff", produces = MediaType.APPLICATION_NDJSON_VALUE)
    public ResponseBodyEmitter artifactsByHandoff(@RequestBody QueryRun input, Principal principal) {
        Identifiable workflow = Job.workflow(user(principal), "artifacts-handoff");
        HandoffAgent agent = new HandoffAgent(workflow);
        agent.setInput(new OrderQuestion(query(input)));
        return stream(workflow, agent, "artifacts-handoff", true, false);
    }

    /**
     * Exceptions: one question that meets a malformed number, a missing order and a broken service.
     * A failed call's line carries the stack trace, so the page sets the log beside what the model read.
     */
    @PostMapping(value = "/exceptions", produces = MediaType.APPLICATION_NDJSON_VALUE)
    public ResponseBodyEmitter exceptions(@RequestBody QueryRun input, Principal principal) {
        Identifiable workflow = Job.workflow(user(principal), "exceptions");
        ShipmentAgent agent = new ShipmentAgent(workflow);
        agent.setInput(new OrderQuestion(query(input)));
        return stream(workflow, agent, "exceptions", false, true);
    }

    /** The batch both sides of the admission section run and the two limits they run it under, so the page draws its board and gauges before it starts. */
    @GetMapping("/admission/batch")
    public AdmissionSetup admissionBatch() {
        return new AdmissionSetup(CallBatch.demo().getItems(), FakeModel.TOKENS_PER_MINUTE, BatchConnections.CAPACITY);
    }

    /** Admission: the batch submitted at once against a fake model's tokens per minute, each call reserved before it is sent. */
    @PostMapping(value = "/admission", produces = MediaType.APPLICATION_NDJSON_VALUE)
    public ResponseBodyEmitter admission(Principal principal) {
        Identifiable workflow = Job.workflow(user(principal), "admission");
        AdmissionDrill drill = new AdmissionDrill(workflow);
        drill.setInput(CallBatch.demo());
        return stream(workflow, drill, "admission");
    }

    /** The same batch the usual way: sent at once from a pool of threads, or from virtual threads, and retried on a 429. */
    @PostMapping(value = "/admission/retry", produces = MediaType.APPLICATION_NDJSON_VALUE)
    public ResponseBodyEmitter admissionByRetry(@RequestBody RetryInput input) {
        if (input.workers() != null && input.workers() < 1) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "workers: the size of the thread pool, at least 1, or null for virtual threads");
        }
        ResponseBodyEmitter emitter = new ResponseBodyEmitter(0L);
        Consumer<String> sink = sink(emitter);
        new RetryRun(CallBatch.demo(), input.workers(), line -> sink.accept(json.writeValueAsString(line) + "\n"), emitter::complete).start();
        return emitter;
    }

    /**
     * The catalog ids of the models a benchmark races now: every model of every grade this
     * deployment can call, the same list {@link #benchmark} hands the race.
     */
    @GetMapping("/benchmark/models")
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
    @PostMapping(value = "/benchmark", produces = MediaType.APPLICATION_NDJSON_VALUE)
    public ResponseBodyEmitter benchmark(@RequestBody BenchmarkRun input, Principal principal) {
        if (input.query() == null || input.query().isBlank()) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "A question to race the agent on");
        }
        if (input.runs() == null || input.runs() < 1) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "runs: how many times each model answers, at least 1");
        }
        List<ModelSpec> raced = DemoBenchmark.everyRung();
        // known before a byte is sent: refuse with a status instead of opening a stream that can only fail
        if (raced.isEmpty()) {
            throw new ResponseStatusException(HttpStatus.INTERNAL_SERVER_ERROR,
                    "No model to race: a benchmark needs at least one open entry whose provider is configured; export a provider's credential and run the discovery");
        }
        Identifiable workflow = Job.workflow(user(principal), "benchmark");
        Benchmark<OrderQuestion, OrderAnswer> benchmark = new Benchmark<>(workflow, () -> new OrderAgent(workflow), input.runs());
        benchmark.setCandidates(raced);
        benchmark.setInput(new OrderQuestion(input.query()));
        ResponseBodyEmitter emitter = new ResponseBodyEmitter(0L);
        BenchmarkRace race = new BenchmarkRace(json::writeValueAsString, workflow.getWorkflowId(), benchmark.getId(), sink(emitter), emitter::complete);
        race.start(runtime.dispatcher(), benchmark, raced, input.runs());
        return emitter;
    }

    /** One run streamed through the engine's trace, ending with the run's answer or its failure. */
    private ResponseBodyEmitter stream(Identifiable workflow, Job<?> root, String name) {
        return stream(workflow, root, name, false, false);
    }

    /**
     * One run streamed through the engine's trace; with {@code requests}, every model turn carries
     * the request as sent, and with {@code stackTraces}, every failed job its exception's stack trace.
     */
    private ResponseBodyEmitter stream(Identifiable workflow, Job<?> root, String name, boolean requests, boolean stackTraces) {
        ResponseBodyEmitter emitter = new ResponseBodyEmitter(0L);
        AgentTrace trace = new AgentTrace(json::writeValueAsString, workflow.getWorkflowId(), root.getId(), sink(emitter), emitter::complete);
        trace.setIncludeRequests(requests);
        trace.setIncludeStackTraces(stackTraces);
        RunStream.start(runtime.dispatcher(), root, trace, name);
        return emitter;
    }

    private static Consumer<String> sink(ResponseBodyEmitter emitter) {
        return line -> {
            try {
                emitter.send(line, MediaType.APPLICATION_NDJSON);
            }
            catch (IOException e) {
                throw new UncheckedIOException(e);
            }
        };
    }

    private static String query(QueryRun input) {
        if (input.query() == null || input.query().isBlank()) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "A question to run the agent on");
        }
        return input.query();
    }

    private static ResponseEntity<Void> redirect(String path) {
        HttpHeaders headers = new HttpHeaders();
        headers.setLocation(URI.create(path));
        return new ResponseEntity<>(headers, HttpStatus.FOUND);
    }

    /**
     * The workflow's owner is the caller. This process has no login, so the container hands
     * it no principal; a host with one puts its authenticated user here and never a constant.
     */
    private static String user(Principal principal) {
        return principal != null ? principal.getName() : "anonymous";
    }

    public record ScopeRun(Boolean bound, String email) {}

    public record QueryRun(String query) {}

    public record CustomerQuestionRun(String customerId, String question) {}

    public record RetryInput(Integer workers) {}

    public record AdmissionSetup(List<BatchItem> items, int tokensPerMinute, int connections) {}

    public record BenchmarkRun(String query, Integer runs) {}
}
