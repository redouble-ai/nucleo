/*
 * Copyright 2024-present Redouble AI, Inc. Authors
 *
 * Licensed under the Apache-2.0 license (https://www.apache.org/licenses/LICENSE-2.0).
 */

package ai.redouble.demo.concepts;

import ai.redouble.nucleo.harness.*;
import ai.redouble.nucleo.harness.errors.*;
import ai.redouble.nucleo.harness.schema.*;
import ai.redouble.nucleo.tools.*;

/**
 * The carrier's tracking service, which is down for the whole demo: every call fails the way a
 * broken dependency fails, with a {@link SystemException}. Its message for the log names the
 * host, the port and the service account, as a real one would; its message for the model says
 * only that the service could not answer. The exceptions section shows the top of the stack
 * trace beside what the model read.
 *
 * @author Andrey Santrosyan
 * @since 0.1.6 (2026-11-30)
 */
@ToolName("carrier_tracking")
@LLMDescription("Ask the carrier when a shipped or delayed order will arrive")
@Impact(ToolImpact.READ_ONLY)
public class CarrierTrackingTool extends AbstractTool<TrackingRequest, String> {
    public CarrierTrackingTool(Identifiable parent) {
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
    public String execute(JobResources resources, JobContext<String> context) throws LLMReadableCheckedException {
        throw new SystemException("carrier tracking",
                "connection refused to tracking-db-02.internal:5432 as svc_tracking while reading shipment of " + getInput().getOrderNumber(), null);
    }
}
