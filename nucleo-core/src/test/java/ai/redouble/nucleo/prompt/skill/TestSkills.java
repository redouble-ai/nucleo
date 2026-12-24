/*
 * Copyright 2024-present Redouble AI, Inc. Authors
 *
 * Licensed under the Apache-2.0 license (https://www.apache.org/licenses/LICENSE-2.0).
 */

package ai.redouble.nucleo.prompt.skill;

import ai.redouble.nucleo.prompt.*;
import com.fasterxml.jackson.databind.*;
import com.fasterxml.jackson.databind.node.*;

import java.util.*;

/**
 * Skills for tests: a name and a body, with no description, resources or suggested tools.
 *
 * @author Andrey Santrosyan
 * @since 0.1.8 (2026-12-23)
 */
public final class TestSkills {

    private TestSkills() {
    }

    /** A skill of the given name whose body is the given text. */
    public static Skill skill(String name, String body) {
        Prompt text = new Prompt() {
            public String key() { return name; }
            public JsonNode content() { return TextNode.valueOf(body); }
            public PromptContext context() { return null; }
        };
        return new Skill() {
            public String name() { return name; }
            public Prompt description() { return null; }
            public Prompt body() { return text; }
            public Map<String, Prompt> resources() { return Map.of(); }
            public List<String> suggestedTools() { return List.of(); }
            public SkillMetadata metadata() { return null; }
        };
    }
}
