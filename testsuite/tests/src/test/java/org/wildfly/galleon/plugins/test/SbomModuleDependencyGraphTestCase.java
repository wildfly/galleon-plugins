/*
 * Copyright The WildFly Authors
 * SPDX-License-Identifier: Apache-2.0
 */
package org.wildfly.galleon.plugins.test;

import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;

import org.cyclonedx.model.Bom;
import org.cyclonedx.model.Component;
import org.cyclonedx.model.Dependency;
import org.cyclonedx.model.Property;
import org.cyclonedx.parsers.JsonParser;
import org.junit.Test;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;

/**
 * Verifies that the SBOM's dependency graph is derived from module.xml: the
 * extra module (wildfly-common) depends on, and re-exports, the product module
 * (product-conf) through a module alias, and depends on the JDK module
 * {@code java.xml}, which contributes nothing. The extra module also has a
 * mutual dependency with a second module, extra-b (jboss-logging): this
 * two-member cycle in module.xml is what must not strand either member,
 * unreachable from {@code metadata.component} by walking {@code dependsOn}.
 */
public class SbomModuleDependencyGraphTestCase {

    private static final String DEPENDENT = "wildfly-common";
    private static final String DEPENDENCY = "wildfly-galleon-plugins-base-feature-pack-product-conf";
    private static final String CYCLE_MEMBER = "jboss-logging";

    @Test
    public void provisionedServerSbomRecordsModuleDependencies() throws Exception {
        assertModuleDependency(Paths.get(System.getProperty("server.sbom.install")).resolve("sbom.cdx.json"));
    }

    @Test
    public void sbomOnlySbomRecordsModuleDependencies() throws Exception {
        assertModuleDependency(Paths.get(System.getProperty("server.sbom.only.install")).resolve("sbom.cdx.json"));
    }

    private static void assertModuleDependency(Path sbom) throws Exception {
        final Bom bom = new JsonParser().parse(sbom.toFile());
        final Component dependent = findComponent(bom, DEPENDENT);
        final Component dependency = findComponent(bom, DEPENDENCY);
        final Component cycleMember = findComponent(bom, CYCLE_MEMBER);
        assertNotNull(DEPENDENT + " component", dependent);
        assertNotNull(DEPENDENCY + " component", dependency);
        assertNotNull(CYCLE_MEMBER + " component", cycleMember);

        // The extra module (wildfly-common) depends on both the product module,
        // reached (and re-exported) through the product-alias, and on extra-b
        // (its cycle partner).
        assertEquals(Set.of(dependency.getBomRef(), cycleMember.getBomRef()),
                dependsOn(bom, dependent.getBomRef()));
        assertEquals(Set.of(dependency.getBomRef()), exports(dependent));

        // jboss-modules:module names the module that owns the artifact: this is
        // the one SBOM fact this branch adds that no integration test checked.
        assertEquals(Set.of("org.wildfly.galleon-plugins.extra:main"), moduleIds(dependent));

        // The whole point: a dependency cycle in module.xml (extra <-> extra-b)
        // must not strand its members. Both wildfly-common and jboss-logging form
        // a source SCC of the top-level dependency graph (nothing outside the
        // cycle points into it), so the main component must depend on both,
        // directly, rather than dropping one as reachable only through the other.
        assertEquals(Set.of(dependent.getBomRef(), cycleMember.getBomRef()),
                dependsOn(bom, bom.getMetadata().getComponent().getBomRef()));
    }

    private static Set<String> exports(Component component) {
        if (component.getProperties() == null) {
            return Set.of();
        }
        return component.getProperties().stream()
                .filter(p -> "jboss-modules:exports".equals(p.getName()))
                .map(Property::getValue)
                .collect(Collectors.toSet());
    }

    private static Set<String> moduleIds(Component component) {
        if (component.getProperties() == null) {
            return Set.of();
        }
        return component.getProperties().stream()
                .filter(p -> "jboss-modules:module".equals(p.getName()))
                .map(Property::getValue)
                .collect(Collectors.toSet());
    }

    private static Set<String> dependsOn(Bom bom, String ref) {
        final List<Dependency> dependencies = bom.getDependencies();
        if (dependencies == null) {
            return null;
        }
        return dependencies.stream()
                .filter(d -> ref.equals(d.getRef()))
                .findFirst()
                .map(d -> d.getDependencies() == null ? Set.<String>of()
                        : d.getDependencies().stream().map(Dependency::getRef).collect(Collectors.toSet()))
                .orElse(null);
    }

    private static Component findComponent(Bom bom, String name) {
        if (bom.getComponents() == null) {
            return null;
        }
        return bom.getComponents().stream()
                .filter(c -> name.equals(c.getName()))
                .findFirst().orElse(null);
    }
}
