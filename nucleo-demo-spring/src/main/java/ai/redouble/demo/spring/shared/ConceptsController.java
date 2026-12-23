/*
 * Copyright 2024-present Redouble AI, Inc. Authors
 *
 * Licensed under the Apache-2.0 license (https://www.apache.org/licenses/LICENSE-2.0).
 */

package ai.redouble.demo.spring.shared;

import ai.redouble.demo.*;
import ai.redouble.demo.concepts.*;
import ai.redouble.demo.concepts.ConceptRuns.*;
import ai.redouble.nucleo.spring.*;
import org.springframework.http.*;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.servlet.mvc.method.annotation.*;
import tools.jackson.databind.*;

import java.net.*;
import java.security.*;
import java.util.*;
import java.util.function.*;

/**
 * The routes of the concepts page under Spring MVC, over the engine's {@link ConceptRuns}, and the
 * front door of the documentation the engine carries. Every Spring application of the demo serves
 * this one controller.
 *
 * @author Andrey Santrosyan
 * @since 0.1.7 (2026-12-16)
 */
@RestController
public class ConceptsController {
    private final NucleoRuntime runtime;
    private final ConceptRuns runs;
    /** Boot's own mapper, so a streamed run's lines have the shape the same objects have on the wire. */
    private final ObjectMapper json;

    public ConceptsController(NucleoRuntime runtime, ConceptRuns runs, ObjectMapper json) {
        this.runtime = runtime;
        this.runs = runs;
        this.json = json;
    }

    /**
     * The embedded documentation lives under {@code META-INF/resources/docs}, generated into
     * the engine jar from the reactor's own markdown at build time; static serving has no
     * directory index, so the bare path forwards to the site's front page.
     */
    @GetMapping("/docs")
    public ResponseEntity<Void> docs() {
        HttpHeaders headers = new HttpHeaders();
        headers.setLocation(URI.create("/docs/index.html"));
        return new ResponseEntity<>(headers, HttpStatus.FOUND);
    }

    @GetMapping("/concepts/setup")
    public Setup setup() {
        return runs.setup();
    }

    @PostMapping(value = "/concepts/scope", produces = MediaType.APPLICATION_NDJSON_VALUE)
    public ResponseBodyEmitter scope(@RequestBody ScopeRun input) {
        return stream(() -> runs.scope(input));
    }

    @PostMapping(value = "/concepts/artifacts/copy", produces = MediaType.APPLICATION_NDJSON_VALUE)
    public ResponseBodyEmitter artifactsByCopy(@RequestBody CustomerQuestionRun input, Principal principal) {
        return stream(() -> runs.artifactsByCopy(input, RunResponses.user(principal)));
    }

    @PostMapping(value = "/concepts/artifacts/handoff", produces = MediaType.APPLICATION_NDJSON_VALUE)
    public ResponseBodyEmitter artifactsByHandoff(@RequestBody QueryRun input, Principal principal) {
        return stream(() -> runs.artifactsByHandoff(input, RunResponses.user(principal)));
    }

    @PostMapping(value = "/concepts/exceptions", produces = MediaType.APPLICATION_NDJSON_VALUE)
    public ResponseBodyEmitter exceptions(@RequestBody QueryRun input, Principal principal) {
        return stream(() -> runs.exceptions(input, RunResponses.user(principal)));
    }

    @GetMapping("/concepts/admission/batch")
    public AdmissionSetup admissionSetup() {
        return runs.admissionSetup();
    }

    @PostMapping(value = "/concepts/admission", produces = MediaType.APPLICATION_NDJSON_VALUE)
    public ResponseBodyEmitter admission(Principal principal) {
        return stream(() -> runs.admission(RunResponses.user(principal)));
    }

    @PostMapping(value = "/concepts/admission/retry", produces = MediaType.APPLICATION_NDJSON_VALUE)
    public ResponseBodyEmitter admissionByRetry(@RequestBody RetryInput input) {
        return stream(() -> runs.admissionByRetry(input));
    }

    @GetMapping("/concepts/benchmark/models")
    public List<String> benchmarkModels() {
        return runs.benchmarkModels();
    }

    @PostMapping(value = "/concepts/benchmark", produces = MediaType.APPLICATION_NDJSON_VALUE)
    public ResponseBodyEmitter benchmark(@RequestBody BenchmarkRequest input, Principal principal) {
        return stream(() -> runs.benchmark(input, RunResponses.user(principal)));
    }

    /** Opens the stream once the engine has accepted the request, so a refusal still has its status code. */
    private ResponseBodyEmitter stream(Supplier<RunLines> accepted) {
        RunLines run = RunResponses.mapped(accepted);
        return RunResponses.stream((line, onEnd) -> run.start(runtime.dispatcher(), json::writeValueAsString, line, onEnd));
    }
}
