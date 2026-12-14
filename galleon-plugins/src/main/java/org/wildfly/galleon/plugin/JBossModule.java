/*
 * Copyright The WildFly Authors
 * SPDX-License-Identifier: Apache-2.0
 */
package org.wildfly.galleon.plugin;

import java.util.List;
import java.util.Objects;
import java.util.Set;

import org.jboss.galleon.universe.maven.MavenArtifact;

/**
 * A provisioned JBoss Modules module, as declared by its {@code module.xml}:
 * the Maven artifacts it contains and the modules it depends on.
 *
 * <p>A {@code module-alias} is represented as a module with no artifacts whose
 * only dependency is its target.</p>
 *
 * @param id           the module identity, {@code name:slot}
 * @param artifacts    the Maven artifacts that are resources of the module, as recorded
 * @param dependencies the identities of the modules this module depends on
 * @param exports      the identities of the dependencies this module re-exports: a
 *                     dependency counts as re-exported when it is declared
 *                     {@code export="true"}, or when its {@code <exports>} element
 *                     lists at least one {@code <include>}; a subset of
 *                     {@code dependencies}
 */
public record JBossModule(String id, List<MavenArtifact> artifacts, List<String> dependencies, Set<String> exports) {

    private static final String DEFAULT_SLOT = "main";

    public JBossModule {
        Objects.requireNonNull(id, "id");
        artifacts = List.copyOf(Objects.requireNonNull(artifacts, "artifacts"));
        dependencies = List.copyOf(Objects.requireNonNull(dependencies, "dependencies"));
        exports = Set.copyOf(Objects.requireNonNull(exports, "exports"));
    }

    /**
     * Creates a module that re-exports none of its dependencies.
     */
    public JBossModule(String id, List<MavenArtifact> artifacts, List<String> dependencies) {
        this(id, artifacts, dependencies, Set.of());
    }

    /**
     * Returns a module identity, {@code name:slot}, with the slot defaulting to
     * {@code main}.
     *
     * @param name the module name
     * @param slot the module slot, or {@code null} for the default slot
     * @return the module identity
     */
    public static String id(String name, String slot) {
        return name + ':' + (slot == null || slot.isEmpty() ? DEFAULT_SLOT : slot);
    }
}
