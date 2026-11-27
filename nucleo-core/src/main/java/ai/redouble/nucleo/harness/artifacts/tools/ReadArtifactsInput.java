/*
 * Copyright 2024-present Redouble AI, Inc. Authors
 *
 * Licensed under the Apache-2.0 license (https://www.apache.org/licenses/LICENSE-2.0).
 */

package ai.redouble.nucleo.harness.artifacts.tools;

import ai.redouble.nucleo.harness.schema.*;

import java.util.*;

/**
 * Which artifacts to read whole.
 *
 * @author Andrey Santrosyan
 * @since 0.1.6 (2026-11-26)
 */
@LLMDescription("Which artifacts to read")
public class ReadArtifactsInput {
    @LLMRequired
    @LLMDescription("The references of the artifacts, each exactly as the conversation shows it, e.g. «artifact:link:cite~a1b2c3»")
    private List<String> artifacts;

    public List<String> getArtifacts() {
        return artifacts;
    }

    public void setArtifacts(List<String> artifacts) {
        this.artifacts = artifacts;
    }
}
