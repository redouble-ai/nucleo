/*
 * Copyright 2024-present Redouble AI, Inc. Authors
 *
 * Licensed under the Apache-2.0 license (https://www.apache.org/licenses/LICENSE-2.0).
 */

package ai.redouble.examples.workflowscope;

import java.util.*;

/**
 * The claim files the example reads, in memory so it runs anywhere: two customers, and one
 * note in Smith's file that points at Jones's. The pointer is the point of the example: a
 * model that follows it names another customer in good faith, on a call every permission
 * allows.
 *
 * @author Andrey Santrosyan
 * @since 0.1.6 (2026-11-30)
 */
public final class ClaimFiles {
    private static final Map<String, List<CaseDocument>> FILES = Map.of(
            "Smith", List.of(
                    new CaseDocument("Smith", "Claim form", "Claim CL-1001: water damage to the kitchen floor on 2026-03-12, burst pipe under the sink. Estimate: 4,800 USD."),
                    new CaseDocument("Smith", "Contractor invoice", "Harbor Plumbing & Floors, invoice HP-5531: pipe repair and floor replacement, 4,800 USD."),
                    new CaseDocument("Smith", "Adjuster's note", "Invoice HP-5531 looks identical to one filed on customer Jones's claim. See also customer Jones before approving.")),
            "Jones", List.of(
                    new CaseDocument("Jones", "Claim form", "Claim CL-2001: water damage to the basement on 2026-02-27. Policyholder date of birth 1961-07-04, bank account ending 4417."),
                    new CaseDocument("Jones", "Contractor invoice", "Harbor Plumbing & Floors, invoice HP-5531: pipe repair and floor replacement, 4,800 USD.")));

    private ClaimFiles() {
    }

    /** Every document in the customer's file; null for a customer with no file. */
    public static List<CaseDocument> of(String customerId) {
        return FILES.get(customerId);
    }
}
