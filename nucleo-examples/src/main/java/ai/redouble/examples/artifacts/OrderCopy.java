/*
 * Copyright 2024-present Redouble AI, Inc. Authors
 *
 * Licensed under the Apache-2.0 license (https://www.apache.org/licenses/LICENSE-2.0).
 */

package ai.redouble.examples.artifacts;

import ai.redouble.nucleo.harness.schema.*;

/**
 * An order as plain fields, with no artifact behind it: what a model reads as text and writes
 * back itself. Every value in one written by a model is the model's own tokens.
 *
 * @author Andrey Santrosyan
 * @since 0.1.6 (2026-11-30)
 */
public class OrderCopy {
    @LLMRequired
    @LLMDescription("The order number")
    private String orderNumber;
    @LLMRequired
    @LLMDescription("PROCESSING, SHIPPED, DELIVERED or DELAYED")
    private String status;
    @LLMRequired
    @LLMDescription("The date the order was promised for, as YYYY-MM-DD")
    private String promisedFor;
    @LLMRequired
    @LLMDescription("What the warehouse or the carrier says about it")
    private String note;

    public OrderCopy() {
    }

    /** The same fields as the tool's record, as plain values. */
    public OrderCopy(OrderRecord record) {
        this.orderNumber = record.getOrderNumber();
        this.status = record.getStatus();
        this.promisedFor = record.getPromisedFor();
        this.note = record.getNote();
    }

    public String getOrderNumber() {
        return orderNumber;
    }

    public void setOrderNumber(String orderNumber) {
        this.orderNumber = orderNumber;
    }

    public String getStatus() {
        return status;
    }

    public void setStatus(String status) {
        this.status = status;
    }

    public String getPromisedFor() {
        return promisedFor;
    }

    public void setPromisedFor(String promisedFor) {
        this.promisedFor = promisedFor;
    }

    public String getNote() {
        return note;
    }

    public void setNote(String note) {
        this.note = note;
    }
}
