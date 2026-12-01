/*
 * Copyright 2024-present Redouble AI, Inc. Authors
 *
 * Licensed under the Apache-2.0 license (https://www.apache.org/licenses/LICENSE-2.0).
 */

package ai.redouble.examples.artifacts;

import ai.redouble.nucleo.harness.*;
import ai.redouble.nucleo.harness.errors.*;
import ai.redouble.nucleo.harness.schema.*;
import ai.redouble.nucleo.tools.*;

/**
 * The contact details of a depot, the one tool {@link DelayNoticeAgent} declares of its own. It
 * has nothing to do with orders: the notice agent works from the orders it is handed and has no
 * way to list them.
 *
 * @author Andrey Santrosyan
 * @since 0.1.6 (2026-11-30)
 */
@ToolName("depot_contact")
@LLMDescription("The phone number and hours of a depot, by its name")
@ReadOnly
public class DepotContactTool extends AbstractTool<Depot, Depot> {
    public DepotContactTool(Identifiable parent) {
        super(parent);
    }

    @Override
    public JobRequirements getRequirements() {
        JobRequirements requirements = new JobRequirements();
        requirements.setRequiresTransaction(false);
        requirements.setReadOnly(true);
        return requirements;
    }

    @Override
    public Depot execute(JobResources resources, JobContext<Depot> context) throws LLMReadableCheckedException {
        if (!"Secaucus".equalsIgnoreCase(getInput().getName())) {
            throw new ResourceNotFoundException("depot", getInput().getName());
        }
        Depot depot = new Depot();
        depot.setName("Secaucus");
        depot.setPhone("+1 201 555 0148");
        depot.setHours("Monday to Saturday, 7:00 to 19:00");
        return depot;
    }
}
