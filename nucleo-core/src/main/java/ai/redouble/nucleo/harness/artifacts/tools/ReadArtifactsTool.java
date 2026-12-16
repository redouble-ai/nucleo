/*
 * Copyright 2024-present Redouble AI, Inc. Authors
 *
 * Licensed under the Apache-2.0 license (https://www.apache.org/licenses/LICENSE-2.0).
 */

package ai.redouble.nucleo.harness.artifacts.tools;

import ai.redouble.nucleo.harness.*;
import ai.redouble.nucleo.harness.artifacts.*;
import ai.redouble.nucleo.harness.errors.*;
import ai.redouble.nucleo.harness.schema.*;
import ai.redouble.nucleo.tools.*;

import java.time.*;
import java.util.*;

/**
 * Tool for reading artifacts whole, by their references.
 *
 * <p>An artifact is shown in the tool result that returned it, and that result may since
 * have been summarized, or the artifact may have been shown as a row of a table with a few
 * of its columns. A reference the conversation still names resolves all the same, and this
 * tool returns the artifacts under the given references, so they are shown in its result
 * like the artifacts of any tool.
 *
 * <p>Failures are typed refusals: a reference the registry does not hold is
 * {@link ResourceNotFoundException}, whether it never existed or was released when the
 * conversation stopped naming it, and a missing registry is the caller's wiring fault,
 * {@link SystemException}. One reference that is not held refuses the whole call, naming it.
 *
 * @author Andrey Santrosyan
 * @since 0.1.6 (2026-11-26)
 */
@DisplayName(value = "Read Artifacts", action = "Reading artifacts")
@ToolName("read_artifacts")
@LLMDescription("Read artifacts whole, by their references. Use for an artifact the conversation names by its reference and no longer shows, or shows only in part, such as a row of a table. Only a reference the conversation shows can be read.")
@Impact(ToolImpact.READ_ONLY)
@ToolWeight(type = ToolType.IN_MEMORY)
public class ReadArtifactsTool extends AbstractTool<ReadArtifactsInput, ReadArtifactsOutput> implements ArtifactRegistryAware {
    private ArtifactRegistry registry;

    public ReadArtifactsTool(Identifiable parent) {
        super(parent);
        setTimeout(Duration.ofSeconds(5));
    }

    @Override
    public void setArtifactRegistry(ArtifactRegistry registry) {
        this.registry = registry;
    }

    @Override
    public ArtifactRegistry getArtifactRegistry() {
        return registry;
    }

    @Override
    public JobRequirements getRequirements() {
        JobRequirements req = new JobRequirements();
        req.setRequiresTransaction(false);
        return req;
    }

    @Override
    public ReadArtifactsOutput execute(JobResources resources, JobContext<ReadArtifactsOutput> context) throws LLMReadableCheckedException {
        if (registry == null) {
            throw new SystemException("ReadArtifactsTool",
                    "read_artifacts runs only as a tool of a thinker, which injects the conversation's artifact registry before submission", null);
        }
        if (input.getArtifacts() == null || input.getArtifacts().isEmpty()) {
            throw new InvalidInputException("artifacts", input.getArtifacts(), "At least one reference");
        }
        List<Artifact> read = new ArrayList<>();
        for (String ref : input.getArtifacts()) {
            // A reference that does not resolve is a closed failure: an invented or
            // misremembered reference never reaches another artifact
            Artifact artifact = registry.get(ref);
            if (artifact == null) {
                throw new ResourceNotFoundException("artifact", ref);
            }
            read.add(artifact);
        }
        ReadArtifactsOutput output = new ReadArtifactsOutput();
        output.setArtifacts(read);
        return output;
    }
}
