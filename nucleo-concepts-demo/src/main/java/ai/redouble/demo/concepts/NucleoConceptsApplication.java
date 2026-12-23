/*
 * Copyright 2024-present Redouble AI, Inc. Authors
 *
 * Licensed under the Apache-2.0 license (https://www.apache.org/licenses/LICENSE-2.0).
 */

package ai.redouble.demo.concepts;

import ai.redouble.demo.*;
import ai.redouble.demo.spring.shared.*;
import ai.redouble.nucleo.spring.*;
import org.springframework.boot.autoconfigure.*;
import org.springframework.context.annotation.*;

import java.io.*;

/**
 * The concepts demo: a Spring Boot process that serves the concepts page and nothing else, for a
 * talk, beside the main demo on its own port. The page and everything it runs are the demo
 * engine's, and the endpoints the ones the main demo serves; this application adds its front door
 * and a catalog of its own.
 *
 * @author Andrey Santrosyan
 * @since 0.1.6 (2026-11-30)
 */
@SpringBootApplication
@Import({SharedDemoConfiguration.class, ConceptsController.class})
public class NucleoConceptsApplication {
    static final String DISCOVER_COMMAND = "java -jar target/nucleo-concepts-demo.jar discover 2>&1 | tee discovery.txt";

    public static void main(String[] args) throws IOException {
        // this module's src/main/resources/models.json, named to the runtime before anything reads
        // a catalog, so the web run and the discovery command alike read and write it
        DemoHome.configure(NucleoConceptsApplication.class, "application.yaml");
        NucleoSpringApplication.run(NucleoConceptsApplication.class,
                discovery -> DemoDiscovery.run(new DemoCatalog("nucleo-concepts-demo", DISCOVER_COMMAND), discovery), args);
    }

    /** This application has no page to set models up on; its page sends a person to the main demo. */
    @Bean
    public ConceptRuns conceptRuns() {
        return new ConceptRuns(null);
    }

    @Bean
    public DemoCatalog demoCatalog() {
        return new DemoCatalog("nucleo-concepts-demo", DISCOVER_COMMAND);
    }
}
