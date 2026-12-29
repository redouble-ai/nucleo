/*
 * Copyright 2024-present Redouble AI, Inc. Authors
 *
 * Licensed under the Apache-2.0 license (https://www.apache.org/licenses/LICENSE-2.0).
 */

package ai.redouble.nucleo.events.retry;

import ai.redouble.nucleo.events.*;
import ai.redouble.nucleo.harness.*;
import ai.redouble.nucleo.harness.errors.*;
import com.fasterxml.jackson.annotation.*;

/**
 * Event published when a model call of a job failed, the deployment's picker answered the
 * failure with another catalog entry, and the job is being run again on that entry. It is
 * published when the new entry is resolved, after any other retry event the failure itself
 * produced. The message is {@code Model call on <from> failed (<failure>). Retrying on <to>.};
 * the title is {@code Model Change Retry}.
 *
 * @author Andrey Santrosyan
 * @since 0.1.8 (2026-12-29)
 */
public final class ModelChangeRetryEvent extends AbstractJobEvent implements RetryEvent, HumanReadable {
    private final String fromModel;
    private final String toModel;
    private final String failureSummary;

    /**
     * @param fromModel the id of the catalog entry whose call failed
     * @param toModel the id of the catalog entry the job runs on next
     * @param failureSummary the class name of the failure
     */
    public ModelChangeRetryEvent(JobSnapshot snapshot, String fromModel, String toModel, String failureSummary) {
        super(snapshot);
        this.fromModel = fromModel;
        this.toModel = toModel;
        this.failureSummary = failureSummary;
        setMessage(buildMessage());
    }

    private String buildMessage() {
        return String.format(
            "Model call on %s failed (%s). Retrying on %s.",
            fromModel, failureSummary, toModel
        );
    }

    @Override
    @JsonProperty("content")
    public String getHumanMessage() {
        return message();
    }

    public String title() {
        return "Model Change Retry";
    }

    public MsgType msgType() {
        return MsgType.STATUS_UPDATE;
    }

    public JobState jobState() {
        return snapshot().getState();
    }

    public String getFromModel() {
        return fromModel;
    }

    public String getToModel() {
        return toModel;
    }

    public String getFailureSummary() {
        return failureSummary;
    }
}
