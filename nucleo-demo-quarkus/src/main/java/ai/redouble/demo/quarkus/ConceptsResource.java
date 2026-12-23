/*
 * Copyright 2024-present Redouble AI, Inc. Authors
 *
 * Licensed under the Apache-2.0 license (https://www.apache.org/licenses/LICENSE-2.0).
 */

package ai.redouble.demo.quarkus;

import ai.redouble.demo.*;
import ai.redouble.demo.concepts.*;
import ai.redouble.demo.concepts.ConceptRuns.*;
import ai.redouble.nucleo.quarkus.*;
import com.fasterxml.jackson.databind.*;
import jakarta.inject.*;
import jakarta.ws.rs.*;
import jakarta.ws.rs.core.*;

import java.util.*;
import java.util.function.*;

/**
 * The routes of the concepts page under JAX-RS, over the engine's {@link ConceptRuns}: the same
 * routes the Spring applications serve, so the one page works on every host.
 *
 * @author Andrey Santrosyan
 * @since 0.1.7 (2026-12-16)
 */
@Path("concepts")
public class ConceptsResource {
    private static final String NDJSON = "application/x-ndjson";
    private static final String USER = "anonymous";
    private final NucleoRuntime runtime;
    private final ConceptRuns runs;
    private final ObjectMapper json;

    @Inject
    public ConceptsResource(NucleoRuntime runtime, ConceptRuns runs, ObjectMapper json) {
        this.runtime = runtime;
        this.runs = runs;
        this.json = json;
    }

    @GET
    @Path("setup")
    @Produces(MediaType.APPLICATION_JSON)
    public Setup setup() {
        return runs.setup();
    }

    @POST
    @Path("scope")
    @Consumes(MediaType.APPLICATION_JSON)
    @Produces(NDJSON)
    public Response scope(ScopeRun input) {
        return stream(() -> runs.scope(input));
    }

    @POST
    @Path("artifacts/copy")
    @Consumes(MediaType.APPLICATION_JSON)
    @Produces(NDJSON)
    public Response artifactsByCopy(CustomerQuestionRun input) {
        return stream(() -> runs.artifactsByCopy(input, USER));
    }

    @POST
    @Path("artifacts/handoff")
    @Consumes(MediaType.APPLICATION_JSON)
    @Produces(NDJSON)
    public Response artifactsByHandoff(QueryRun input) {
        return stream(() -> runs.artifactsByHandoff(input, USER));
    }

    @POST
    @Path("exceptions")
    @Consumes(MediaType.APPLICATION_JSON)
    @Produces(NDJSON)
    public Response exceptions(QueryRun input) {
        return stream(() -> runs.exceptions(input, USER));
    }

    @GET
    @Path("admission/batch")
    @Produces(MediaType.APPLICATION_JSON)
    public AdmissionSetup admissionSetup() {
        return runs.admissionSetup();
    }

    @POST
    @Path("admission")
    @Produces(NDJSON)
    public Response admission() {
        return stream(() -> runs.admission(USER));
    }

    @POST
    @Path("admission/retry")
    @Consumes(MediaType.APPLICATION_JSON)
    @Produces(NDJSON)
    public Response admissionByRetry(RetryInput input) {
        return stream(() -> runs.admissionByRetry(input));
    }

    @GET
    @Path("benchmark/models")
    @Produces(MediaType.APPLICATION_JSON)
    public List<String> benchmarkModels() {
        return runs.benchmarkModels();
    }

    @POST
    @Path("benchmark")
    @Consumes(MediaType.APPLICATION_JSON)
    @Produces(NDJSON)
    public Response benchmark(BenchmarkRequest input) {
        return stream(() -> runs.benchmark(input, USER));
    }

    /** Opens the stream once the engine has accepted the request, so a refusal still has its status code. */
    private Response stream(Supplier<RunLines> accepted) {
        RunLines run = RunResponses.mapped(accepted);
        return RunResponses.stream((line, onEnd) -> run.start(runtime.dispatcher(), RunResponses.serializer(json), line, onEnd));
    }
}
