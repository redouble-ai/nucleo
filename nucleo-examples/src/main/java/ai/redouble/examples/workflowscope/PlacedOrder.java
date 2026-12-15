/*
 * Copyright 2024-present Redouble AI, Inc. Authors
 *
 * Licensed under the Apache-2.0 license (https://www.apache.org/licenses/LICENSE-2.0).
 */

package ai.redouble.examples.workflowscope;

import ai.redouble.nucleo.harness.schema.*;

/**
 * One order a customer placed.
 *
 * @author Andrey Santrosyan
 * @since 0.1.6 (2026-11-30)
 */
public class PlacedOrder {
    @LLMDescription("The order number, like A-2007")
    private String orderNumber;
    @LLMDescription("The customer who placed the order")
    private String customerId;
    @LLMDescription("The day the order was placed, as YYYY-MM-DD")
    private String placedOn;
    @LLMDescription("What was ordered")
    private String item;
    @LLMDescription("PROCESSING, SHIPPED or DELIVERED")
    private String status;

    public PlacedOrder() {
    }

    public PlacedOrder(String orderNumber, String customerId, String placedOn, String item, String status) {
        this.orderNumber = orderNumber;
        this.customerId = customerId;
        this.placedOn = placedOn;
        this.item = item;
        this.status = status;
    }

    public String getOrderNumber() {
        return orderNumber;
    }

    public void setOrderNumber(String orderNumber) {
        this.orderNumber = orderNumber;
    }

    public String getCustomerId() {
        return customerId;
    }

    public void setCustomerId(String customerId) {
        this.customerId = customerId;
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

    @Override
    public String toString() {
        return orderNumber + " (" + customerId + ", " + placedOn + "): " + item + ", " + status;
    }
}
