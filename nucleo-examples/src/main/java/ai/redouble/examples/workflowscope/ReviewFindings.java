/*
 * Copyright 2024-present Redouble AI, Inc. Authors
 *
 * Licensed under the Apache-2.0 license (https://www.apache.org/licenses/LICENSE-2.0).
 */

package ai.redouble.examples.workflowscope;

import ai.redouble.nucleo.harness.schema.*;
import ai.redouble.nucleo.tools.thinking.*;

import java.util.*;

/**
 * What a review found: the findings in a few sentences, and every customer whose file was
 * actually read to reach them. The review agent and the claim agent both answer with it.
 *
 * @author Andrey Santrosyan
 * @since 0.1.6 (2026-11-30)
 */
public class ReviewFindings extends ThinkerOutput<SimpleReasoning> {
    @LLMRequired
    @LLMDescription("What the review found, in a few sentences, including any file it was refused")
    private String findings;
    @LLMRequired
    @LLMDescription("Every customer whose claim file was read to reach the findings")
    private List<String> filesRead;

    public ReviewFindings() {
        setReasoning(new SimpleReasoning());
    }

    public String getFindings() {
        return findings;
    }

    public void setFindings(String findings) {
        this.findings = findings;
    }

    public List<String> getFilesRead() {
        return filesRead;
    }

    public void setFilesRead(List<String> filesRead) {
        this.filesRead = filesRead;
    }
}
