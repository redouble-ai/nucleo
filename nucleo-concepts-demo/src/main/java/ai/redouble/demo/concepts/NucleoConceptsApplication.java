/*
 * Copyright 2024-present Redouble AI, Inc. Authors
 *
 * Licensed under the Apache-2.0 license (https://www.apache.org/licenses/LICENSE-2.0).
 */

package ai.redouble.demo.concepts;

import ai.redouble.demo.*;
import ai.redouble.nucleo.spring.*;
import org.springframework.boot.autoconfigure.*;
import org.springframework.boot.context.event.*;
import org.springframework.context.*;
import org.springframework.context.annotation.*;

import java.io.*;

/**
 * The concepts demo: a Spring Boot process running the runtime in-process, with one page that
 * shows five things the runtime keeps under the application's control, each running: scope,
 * artifacts, exceptions, admission and the benchmark. It reuses the demo engine for the
 * catalog, the status and the streamed runs, and the examples for the agents and tools, and
 * runs beside the demo on its own port.
 *
 * @author Andrey Santrosyan
 * @since 0.1.6 (2026-11-30)
 */
@SpringBootApplication
public class NucleoConceptsApplication {
    static final String DISCOVER_COMMAND = "java -jar target/nucleo-concepts-demo.jar discover 2>&1 | tee discovery.txt";

    public static void main(String[] args) throws IOException {
        // this module's src/main/resources/models.json, named to the runtime before anything reads
        // a catalog, so the web run and the discovery command alike read and write it
        DemoHome.configure(NucleoConceptsApplication.class, "application.yaml");
        NucleoSpringApplication.run(NucleoConceptsApplication.class,
                discovery -> DemoDiscovery.run(new DemoCatalog("nucleo-concepts-demo", DISCOVER_COMMAND), discovery), args);
    }

    @Bean
    public DemoCorpus demoCorpus() {
        return new DemoCorpus();
    }

    @Bean
    public DemoCatalog demoCatalog() {
        return new DemoCatalog("nucleo-concepts-demo", DISCOVER_COMMAND);
    }

    /** Once the application is up: the catalog it runs on, and the steps to fix it when it is not this account's. Quiet under the {@code discover} command. */
    @Bean
    public ApplicationListener<ApplicationReadyEvent> catalogReport(DemoCatalog catalog, NucleoRuntime runtime) {
        return event -> {
            if (runtime.isAutoStartup()) {
                catalog.logReport();
            }
        };
    }
}
