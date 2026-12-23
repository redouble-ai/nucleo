/*
 * Copyright 2024-present Redouble AI, Inc. Authors
 *
 * Licensed under the Apache-2.0 license (https://www.apache.org/licenses/LICENSE-2.0).
 */

package ai.redouble.demo.quarkus;

import io.quarkus.test.junit.*;
import org.junit.jupiter.api.*;

import static io.restassured.RestAssured.*;
import static org.hamcrest.Matchers.*;

/**
 * The concepts page on the Quarkus host: the same page and routes the Spring applications serve,
 * a refusal under {@code message} with its status, and a run streamed to its last line.
 *
 * @author Andrey Santrosyan
 * @since 0.1.7 (2026-12-16)
 */
@QuarkusTest
class ConceptsEndpointsTest {
    @Test
    void thePageIsServedAndSendsAPersonToThisDemosOwnSetup() {
        given().when().get("/concepts.html").then().statusCode(200).body(containsString("Nucleo concepts"));
        given().when().get("/concepts/setup").then().statusCode(200).body("setupPage", equalTo("index.html#setup"));
        given().when().get("/concepts/admission/batch").then().statusCode(200).body("items", hasSize(90)).body("items[0].tokens", equalTo(800));
    }

    @Test
    void aRequestARunCannotServeIsRefusedBeforeTheStreamOpens() {
        given().contentType("application/json").body("{\"workers\":0}")
                .when().post("/concepts/admission/retry")
                .then().statusCode(400).body("message", startsWith("workers:"));
    }

    @Test
    void admissionStreamsToItsOutcomeWithNoCallRefused() {
        String lines = given().contentType("application/json").body("{}")
                .when().post("/concepts/admission")
                .then().statusCode(200).extract().asString();
        String last = lines.strip().substring(lines.strip().lastIndexOf('\n') + 1);
        Assertions.assertTrue(last.contains("\"workflow_complete\""), last);
        Assertions.assertTrue(last.contains("\"requests\":60") && last.contains("\"refused\":0"), last);
    }
}
