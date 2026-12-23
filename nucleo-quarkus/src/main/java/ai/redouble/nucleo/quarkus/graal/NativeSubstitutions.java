/*
 * Copyright 2024-present Redouble AI, Inc. Authors
 *
 * Licensed under the Apache-2.0 license (https://www.apache.org/licenses/LICENSE-2.0).
 */

package ai.redouble.nucleo.quarkus.graal;

import com.oracle.svm.core.annotate.Delete;
import com.oracle.svm.core.annotate.TargetClass;

/**
 * The native-image substitution that keeps an inert optional-integration path of a library the
 * runtime uses from pulling an optional dependency, deliberately absent here, into the image link.
 *
 * <p>org.reflections' {@code JbossDir} is a VFS handler for JBoss/WildFly URLs that carries
 * {@code org.jboss.vfs.VirtualFile} in its fields and signatures and matches no URL outside an
 * application server. It loads without its absent dependency, so the whole class is deleted.
 *
 * <p>This is native behavior owned by the extension for a library the runtime already uses. It is
 * not hand-rolled native support for a dependency: no jars are added and no reflection or resource
 * metadata is written. A dependency the native image needs is carried by its own Quarkus or
 * Quarkiverse extension, or kept out of the native build behind a maven profile.
 *
 * @author Andrey Santrosyan
 * @since 0.1 (2026-09-23)
 */
final class NativeSubstitutions {
    private NativeSubstitutions() {}
}

@Delete
@TargetClass(className = "org.reflections.vfs.JbossDir")
final class Target_org_reflections_vfs_JbossDir {
}
