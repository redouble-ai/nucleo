/*
 * Copyright 2024-present Redouble AI, Inc. Authors
 *
 * Licensed under the Apache-2.0 license (https://www.apache.org/licenses/LICENSE-2.0).
 */

package ai.redouble.nucleo.processor;

import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.*;

import javax.tools.*;
import java.net.*;
import java.nio.file.*;
import java.util.*;

import static org.junit.jupiter.api.Assertions.*;

/**
 * {@link TypeAliasProcessor} refuses a {@code @TypeAlias} with any character other than ASCII
 * letters, digits, underscores and the colons between its segments, on the line of the
 * annotation, and accepts one that keeps to them.
 *
 * <p>A class that breaks the rule cannot stand among test sources, since the processor
 * refuses it there too, so each case is compiled here from source text. The annotation is a
 * stand-in under the runtime's own name: the processor knows it by name alone.
 *
 * @author Andrey Santrosyan
 * @since 0.1.8 (2026-12-25)
 */
class TypeAliasProcessorTest {
    private static final String ANNOTATION = """
            package ai.redouble.nucleo.harness.schema;
            import java.lang.annotation.*;
            @Target(ElementType.TYPE) @Retention(RetentionPolicy.RUNTIME)
            public @interface TypeAlias { String value(); }
            """;
    @TempDir
    Path output;

    @Test
    void anAliasOfLettersDigitsUnderscoresAndColonsIsAccepted() {
        List<Diagnostic<? extends JavaFileObject>> errors = compile(
                aliased("fixture.Trial", "link:clinical_trial"),
                aliased("fixture.Record", "seacore:eldrei:log_event"),
                aliased("fixture.Mixed", "Note2"));
        assertTrue(errors.isEmpty(), "letters, digits and underscores between colons make an alias: " + errors);
    }

    @Test
    void aHyphenADotASpaceAndAnEmptySegmentAreEachAnErrorOnTheLineOfTheAnnotation() {
        for (String alias : List.of("clinical-trial", "link.cite", "drug interaction", "link::cite", ":link", "link:", "")) {
            List<Diagnostic<? extends JavaFileObject>> errors = compile(aliased("fixture.Bad", alias));
            assertEquals(1, errors.size(), "'" + alias + "' is no alias: " + errors);
            assertEquals(3, errors.getFirst().getLineNumber(), "the error is reported on the line of the annotation");
            String message = errors.getFirst().getMessage(Locale.ROOT);
            assertTrue(message.contains("Bad") && message.contains("\"" + alias + "\""), "the error names the class and the alias: " + message);
        }
    }

    /** Compiles the sources with the processor and yields the errors it and the compiler report. */
    private List<Diagnostic<? extends JavaFileObject>> compile(JavaFileObject... sources) {
        JavaCompiler compiler = ToolProvider.getSystemJavaCompiler();
        DiagnosticCollector<JavaFileObject> diagnostics = new DiagnosticCollector<>();
        List<JavaFileObject> units = new ArrayList<>(List.of(sources));
        units.add(source("ai.redouble.nucleo.harness.schema.TypeAlias", ANNOTATION));
        JavaCompiler.CompilationTask task = compiler.getTask(null, null, diagnostics, List.of("-d", output.toString()), null, units);
        task.setProcessors(List.of(new TypeAliasProcessor()));
        task.call();
        return diagnostics.getDiagnostics().stream().filter(d -> d.getKind() == Diagnostic.Kind.ERROR).toList();
    }

    /** A class carrying the alias, the annotation on its third line. */
    private static JavaFileObject aliased(String className, String alias) {
        String simple = className.substring(className.lastIndexOf('.') + 1);
        return source(className, "package fixture;\nimport ai.redouble.nucleo.harness.schema.TypeAlias;\n@TypeAlias(\"" + alias + "\")\npublic class " + simple + " {}\n");
    }

    private static JavaFileObject source(String className, String text) {
        return new SimpleJavaFileObject(URI.create("string:///" + className.replace('.', '/') + ".java"), JavaFileObject.Kind.SOURCE) {
            @Override
            public CharSequence getCharContent(boolean ignoreEncodingErrors) {
                return text;
            }
        };
    }
}
