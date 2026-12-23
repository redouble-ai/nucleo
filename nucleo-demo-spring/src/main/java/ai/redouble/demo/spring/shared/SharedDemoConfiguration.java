/*
 * Copyright 2024-present Redouble AI, Inc. Authors
 *
 * Licensed under the Apache-2.0 license (https://www.apache.org/licenses/LICENSE-2.0).
 */

package ai.redouble.demo.spring.shared;

import ai.redouble.demo.*;
import ai.redouble.nucleo.spring.*;
import org.springframework.boot.context.event.*;
import org.springframework.context.*;
import org.springframework.context.annotation.*;

/**
 * The beans every Spring application of the demo has alike. An application adds its own
 * {@link DemoCatalog}, which names its module and discovery command, and its own
 * {@link ai.redouble.demo.concepts.ConceptRuns}, which names its setup page.
 *
 * @author Andrey Santrosyan
 * @since 0.1.7 (2026-12-16)
 */
@Configuration(proxyBeanMethods = false)
public class SharedDemoConfiguration {
    @Bean
    public DemoCorpus demoCorpus() {
        return new DemoCorpus();
    }

    /**
     * Once the application is up: the catalog it runs on, and the steps to fix it when it is
     * not this account's. Quiet under the {@code discover} command, which is the fix running.
     */
    @Bean
    public ApplicationListener<ApplicationReadyEvent> catalogReport(DemoCatalog catalog, NucleoRuntime runtime) {
        return event -> {
            if (runtime.isAutoStartup()) {
                catalog.logReport();
            }
        };
    }
}
