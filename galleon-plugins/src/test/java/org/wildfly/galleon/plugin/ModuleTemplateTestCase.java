/*
 * Copyright The WildFly Authors
 * SPDX-License-Identifier: Apache-2.0
 */
package org.wildfly.galleon.plugin;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Set;

import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import static org.junit.Assert.assertEquals;

public class ModuleTemplateTestCase {

    @Rule
    public TemporaryFolder temp = new TemporaryFolder();

    @Test
    public void moduleIdIsNameAndSlotDefaultingToMain() throws Exception {
        assertEquals("org.foo:main",
                template("<module xmlns=\"urn:jboss:module:1.9\" name=\"org.foo\"/>").getModuleId());
        assertEquals("org.foo:2.0",
                template("<module xmlns=\"urn:jboss:module:1.1\" name=\"org.foo\" slot=\"2.0\"/>").getModuleId());
    }

    @Test
    public void dependencyModuleIdsIncludeModuleDependenciesOnly() throws Exception {
        final ModuleTemplate template = template(
                "<module xmlns=\"urn:jboss:module:1.9\" name=\"org.foo\">"
                + "<resources><artifact name=\"${org.foo:foo}\"/></resources>"
                + "<dependencies>"
                + "<module name=\"org.bar\"/>"
                + "<module name=\"org.baz\" slot=\"1.0\" optional=\"true\" export=\"true\"/>"
                + "<system export=\"true\"><paths><path name=\"org/xml/sax\"/></paths></system>"
                + "</dependencies>"
                + "</module>");
        assertEquals(List.of("org.bar:main", "org.baz:1.0"), template.getDependencyModuleIds());
    }

    @Test
    public void exportedModuleIdsIncludeReexportedDependenciesOnly() throws Exception {
        final ModuleTemplate template = template(
                "<module xmlns=\"urn:jboss:module:1.9\" name=\"org.foo\">"
                + "<dependencies>"
                + "<module name=\"org.bar\"/>"
                + "<module name=\"org.baz\" slot=\"1.0\" export=\"true\"/>"
                + "<module name=\"org.qux\" export=\"false\"/>"
                + "<system export=\"true\"><paths><path name=\"org/xml/sax\"/></paths></system>"
                + "</dependencies>"
                + "</module>");
        assertEquals(Set.of("org.baz:1.0"), template.getExportedModuleIds());
    }

    /**
     * An {@code <exports>} element listing at least one include re-exports those
     * paths whatever the {@code export} attribute says, because the attribute is
     * only the default action of the path filter {@code <exports>} then refines.
     * The dependencies below are the real module.xml shapes this must cover.
     */
    @Test
    public void exportedModuleIdsFollowTheExportsElementWhateverTheExportAttribute() throws Exception {
        final ModuleTemplate template = template(
                "<module xmlns=\"urn:jboss:module:1.9\" name=\"org.root\">"
                + "<dependencies>"
                // jakarta/faces/api's shape: no export attribute, <include-set> exports.
                + "<module name=\"jakarta.faces.impl\">"
                + "<exports><include-set><path name=\"jakarta/faces\"/></include-set></exports>"
                + "</module>"
                // org/apache/cxf/services-sts's shape: no export attribute, <include> export.
                + "<module name=\"org.apache.cxf.ws-security\">"
                + "<exports><include path=\"org/apache/cxf/ws/security\"/></exports>"
                + "</module>"
                // org/omg/api's shape: export="false" plus <include-set> exports.
                + "<module name=\"javax.orb.api\" export=\"false\">"
                + "<exports><include-set><path name=\"org/omg\"/></include-set></exports>"
                + "</module>"
                // org/apache/cxf/impl's shape: export="true" plus an include-only <exports>.
                + "<module name=\"org.apache.cxf.impl\" export=\"true\">"
                + "<exports><include path=\"org/apache/cxf\"/></exports>"
                + "</module>"
                // excludes only: nothing is re-exported.
                + "<module name=\"org.x\">"
                + "<exports><exclude path=\"org/x/internal\"/></exports>"
                + "</module>"
                + "</dependencies>"
                + "</module>");
        assertEquals(Set.of("jakarta.faces.impl:main", "org.apache.cxf.ws-security:main",
                "javax.orb.api:main", "org.apache.cxf.impl:main"), template.getExportedModuleIds());
    }

    @Test
    public void moduleWithoutDependenciesHasNone() throws Exception {
        final ModuleTemplate template = template(
                "<module xmlns=\"urn:jboss:module:1.9\" name=\"org.foo\"/>");
        assertEquals(List.of(), template.getDependencyModuleIds());
        assertEquals(Set.of(), template.getExportedModuleIds());
    }

    @Test
    public void aliasDependsOnAndReexportsItsTarget() throws Exception {
        final ModuleTemplate template = template(
                "<module-alias xmlns=\"urn:jboss:module:1.9\" name=\"com.sun.xml.bind\""
                + " target-name=\"org.glassfish.jaxb\"/>");
        assertEquals("com.sun.xml.bind:main", template.getModuleId());
        assertEquals(List.of("org.glassfish.jaxb:main"), template.getDependencyModuleIds());
        assertEquals(Set.of("org.glassfish.jaxb:main"), template.getExportedModuleIds());
    }

    @Test
    public void aliasTargetIncludesExplicitSlot() throws Exception {
        final ModuleTemplate template = template(
                "<module-alias xmlns=\"urn:jboss:module:1.1\" name=\"org.foo\" slot=\"main\""
                + " target-name=\"org.bar\" target-slot=\"2.0\"/>");
        assertEquals(List.of("org.bar:2.0"), template.getDependencyModuleIds());
    }

    private int templateCount;

    private ModuleTemplate template(String xml) throws Exception {
        final Path file = temp.newFile("module" + templateCount++ + ".xml").toPath();
        Files.writeString(file, xml);
        return new ModuleTemplate(null, file, file);
    }
}
