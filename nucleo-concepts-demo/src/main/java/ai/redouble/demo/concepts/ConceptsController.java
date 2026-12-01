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

    /** Artifacts: the examples' selecting agent, answering with references to the tool's own records. */
    @PostMapping(value = "/artifacts", produces = MediaType.APPLICATION_NDJSON_VALUE)
    public ResponseBodyEmitter artifacts(@RequestBody QueryRun input, Principal principal) {
        Identifiable workflow = Job.workflow(user(principal), "artifacts");
        SelectingAgent agent = new SelectingAgent(workflow);
        agent.setInput(new OrderQuestion(query(input)));
        return stream(workflow, agent, "artifacts");
    }

    /** Exceptions: one question that meets a malformed number, a missing order and a broken service. */
    @PostMapping(value = "/exceptions", produces = MediaType.APPLICATION_NDJSON_VALUE)
    public ResponseBodyEmitter exceptions(@RequestBody QueryRun input, Principal principal) {
        Identifiable workflow = Job.workflow(user(principal), "exceptions");
        ShipmentAgent agent = new ShipmentAgent(workflow);
        agent.setInput(new OrderQuestion(query(input)));
        return stream(workflow, agent, "exceptions");
    }

    /** Admission: a batch of postings submitted at once against a small pool and a small rate; no model. */
    @PostMapping(value = "/admission", produces = MediaType.APPLICATION_NDJSON_VALUE)
    public ResponseBodyEmitter admission(@RequestBody DrillRun input, Principal principal) {
        if (input.entries() == null || input.entries() < 1) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "entries: how many postings to submit at once, at least 1");
        }
        Identifiable workflow = Job.workflow(user(principal), "admission");
        LedgerDrill drill = new LedgerDrill(workflow);
        LedgerBatch batch = new LedgerBatch();
        batch.setEntries(input.entries());
        drill.setInput(batch);
        return stream(workflow, drill, "admission");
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
        ResponseBodyEmitter emitter = new ResponseBodyEmitter(0L);
        AgentTrace trace = new AgentTrace(json::writeValueAsString, workflow.getWorkflowId(), root.getId(), sink(emitter), emitter::complete);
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

    public record DrillRun(Long entries) {}

    public record BenchmarkRun(String query, Integer runs) {}
}
