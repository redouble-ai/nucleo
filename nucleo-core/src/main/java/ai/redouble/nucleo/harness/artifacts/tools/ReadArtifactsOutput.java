/*
 * Copyright 2024-present Redouble AI, Inc. Authors
 *
 * Licensed under the Apache-2.0 license (https://www.apache.org/licenses/LICENSE-2.0).
 */

package ai.redouble.nucleo.harness.artifacts.tools;

import ai.redouble.nucleo.harness.artifacts.*;
import ai.redouble.nucleo.harness.schema.*;

import java.util.*;

/**
 * The artifacts read, in the order they were asked for.
 *
 * @author Andrey Santrosyan
 * @since 0.1.6 (2026-11-26)
 */
@LLMDescription("The artifacts read")
public class ReadArtifactsOutput {
    @LLMDescription("The artifacts, in the order they were asked for")
    private List<Artifact> artifacts;

    public List<Artifact> getArtifacts() {
        return artifacts;
    }

    public void setArtifacts(List<Artifact> artifacts) {
        this.artifacts = artifacts;
    }
}
