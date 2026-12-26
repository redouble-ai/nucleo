/*
 * Copyright 2024-present Redouble AI, Inc. Authors
 *
 * Licensed under the Apache-2.0 license (https://www.apache.org/licenses/LICENSE-2.0).
 */

package ai.redouble.nucleo.processor;

import javax.annotation.processing.*;
import javax.lang.model.*;
import javax.lang.model.element.*;
import javax.tools.*;
import java.util.*;
import java.util.regex.*;

/**
 * Refuses, when the code is compiled, a {@code @TypeAlias} that is no alias: one or more
 * segments joined by colons, each made of ASCII letters, digits and underscores.
 *
 * <p>The alias is the first part of every reference to an artifact of the class, and a
 * reference stands in a link, an address or a file name as it is only when every character in
 * it is one of those. An alias with any other character is an error on the line of the
 * annotation, where renaming it costs nothing.
 *
 * <p>The processor depends on nothing of the runtime. It knows the annotation by its name,
 * {@link #TYPE_ALIAS}, and the rule by its pattern, {@link #ALIAS}, which a test of the runtime
 * holds equal to the name of the annotation and to the pattern the runtime checks.
 *
 * @author Andrey Santrosyan
 * @since 0.1.8 (2026-12-25)
 */
public class TypeAliasProcessor extends AbstractProcessor {
    /** The name of the annotation this processor judges. */
    public static final String TYPE_ALIAS = "ai.redouble.nucleo.harness.schema.TypeAlias";
    /** What an alias is: segments of ASCII letters, digits and underscores joined by colons. */
    public static final String ALIAS = "[A-Za-z0-9_]+(?::[A-Za-z0-9_]+)*";
    private static final Pattern PATTERN = Pattern.compile(ALIAS);

    @Override
    public Set<String> getSupportedAnnotationTypes() {
        return Set.of(TYPE_ALIAS);
    }

    @Override
    public SourceVersion getSupportedSourceVersion() {
        return SourceVersion.latestSupported();
    }

    @Override
    public boolean process(Set<? extends TypeElement> annotations, RoundEnvironment round) {
        for (TypeElement annotation : annotations) {
            for (Element annotated : round.getElementsAnnotatedWith(annotation)) {
                for (AnnotationMirror mirror : annotated.getAnnotationMirrors()) {
                    if (!mirror.getAnnotationType().asElement().equals(annotation)) {
                        continue;
                    }
                    for (Map.Entry<? extends ExecutableElement, ? extends AnnotationValue> entry : mirror.getElementValues().entrySet()) {
                        if (!entry.getKey().getSimpleName().contentEquals("value")) {
                            continue;
                        }
                        String alias = String.valueOf(entry.getValue().getValue());
                        if (!PATTERN.matcher(alias).matches()) {
                            processingEnv.getMessager().printMessage(Diagnostic.Kind.ERROR,
                                    "@TypeAlias(\"" + alias + "\") on " + annotated.getSimpleName()
                                            + " is no alias: an alias is segments of ASCII letters, digits and underscores joined by colons",
                                    annotated, mirror, entry.getValue());
                        }
                    }
                }
            }
        }
        // Other processors may read the annotation too
        return false;
    }
}
