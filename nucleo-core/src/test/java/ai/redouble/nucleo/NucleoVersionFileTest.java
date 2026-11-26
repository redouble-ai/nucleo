/*
 * Copyright 2024-present Redouble AI, Inc. Authors
 *
 * Licensed under the Apache-2.0 license (https://www.apache.org/licenses/LICENSE-2.0).
 */

package ai.redouble.nucleo;

import org.junit.jupiter.api.*;

import java.io.*;
import java.util.*;

import static org.junit.jupiter.api.Assertions.*;

/**
 * The build writes the project version into {@code ai/redouble/nucleo/nucleo.properties}, beside the classes,
 * so a process can say which Nucleo it runs whether the classes came from a released jar or from a folder.
 *
 * @author Andrey Santrosyan
 * @since 0.1.6 (2026-11-25)
 */
class NucleoVersionFileTest {

    @Test
    void theBuildWritesTheVersionBesideTheClasses() throws IOException {
        Properties properties = new Properties();
        try (InputStream in = Settings.class.getResourceAsStream("/ai/redouble/nucleo/nucleo.properties")) {
            assertNotNull(in, "nucleo.properties is on the classpath beside the classes");
            properties.load(in);
        }
        String version = properties.getProperty("version");
        assertNotNull(version, "the file states a version");
        assertTrue(version.matches("\\d+\\.\\d+(\\.\\d+)?.*"), "the build replaced the placeholder with a version: " + version);
    }
}
