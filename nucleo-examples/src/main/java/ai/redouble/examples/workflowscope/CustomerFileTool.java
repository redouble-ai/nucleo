/*
 * Copyright 2024-present Redouble AI, Inc. Authors
 *
 * Licensed under the Apache-2.0 license (https://www.apache.org/licenses/LICENSE-2.0).
 */

package ai.redouble.examples.workflowscope;

import ai.redouble.nucleo.guardrails.*;
import ai.redouble.nucleo.harness.*;
import ai.redouble.nucleo.harness.errors.*;
import ai.redouble.nucleo.harness.schema.*;
import ai.redouble.nucleo.tools.*;

import java.util.*;

/**
 * Reads one customer's claim file. Its authorization is the adjuster's: the principal
 * {@value #ADJUSTER} may read every customer's file, and any other principal is refused. That
 * answers "may this person read this file", the same in every flow; which customer a given
 * flow is about is the scope's question, which this tool never asks.
 *
 * @author Andrey Santrosyan
 * @since 0.1.6 (2026-11-30)
 */
@ToolName("customer_file")
@LLMDescription("Read every document in one customer's claim file, by the customer's name")
@ReadOnly
public class CustomerFileTool extends AbstractTool<CustomerFile, CustomerFileContents> {
    /** The principal allowed to read every customer's file. */
    public static final String ADJUSTER = "adjuster";

    public CustomerFileTool(Identifiable parent) {
        super(parent);
    }

    @Override
    public JobRequirements getRequirements() {
        JobRequirements requirements = new JobRequirements();
        requirements.setRequiresTransaction(false);
        requirements.setReadOnly(true);
        return requirements;
    }

    // region auth
    @Override
    public List<AuthGuardrail<?>> declareAuthGuardrails() {
        return List.of(new PrincipalAllowListGuardrail(this, Set.of(ADJUSTER)));
    }
    // endregion

    @Override
    public CustomerFileContents execute(JobResources resources, JobContext<CustomerFileContents> context) throws LLMReadableCheckedException {
        List<CaseDocument> documents = ClaimFiles.of(getInput().getCustomerId());
        if (documents == null) {
            throw new ResourceNotFoundException("claim file", getInput().getCustomerId());
        }
        CustomerFileContents contents = new CustomerFileContents();
        contents.setDocuments(documents);
        return contents;
    }
}
