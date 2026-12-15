/*
 * Copyright 2024-present Redouble AI, Inc. Authors
 *
 * Licensed under the Apache-2.0 license (https://www.apache.org/licenses/LICENSE-2.0).
 */

package ai.redouble.examples.workflowscope;

import ai.redouble.nucleo.harness.schema.*;
import ai.redouble.nucleo.tools.thinking.*;

/**
 * What {@link OrderSearchAgent} found: the latest order, as the lookups returned it.
 *
 * @author Andrey Santrosyan
 * @since 0.1.6 (2026-11-30)
 */
public class LatestOrder extends ThinkerOutput<SimpleReasoning> {
    @LLMRequired
    @LLMDescription("The latest order's number")
    private String orderNumber;
    @LLMRequired
    @LLMDescription("The day it was placed, as YYYY-MM-DD")
    private String placedOn;
    @LLMRequired
    @LLMDescription("What was ordered")
    private String item;
    @LLMRequired
    @LLMDescription("Its status")
    private String status;

    public LatestOrder() {
        setReasoning(new SimpleReasoning());
    }

    public String getOrderNumber() {
        return orderNumber;
    }

    public void setOrderNumber(String orderNumber) {
        this.orderNumber = orderNumber;
    }

    public String getPlacedOn() {
        return placedOn;
    }

    public void setPlacedOn(String placedOn) {
        this.placedOn = placedOn;
    }

    public String getItem() {
        return item;
    }

    public void setItem(String item) {
        this.item = item;
    }

    public String getStatus() {
        return status;
    }

    public void setStatus(String status) {
        this.status = status;
    }
}
