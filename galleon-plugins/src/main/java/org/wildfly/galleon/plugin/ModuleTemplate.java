/*
 * Copyright The WildFly Authors
 * SPDX-License-Identifier: Apache-2.0
 */
package org.wildfly.galleon.plugin;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import nu.xom.Builder;
import nu.xom.Document;
import nu.xom.Element;
import nu.xom.Elements;
import nu.xom.ParsingException;
import nu.xom.Serializer;
import org.jboss.galleon.ProvisioningDescriptionException;
import org.jboss.galleon.runtime.PackageRuntime;
import org.jboss.galleon.universe.FeaturePackLocation.ProducerSpec;

/**
 * A module template, built from a module.xml template file.
 *
 * @author jdenise
 */
class ModuleTemplate {

    private final Element rootElement;
    private final Document document;
    private final Path targetPath;
    private final PackageRuntime pkg;
    ModuleTemplate(PackageRuntime pkg, Path moduleTemplate, Path targetPath) throws IOException, ProvisioningDescriptionException {
        final Builder builder = new Builder(false);
        try (BufferedReader reader = Files.newBufferedReader(moduleTemplate, StandardCharsets.UTF_8)) {
            document = builder.build(reader);
        } catch (ParsingException e) {
            throw new IOException("Failed to parse document", e);
        }
        rootElement = document.getRootElement();
        this.targetPath = targetPath;
        this.pkg = pkg;
    }

    ProducerSpec getProducerSpec() {
        return pkg.getFeaturePackFPID().getProducer();
    }

    String getName() {
        return rootElement.getAttributeValue("name");
    }

    Element getRootElement() {
        return rootElement;
    }

    Elements getArtifacts() {
        Elements artifacts = null;
        final Element resourcesElement = rootElement.getFirstChildElement("resources", rootElement.getNamespaceURI());
        if (resourcesElement != null) {
            artifacts = resourcesElement.getChildElements("artifact", rootElement.getNamespaceURI());
        }
        return artifacts;
    }

    /**
     * Returns this module's identity as {@code name:slot}, defaulting the slot
     * to {@code main}.
     */
    String getModuleId() {
        return JBossModule.id(getName(), rootElement.getAttributeValue("slot"));
    }

    /**
     * Returns the identities ({@code name:slot}) of the modules this module
     * depends on: its {@code <dependencies><module>} entries, or, for a
     * {@code module-alias}, its target. {@code <system>} dependencies (JDK paths)
     * are not modules and are not included.
     */
    List<String> getDependencyModuleIds() {
        if (isAlias()) {
            return List.of(aliasTargetId());
        }
        final Elements modules = dependencyModuleElements();
        if (modules == null) {
            return List.of();
        }
        final int moduleCount = modules.size();
        final List<String> ids = new ArrayList<>(moduleCount);
        for (int i = 0; i < moduleCount; i++) {
            ids.add(moduleId(modules.get(i)));
        }
        return ids;
    }

    /** Returns the identity ({@code name:slot}) a {@code module-alias} points at. */
    private String aliasTargetId() {
        return JBossModule.id(rootElement.getAttributeValue("target-name"),
                rootElement.getAttributeValue("target-slot"));
    }

    /** Returns the identity ({@code name:slot}) a {@code <dependencies><module>} entry names. */
    private static String moduleId(Element module) {
        return JBossModule.id(module.getAttributeValue("name"), module.getAttributeValue("slot"));
    }

    /**
     * Returns the identities ({@code name:slot}) of the dependencies this module
     * re-exports: those declared {@code export="true"}, and those whose
     * {@code <exports>} element lists at least one {@code <include>} or
     * {@code <include-set>}, regardless of the {@code export} attribute.
     * {@code ModuleXmlParser} builds the export path filter from the
     * {@code export} attribute as only its default action, then applies
     * {@code <exports>} on top, so a dependency can still re-export the paths it
     * lists even when {@code export} is absent or {@code false}; one whose
     * {@code <exports>} holds only excludes does not qualify. A
     * {@code module-alias} re-exports its target.
     */
    Set<String> getExportedModuleIds() {
        if (isAlias()) {
            return Set.of(aliasTargetId());
        }
        final Elements modules = dependencyModuleElements();
        if (modules == null) {
            return Set.of();
        }
        // Most modules re-export nothing, so the set is allocated on the first hit only.
        Set<String> ids = null;
        final int moduleCount = modules.size();
        for (int i = 0; i < moduleCount; i++) {
            final Element module = modules.get(i);
            if (Boolean.parseBoolean(module.getAttributeValue("export")) || hasIncludedExport(module)) {
                if (ids == null) {
                    ids = new LinkedHashSet<>();
                }
                ids.add(moduleId(module));
            }
        }
        return ids == null ? Set.of() : ids;
    }

    /**
     * Whether a dependency's {@code <exports>} element lists at least one
     * {@code <include>} or {@code <include-set>}.
     */
    private boolean hasIncludedExport(Element module) {
        final Element exports = module.getFirstChildElement("exports", rootElement.getNamespaceURI());
        if (exports == null) {
            return false;
        }
        return exports.getChildElements("include", rootElement.getNamespaceURI()).size() > 0
                || exports.getChildElements("include-set", rootElement.getNamespaceURI()).size() > 0;
    }

    /**
     * Returns the {@code <module>} elements of this module's {@code <dependencies>},
     * or {@code null} when it declares no dependencies. The XOM collection is
     * returned as is rather than copied into a list, so that iterating it costs
     * no extra allocation.
     */
    private Elements dependencyModuleElements() {
        final Element dependencies = rootElement.getFirstChildElement("dependencies", rootElement.getNamespaceURI());
        return dependencies == null ? null : dependencies.getChildElements("module", rootElement.getNamespaceURI());
    }

    private boolean isAlias() {
        return rootElement.getLocalName().equals("module-alias");
    }

    boolean isModule() {
        return rootElement.getLocalName().equals("module")
                || rootElement.getLocalName().equals("module-alias");
    }

    void store() throws IOException {
        // now serialize the result
        try (OutputStream outputStream = Files.newOutputStream(targetPath)) {
            new Serializer(outputStream).write(document);
        } catch (Throwable t) {
            try {
                Files.deleteIfExists(targetPath);
            } catch (Throwable t2) {
                t2.addSuppressed(t);
                throw t2;
            }
            throw t;
        }
    }
}
