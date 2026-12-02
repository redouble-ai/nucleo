/*
 * Copyright 2024-present Redouble AI, Inc. Authors
 *
 * Licensed under the Apache-2.0 license (https://www.apache.org/licenses/LICENSE-2.0).
 */

package ai.redouble.demo.extract;

import ai.redouble.demo.*;
import ai.redouble.nucleo.harness.observability.*;
import org.junit.jupiter.api.*;
import java.util.*;

import static org.junit.jupiter.api.Assertions.*;

/**
 * A file's row names the model that read it and carries what reading it cost. A call to the
 * embeddings model indexes the texts of several files at once and belongs to no one row, so a
 * file code read shows no model and no cost while a scan shows the vision model that read it.
 *
 * @author Andrey Santrosyan
 * @since 0.1 (2026-09-27)
 */
class RowAttributionTest {
    private static CostLedger.Call call(String jobId, String modelId, long inputTokens, double cost) {
        return call(jobId, modelId, inputTokens, cost, "USD");
    }

    private static CostLedger.Call call(String jobId, String modelId, long inputTokens, double cost, String currency) {
        return new CostLedger.Call(jobId, jobId, modelId, modelId + "-served", null, inputTokens, 0, 0, 0, 10, new Cost(cost, currency));
    }

    private static ExtractReport.FileOutcome row(String path, Tier tier) {
        ExtractReport.FileOutcome row = new ExtractReport.FileOutcome();
        row.setPath(path);
        row.setTier(tier);
        return row;
    }

    @Test
    void aRowCarriesItsReadingAndNoShareOfTheEmbeddingsCall() {
        Map<String, ExtractReport.FileOutcome> rows = new LinkedHashMap<>();
        rows.put("notes.md", row("notes.md", Tier.DETERMINISTIC));
        rows.put("scan.pdf", row("scan.pdf", Tier.VISION));
        Map<String, String> jobsByPath = Map.of("read-scan", "scan.pdf");
        ExtractDirectoryDoer.attribute(List.of(
                call("read-scan", "vision-model", 2000, 0.003),
                call("embed", "embed-model", 150, 0.00006)), jobsByPath, rows);
        ExtractReport.FileOutcome code = rows.get("notes.md");
        assertNull(code.getModelId(), "code read the file: no model read it, whatever indexed its text");
        assertNull(code.getInputTokens(), "the call that indexed both files is no one row's");
        assertNull(code.getCost());
        ExtractReport.FileOutcome scan = rows.get("scan.pdf");
        assertEquals("vision-model", scan.getModelId(), "the model that read the scan");
        assertEquals("vision-model-served", scan.getServedModelId());
        assertEquals(2000L, scan.getInputTokens());
        assertEquals(0.003, scan.getCost(), 1e-12);
    }

    @Test
    void aRowPricedInMoreThanOneCurrencyCarriesNoCostAndSaysSo() {
        Map<String, ExtractReport.FileOutcome> rows = new LinkedHashMap<>();
        rows.put("scan.pdf", row("scan.pdf", Tier.VISION));
        Map<String, String> jobsByPath = Map.of("classify-scan", "scan.pdf", "read-scan", "scan.pdf");
        ExtractDirectoryDoer.attribute(List.of(
                call("classify-scan", "small-model", 50, 0.00002, "EUR"),
                call("read-scan", "vision-model", 2000, 0.003, "USD")), jobsByPath, rows);
        ExtractReport.FileOutcome scan = rows.get("scan.pdf");
        assertNull(scan.getCost(), "two currencies never sum: the row carries no cost");
        assertNotNull(scan.getNote());
        assertTrue(scan.getNote().contains("more than one currency"), "and the note says why: " + scan.getNote());
        assertEquals(2050L, scan.getInputTokens(), "the tokens still sum, they have one unit");
    }
}
