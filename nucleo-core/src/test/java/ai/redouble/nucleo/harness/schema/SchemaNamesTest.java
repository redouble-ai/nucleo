/*
 * Copyright 2024-present Redouble AI, Inc. Authors
 *
 * Licensed under the Apache-2.0 license (https://www.apache.org/licenses/LICENSE-2.0).
 */

package ai.redouble.nucleo.harness.schema;

import ai.redouble.nucleo.harness.artifacts.tools.*;
import ai.redouble.nucleo.harness.conversation.*;
import com.fasterxml.jackson.annotation.*;
import org.junit.jupiter.api.*;

import java.util.*;

import static org.junit.jupiter.api.Assertions.*;

/**
 * A field is named to the model as the call is read back: a value the model sends under the name the schema
 * shows reaches the field, for a name with two capitals in a row as for any other, and a refusal and a field
 * lookup use that same name.
 *
 * @author Andrey Santrosyan
 * @since 0.1.7 (2026-12-15)
 */
public class SchemaNamesTest {

    @LLMDescription("A link between two events")
    public static class LinkInput {
        @LLMRequired
        @LLMDescription("One event")
        private Long eventAId;

        @LLMDescription("Where the event was read")
        private String sourceURL;

        @LLMDescription("Orders the event touched")
        private Long ordersLookedUp;

        @JsonProperty("the_other")
        @LLMDescription("The other event")
        private Long otherEvent;

        public Long getEventAId() { return eventAId; }
        public void setEventAId(Long eventAId) { this.eventAId = eventAId; }
        public String getSourceURL() { return sourceURL; }
        public void setSourceURL(String sourceURL) { this.sourceURL = sourceURL; }
        public Long getOrdersLookedUp() { return ordersLookedUp; }
        public void setOrdersLookedUp(Long ordersLookedUp) { this.ordersLookedUp = ordersLookedUp; }
        public Long getOtherEvent() { return otherEvent; }
        public void setOtherEvent(Long otherEvent) { this.otherEvent = otherEvent; }
    }

    @Test
    void theSchemaNamesEachFieldAsTheMapperReadsIt() {
        assertEquals(Set.of("event_aid", "source_url", "orders_looked_up", "the_other"),
                PojoResponseHandler.generateSchema(LinkInput.class).getFields().keySet(),
                "two capitals in a row stay one word, and a @JsonProperty name is taken as written");
    }

    @Test
    void aCallCarryingTheNamesTheSchemaShowsFillsEveryField() {
        Map<String, Object> values = Map.of("event_aid", 1L, "source_url", "https://example.org/log", "orders_looked_up", 3L, "the_other", 4L);
        Map<String, Object> call = new LinkedHashMap<>();
        for (String name : PojoResponseHandler.generateSchema(LinkInput.class).getFields().keySet()) {
            call.put(name, values.get(name));
        }
        LinkInput input = NucleoJsonSerializer.convert(call, LinkInput.class);
        assertEquals(1L, input.getEventAId(), "event_aid reaches eventAId");
        assertEquals("https://example.org/log", input.getSourceURL(), "source_url reaches sourceURL");
        assertEquals(3L, input.getOrdersLookedUp());
        assertEquals(4L, input.getOtherEvent());
    }

    @Test
    void aRefusalNamesTheMissingFieldAsTheSchemaShowsIt() {
        List<String> errors = PojoResponseHandler.validationErrors(new LinkInput());
        assertEquals(1, errors.size(), "only the required field is checked: " + errors);
        assertTrue(errors.get(0).contains("'event_aid'"), "the refusal names the field the model must send: " + errors.get(0));
    }

    @Test
    void aFieldIsFoundByItsSerializedNameOrItsJavaName() {
        for (String name : List.of("event_aid", "eventAId")) {
            assertEquals("eventAId", ReflectiveFields.find(LinkInput.class, name).getName(), name + " resolves");
        }
        assertEquals("sourceURL", ReflectiveFields.find(LinkInput.class, "source_url").getName());
        assertEquals("ordersLookedUp", ReflectiveFields.find(LinkInput.class, "orders_looked_up").getName());
        assertNull(ReflectiveFields.find(LinkInput.class, "no_such_field"));
    }
}
