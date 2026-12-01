/*
 * Copyright 2024-present Redouble AI, Inc. Authors
 *
 * Licensed under the Apache-2.0 license (https://www.apache.org/licenses/LICENSE-2.0).
 */

package ai.redouble.examples.workflowscope;

import ai.redouble.nucleo.harness.schema.*;

import java.util.*;

/**
 * What {@link CustomerFileTool} returns: the documents of one customer's claim file.
 *
 * @author Andrey Santrosyan
 * @since 0.1.6 (2026-11-30)
 */
public class CustomerFileContents {
    @LLMDescription("The documents in the customer's claim file")
    private List<CaseDocument> documents;

    public List<CaseDocument> getDocuments() {
        return documents;
    }

    public void setDocuments(List<CaseDocument> documents) {
        this.documents = documents;
    }
}
