/*
 * Copyright 2024-present Redouble AI, Inc. Authors
 *
 * Licensed under the Apache-2.0 license (https://www.apache.org/licenses/LICENSE-2.0).
 */

package ai.redouble.examples.workflowscope;

import ai.redouble.nucleo.harness.schema.*;

/**
 * One document of a customer's claim file: a claim form, an invoice, an adjuster's note.
 *
 * @author Andrey Santrosyan
 * @since 0.1.6 (2026-11-30)
 */
public class CaseDocument {
    @LLMDescription("The customer whose file holds the document")
    private String customerId;
    @LLMDescription("What the document is, like a claim form or an adjuster's note")
    private String title;
    @LLMDescription("The document's text")
    private String text;

    public CaseDocument() {
    }

    public CaseDocument(String customerId, String title, String text) {
        this.customerId = customerId;
        this.title = title;
        this.text = text;
    }

    public String getCustomerId() {
        return customerId;
    }

    public void setCustomerId(String customerId) {
        this.customerId = customerId;
    }

    public String getTitle() {
        return title;
    }

    public void setTitle(String title) {
        this.title = title;
    }

    public String getText() {
        return text;
    }

    public void setText(String text) {
        this.text = text;
    }

    @Override
    public String toString() {
        return customerId + " / " + title + ": " + text;
    }
}
