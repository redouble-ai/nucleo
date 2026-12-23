/*
 * Copyright 2024-present Redouble AI, Inc. Authors
 *
 * Licensed under the Apache-2.0 license (https://www.apache.org/licenses/LICENSE-2.0).
 */

package ai.redouble.demo.concepts;

import ai.redouble.demo.*;
import org.springframework.http.*;
import org.springframework.web.bind.annotation.*;

import java.net.*;

/**
 * What the concepts demo serves beside the shared endpoints: its front door, which is the
 * concepts page, and the status the page opens with.
 *
 * @author Andrey Santrosyan
 * @since 0.1.6 (2026-11-30)
 */
@RestController
public class ConceptsHomeController {
    private final DemoCatalog catalog;
    private final DemoCorpus corpus;

    public ConceptsHomeController(DemoCatalog catalog, DemoCorpus corpus) {
        this.catalog = catalog;
        this.corpus = corpus;
    }

    /** The concepts page; the engine's own page stays at {@code /index.html}, which this demo does not link. */
    @GetMapping("/")
    public ResponseEntity<Void> page() {
        HttpHeaders headers = new HttpHeaders();
        headers.setLocation(URI.create("/concepts.html"));
        return new ResponseEntity<>(headers, HttpStatus.FOUND);
    }

    /** What this process can do: the providers and their credentials, the catalog and who serves each grade. */
    @GetMapping("/status")
    public RuntimeStatus status() {
        return DemoApi.status(catalog, corpus, id -> false);
    }
}
