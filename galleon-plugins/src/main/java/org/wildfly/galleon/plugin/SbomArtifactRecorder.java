/*
 * Copyright The WildFly Authors
 * SPDX-License-Identifier: Apache-2.0
 */
package org.wildfly.galleon.plugin;

import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.file.FileSystem;
import java.nio.file.FileSystems;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.jar.Attributes;
import java.util.jar.JarFile;
import java.util.jar.Manifest;
import java.util.stream.Stream;
import java.util.zip.GZIPOutputStream;

import dev.cyberstamp.maven.assembly.sbom.AssemblyComponent;
import dev.cyberstamp.maven.assembly.sbom.AssemblyComponents;
import dev.cyberstamp.maven.assembly.sbom.AssemblyMetadata;
import dev.cyberstamp.maven.assembly.sbom.ArtifactCoords;
import dev.cyberstamp.maven.assembly.sbom.BomMerger;
import dev.cyberstamp.maven.assembly.sbom.BomReader;
import dev.cyberstamp.maven.assembly.sbom.BomRenderer;
import dev.cyberstamp.maven.assembly.sbom.BomWriter;
import dev.cyberstamp.maven.assembly.sbom.ComponentId;
import dev.cyberstamp.maven.assembly.sbom.ComponentProperty;
import dev.cyberstamp.maven.assembly.sbom.DependencyEdge;
import dev.cyberstamp.maven.assembly.sbom.GenericPackageRef;
import dev.cyberstamp.maven.assembly.sbom.LicenseSource;
import dev.cyberstamp.maven.assembly.sbom.PackageComponent;
import dev.cyberstamp.maven.assembly.sbom.ProductInfo;
import dev.cyberstamp.maven.assembly.sbom.SbomPipeline;
import dev.cyberstamp.maven.assembly.sbom.SchemaVersions;
import java.util.HashMap;
import org.cyclonedx.Version;
import org.cyclonedx.exception.GeneratorException;
import org.cyclonedx.model.Bom;
import org.cyclonedx.model.BomReference;
import org.cyclonedx.model.Component;
import org.cyclonedx.model.Dependency;
import org.cyclonedx.model.Property;
import org.wildfly.galleon.plugin.ComponentsFilter.Placement;
import org.jboss.galleon.MessageWriter;
import org.jboss.galleon.universe.maven.MavenArtifact;
import org.jboss.galleon.universe.maven.MavenUniverseException;

import static org.wildfly.galleon.plugin.WfInstallPlugin.INCOMPLETE_COORDS_IN_SBOM;
import static org.wildfly.galleon.plugin.WfInstallPlugin.SKIP_IN_SBOM;

/**
 * An {@link ArtifactRecorder} that produces a CycloneDX SBOM backed by the
 * assembly-sbom-core neutral component model.
 *
 * <p>Each recorded artifact is accumulated as a {@link PackageComponent} in an
 * {@link AssemblyComponents} model; shaded JARs (assembled on-the-fly from
 * multiple dependencies) become {@link PackageComponent}s with a
 * {@link GenericPackageRef} identity and their dependencies nested underneath.
 * At {@link #writeManifest()} the model is license-enriched (when a
 * {@link LicenseSource} has been set via {@link #setLicenseSource}), rendered to
 * a CycloneDX BOM by {@code BomRenderer}, augmented with any embedded SBOMs found inside resolved
 * JARs, and written by {@link BomWriter}.</p>
 *
 * <p>A dependency that appears only inside a shaded JAR (never recorded
 * independently) is not emitted as a top-level component; it survives only as a
 * nested child of the shaded component.</p>
 *
 * <p>JBoss Modules modules recorded via {@link #recordModule} contribute the
 * dependency graph: an artifact of a module depends on the other artifacts of
 * that module and on the artifacts of the modules it depends on. A dependency
 * module contributing no artifact to the SBOM (an alias, an aggregator, or one
 * whose artifacts were all filtered out) is passed through to its own
 * dependencies. Artifacts that are not part of any module (e.g. copied by a
 * task) have unknown dependencies.</p>
 *
 * <p>Read transitively, the graph over-approximates the classes visible to
 * each artifact at runtime — but only among the artifacts present in this
 * SBOM. It cannot represent what a dependency contributes when that module is
 * absent from the {@code modules} map (an optional dependency, one that was
 * not provisioned, or a JDK platform module), when all of a module's
 * artifacts were filtered out of the SBOM, or when a module resource root is
 * not a Maven artifact (no component to point at) — each of these contributes
 * nothing to the recorded graph. {@code <imports>} path filters and
 * {@code services="import"}/{@code services="export"} are not modelled
 * either.</p>
 *
 * <p>Re-exports are recorded as {@value #EXPORTS_PROPERTY} properties: each
 * artifact of a module carries one per bom-ref of an artifact the module
 * re-exports, transitively along the dependencies it re-exports — those
 * declared {@code export="true"} or whose {@code <exports>} element lists at
 * least one {@code <include>} or {@code <include-set>} (an alias re-exports
 * its target). The classes visible to an artifact at runtime are then those
 * of its {@code dependsOn} entries plus their {@value #EXPORTS_PROPERTY}
 * values, before import/export path filters.</p>
 *
 * <p>Each top-level component of a module's artifact carries a
 * {@value #MODULE_PROPERTY} property naming that module, so a consumer can
 * group artifacts by module. An artifact owned by more than one module
 * (possible for feature packs other than WildFly's) carries one such
 * property per owning module. An artifact that is not a resource of any
 * module (e.g. copied by a task) carries none.</p>
 */
public class SbomArtifactRecorder implements ArtifactRecorder {

    private static final String MAIN_GROUP_ID = "org.wildfly.galleon-plugins";
    private static final String MAIN_ARTIFACT_ID = "wildfly-galleon-plugins";

    /** Name of the component property listing the bom-refs of the artifacts its module re-exports. */
    public static final String EXPORTS_PROPERTY = "jboss-modules:exports";

    /** Name of the component property naming the id of a module an artifact is a resource of. */
    public static final String MODULE_PROPERTY = "jboss-modules:module";

    /** A recorded/cached Maven artifact awaiting model assembly. */
    private record RecordedArtifact(ArtifactCoords coords, String archivePath,
            String hash, boolean independent) {
    }

    /** A shaded (assembled) component awaiting model assembly. */
    private record ShadedComponent(String name, String version, String archivePath,
            List<ArtifactCoords> deps) {
    }

    private final Path stagedDir;
    private final Path outputPath;
    private final String format;
    private final boolean prettyPrint;
    private final boolean compress;
    private LicenseSource licenseSource;
    private Version schemaVersion;
    private String productCpe;
    private String componentName;
    private String componentPurl;

    private final List<RecordedArtifact> recorded = new ArrayList<>();
    private final List<ShadedComponent> shaded = new ArrayList<>();
    /** Coords recorded independently (module JARs, copy artifacts) via {@link #record}. */
    private final Set<ArtifactCoords> independentCoords = new HashSet<>();
    /** Coords appearing as a dependency of a shaded component. */
    private final Set<ArtifactCoords> shadedDependencyCoords = new HashSet<>();
    /** Resolved JAR paths for embedded-SBOM detection. */
    private final Map<ArtifactCoords, Path> resolvedJarPaths = new LinkedHashMap<>();
    /** Frameworks (keyed by purl) and the bom-refs of the components they provide, filled by {@link #buildModel}. */
    private final Map<String, FrameworkProvides> frameworks = new LinkedHashMap<>();
    private final MessageWriter log;
    private final ComponentsFilter filter;
    private final Map<ArtifactCoords, MavenArtifact> mavenArtifacts = new HashMap<>();
    /** Recorded modules by identity; the last recorded definition wins. */
    private final Map<String, JBossModule> modules = new LinkedHashMap<>();
    public SbomArtifactRecorder(Path stagedDir, Path outputPath, String format, boolean prettyPrint, boolean compress,
            ComponentsFilter filter,
            MessageWriter log) {
        this.stagedDir = stagedDir;
        this.outputPath = outputPath;
        this.format = format;
        this.prettyPrint = prettyPrint;
        this.compress = compress;
        this.filter = filter;
        this.log = log;
    }

    /**
     * Sets the license source used to enrich components at
     * {@link #writeManifest()}, or {@code null} to skip license resolution.
     *
     * @param licenseSource the license source, or {@code null}
     */
    public void setLicenseSource(LicenseSource licenseSource) {
        this.licenseSource = licenseSource;
    }

    /**
     * Sets the CycloneDX schema version to use for serialization, or
     * {@code null} to use the default (latest supported).
     *
     * @param schemaVersion the version string (e.g. "1.6"), or {@code null}
     */
    public void setSchemaVersion(String schemaVersion) {
        this.schemaVersion = schemaVersion != null && !schemaVersion.isBlank()
                ? SchemaVersions.resolve(schemaVersion) : null;
    }

    /**
     * Overrides the product CPE of the SBOM's main component. By default the CPE
     * is taken from the product-conf artifact or product module manifest; this
     * override exists for the exceptional case where that CPE is wrong and must be
     * corrected, or where the distribution carries none (e.g. JBoss EAP 7). When
     * {@code null}, the manifest-derived CPE (if any) is used.
     *
     * @param cpe the CPE 2.3 string to force, or {@code null} to use the manifest CPE
     */
    public void setProductCpe(String cpe) {
        this.productCpe = cpe != null && !cpe.isBlank() ? cpe : null;
    }

    /**
     * Overrides the {@code name} of the SBOM's main component (by default the product
     * name read from the distribution, e.g. {@code WildFly}). This gives the installation
     * an organization-specific identity.
     *
     * @param name the component name to force, or {@code null} to use the product name
     */
    public void setComponentName(String name) {
        this.componentName = name != null && !name.isBlank() ? name : null;
    }

    /**
     * Overrides the {@code purl} (and therefore the {@code bom-ref}) of the SBOM's main
     * component (by default {@code pkg:generic/<product>@<version>}). This gives the
     * installation a stable identity that application SBOMs can reference.
     *
     * @param purl the package URL to force, or {@code null} to use the product purl
     */
    public void setComponentPurl(String purl) {
        this.componentPurl = purl != null && !purl.isBlank() ? purl : null;
    }

    @Override
    public void record(MavenArtifact artifact, Path target) throws IOException {
        if (!toRecord(artifact)) {
            log.verbose("Artifact " + artifact + " is not recorded in the SBOM.");
            return;
        }
        final ArtifactCoords coords = toCoords(artifact);
        recorded.add(new RecordedArtifact(coords, relativize(target),
                computeHash(resolvedPath(artifact)), true));
        independentCoords.add(coords);
        stashJar(coords, artifact);
    }

    @Override
    public void recordExtractedJar(MavenArtifact artifact, Path target) throws MavenUniverseException, IOException {
        record(artifact, target);
    }

    @Override
    public void recordToolDependency(MavenArtifact artifact) {
        // provisioning tools are not part of the distribution — omit from the SBOM
    }

    @Override
    public void cache(MavenArtifact artifact, Path jarSrc) throws MavenUniverseException, IOException {
        if (!toRecord(artifact)) {
            log.verbose("Artifact " + artifact + " is not recorded in the SBOM, not provided by the feature-pack.");
            return;
        }
        final ArtifactCoords coords = toCoords(artifact);
        // cache() is a shaded-model resolution path; it does NOT confer
        // independence, so the artifact is emitted top-level only if also
        // record()ed.
        recorded.add(new RecordedArtifact(coords, null, computeHash(jarSrc), false));
        stashJar(coords, artifact);
    }

    public void recordShadedComponent(String toLocation, String version,
            Path target, List<MavenArtifact> dependencies) {
        final String name = deriveShadedName(toLocation);
        final String archivePath = (target != null && isInsideDistribution(target))
                ? relativize(target) : null;
        final List<ArtifactCoords> deps = new ArrayList<>(dependencies.size());
        for (MavenArtifact dep : dependencies) {
            final ArtifactCoords depCoords = toCoords(dep);
            deps.add(depCoords);
            shadedDependencyCoords.add(depCoords);
        }
        shaded.add(new ShadedComponent(name, version, archivePath, deps));
    }

    @Override
    public void recordModule(JBossModule module) {
        modules.put(module.id(), module);
    }

    @Override
    public void writeManifest() throws IOException {
        // Enrich and render through the shared core pipeline: the jar locator
        // enables shaded-artifact detection (e.g. angus-core inside angus-mail),
        // and the license source (set by the plugin) enables license resolution.
        final ProductRelease release = deriveProductRelease();
        final AssemblyComponents model = buildModel(release);
        final Bom bom = SbomPipeline.forModel(model)
                .jarLocator(resolvedJarPaths::get)
                .licenseSource(licenseSource)
                .render();
        mergeEmbeddedSboms(bom);
        addFrameworks(bom);
        addModuleExportProperties(bom);
        try {
            if (!Files.exists(outputPath.getParent())) {
                Files.createDirectories(outputPath.getParent());
            }
            BomWriter.write(bom, outputPath, format, prettyPrint, schemaVersion);
            if (compress) {
                final Path gzPath = outputPath.resolveSibling(outputPath.getFileName().toString() + ".gz");
                try {
                    try (InputStream in = Files.newInputStream(outputPath);
                         OutputStream out = new GZIPOutputStream(Files.newOutputStream(gzPath))) {
                        in.transferTo(out);
                    }
                } finally {
                    Files.deleteIfExists(outputPath);
                }
            }
        } catch (GeneratorException e) {
            throw new IOException("Failed to serialize CycloneDX BOM", e);
        }
    }

    /**
     * Assembles the accumulated recordings into the neutral model. Recorded and
     * cached artifacts become top-level {@link PackageComponent}s (except
     * shaded-only dependencies); each shaded component becomes a
     * {@link GenericPackageRef} component with its dependencies nested.
     */
    private AssemblyComponents buildModel(ProductRelease release) {
        final AssemblyComponents model = new AssemblyComponents();
        frameworks.clear();
        // Dependencies come from module.xml only: an artifact that belongs to a
        // module has its dependencies known (possibly none); any other artifact's
        // dependencies are unknown and must not be declared as an empty leaf entry
        // in the CycloneDX dependency graph.
        final Map<ArtifactCoords, List<String>> moduleIdsByCoords = moduleIdsByCoords();
        // One entry per recorded artifact at most, so size it up front rather
        // than rehashing it a dozen times on a full distribution.
        final Map<ArtifactCoords, ComponentId> idsByCoords = new HashMap<>((int) (recorded.size() / 0.75f) + 1);
        for (RecordedArtifact ra : recorded) {
            if (isShadedOnly(ra.coords())) {
                continue;
            }
            final Placement placement = filter.placeMavenArtifact(mavenArtifacts.get(ra.coords()), release);
            if (placement.included()) {
                final List<String> owningModules = moduleIdsByCoords.get(ra.coords());
                final PackageComponent component = PackageComponent.of(ra.coords(), ra.archivePath(), ra.hash(),
                        owningModules != null)
                        .withProperties(moduleProperties(owningModules));
                model.addComponent(component);
                provide(placement, ra.coords().toPurl().toString());
                // Copies of one artifact are merged into one component when rendered,
                // so an edge to or from any of them resolves to the merged component.
                idsByCoords.putIfAbsent(ra.coords(), component.id());
            }
        }
        warnMultiOwnerArtifacts(moduleIdsByCoords, idsByCoords.keySet());
        addModuleDependencyEdges(model, idsByCoords);
        for (ShadedComponent sc : shaded) {
            final Placement placement = filter.placeShaded(sc.name(), release);
            if (placement.included()) {
                provide(placement, new GenericPackageRef(sc.name(), sc.version()).toPurl().toString());
                final List<AssemblyComponent> nested = new ArrayList<>(sc.deps().size());
                for (ArtifactCoords dep : sc.deps()) {
                    nested.add(PackageComponent.of(dep, null, null, false));
                }
                model.addComponent(new PackageComponent(
                        new GenericPackageRef(sc.name(), sc.version()),
                        sc.archivePath(), null, List.of(), nested, false));
            }
        }
        model.setMetadata(buildMetadata(release));
        return model;
    }

    /** Remembers that the component identified by {@code bomRef} is provided by the placement's framework, if any. */
    private void provide(Placement placement, String bomRef) {
        final FrameworkInfo framework = placement.framework();
        if (framework != null) {
            frameworks.computeIfAbsent(framework.getPurl(), k -> new FrameworkProvides(framework)).provided().add(bomRef);
        }
    }

    /** A framework and the bom-refs of the components it provides. */
    private record FrameworkProvides(FrameworkInfo info, Set<String> provided) {
        FrameworkProvides(FrameworkInfo info) {
            this(info, new java.util.TreeSet<>());
        }
    }

    /**
     * Adds each framework as an excluded {@code framework} component. The
     * framework {@code provides} the components it contributes. The main
     * component depends on the framework, in addition to its dependencies on
     * all the components of the SBOM, including the provided ones.
     */
    private void addFrameworks(Bom bom) {
        if (frameworks.isEmpty()) {
            return;
        }
        final String mainRef = bom.getMetadata().getComponent().getBomRef();
        Dependency main = null;
        if (bom.getDependencies() != null) {
            for (Dependency d : bom.getDependencies()) {
                if (mainRef.equals(d.getRef())) {
                    main = d;
                    break;
                }
            }
        }
        if (main == null) {
            main = new Dependency(mainRef);
            bom.addDependency(main);
        }
        final List<Dependency> mainDeps = new ArrayList<>();
        if (main.getDependencies() != null) {
            mainDeps.addAll(main.getDependencies());
        }
        for (FrameworkProvides fp : frameworks.values()) {
            final FrameworkInfo info = fp.info();
            final Component framework = new Component();
            framework.setType(Component.Type.FRAMEWORK);
            framework.setBomRef(info.getPurl());
            framework.setName(info.getName());
            framework.setPublisher(info.getPublisher());
            framework.setVersion(info.getVersion());
            framework.setPurl(info.getPurl());
            framework.setCpe(info.getCpe());
            framework.setScope(Component.Scope.EXCLUDED);
            bom.addComponent(framework);

            final Dependency dep = new Dependency(info.getPurl());
            for (String ref : fp.provided()) {
                dep.addProvides(new BomReference(ref));
            }
            bom.addDependency(dep);

            mainDeps.add(new Dependency(info.getPurl()));
        }
        mainDeps.sort(java.util.Comparator.comparing(Dependency::getRef));
        main.setDependencies(mainDeps);
    }

    /**
     * Maps the coordinates of each artifact that is a resource of at least one
     * module to the ids of the modules that own it, in module-recording order.
     * An artifact owned by more than one module (possible for feature packs
     * other than WildFly's) keeps every owning module id: {@code idsByCoords}
     * also merges those modules' dependency edges into one component in that
     * case.
     */
    private Map<ArtifactCoords, List<String>> moduleIdsByCoords() {
        final Map<ArtifactCoords, List<String>> result = new LinkedHashMap<>();
        for (JBossModule module : modules.values()) {
            for (MavenArtifact artifact : module.artifacts()) {
                // Multi-owner artifacts are the exception, so one slot is enough.
                final List<String> ids = result.computeIfAbsent(toCoords(artifact), k -> new ArrayList<>(1));
                if (!ids.contains(module.id())) {
                    ids.add(module.id());
                }
            }
        }
        return result;
    }

    /**
     * Logs a warning for each multi-owner artifact that actually made it into
     * the SBOM. {@code moduleIdsByCoords} is built from every module's
     * artifacts regardless of the component filter, so an artifact filtered
     * out of the BOM (and for which no {@value #MODULE_PROPERTY} property is
     * ever recorded) must not be warned about.
     *
     * @param moduleIdsByCoords every module-resource artifact's owning module ids
     * @param coordsInBom the coordinates of artifacts that were actually recorded
     */
    private void warnMultiOwnerArtifacts(Map<ArtifactCoords, List<String>> moduleIdsByCoords,
            Set<ArtifactCoords> coordsInBom) {
        for (Map.Entry<ArtifactCoords, List<String>> entry : moduleIdsByCoords.entrySet()) {
            if (entry.getValue().size() > 1 && coordsInBom.contains(entry.getKey())) {
                log.print("WARNING: " + entry.getKey().toPurl() + " is a resource of more than one module "
                        + entry.getValue() + "; recording a " + MODULE_PROPERTY + " property for each.");
            }
        }
    }

    /**
     * Builds the {@value #MODULE_PROPERTY} properties naming the given owning
     * module ids, or an empty list when {@code moduleIds} is {@code null}
     * (the artifact is not a resource of any module).
     */
    private static List<ComponentProperty> moduleProperties(List<String> moduleIds) {
        if (moduleIds == null) {
            return List.of();
        }
        final List<ComponentProperty> properties = new ArrayList<>(moduleIds.size());
        for (String moduleId : moduleIds) {
            properties.add(new ComponentProperty(MODULE_PROPERTY, moduleId));
        }
        return properties;
    }

    /**
     * Adds an edge from each artifact of each module to every other artifact of
     * that module and to the artifacts visible through the module's
     * dependencies (see {@link #collectDependencyArtifacts}).
     */
    private void addModuleDependencyEdges(AssemblyComponents model, Map<ArtifactCoords, ComponentId> idsByCoords) {
        for (JBossModule module : modules.values()) {
            final List<ComponentId> members = componentIds(module, idsByCoords);
            if (members.isEmpty()) {
                continue;
            }
            addEdges(model, members, dependencyTargets(module, members, idsByCoords));
        }
    }

    /**
     * Returns the components an artifact of the module depends on: the module's
     * own components and those visible through its dependencies. A module
     * without dependencies yields its members as they are, so the walk's
     * collections are allocated only when there is something to walk.
     */
    private Collection<ComponentId> dependencyTargets(JBossModule module, List<ComponentId> members,
            Map<ArtifactCoords, ComponentId> idsByCoords) {
        if (module.dependencies().isEmpty()) {
            return members;
        }
        final Set<ComponentId> targets = new LinkedHashSet<>(members);
        final Set<String> visited = new HashSet<>();
        visited.add(module.id());
        for (String dependency : module.dependencies()) {
            collectDependencyArtifacts(dependency, idsByCoords, visited, targets);
        }
        return targets;
    }

    /** Adds an edge from each member to every target other than itself. */
    private static void addEdges(AssemblyComponents model, List<ComponentId> members,
            Collection<ComponentId> targets) {
        for (ComponentId member : members) {
            for (ComponentId target : targets) {
                if (!member.equals(target)) {
                    model.addDependencyEdge(new DependencyEdge(member, target));
                }
            }
        }
    }

    /**
     * Collects the components of a dependency module's artifacts. A module that
     * contributes none (an alias, an aggregator, or one whose artifacts were all
     * filtered out) is passed through to its own dependencies. A module that was
     * not provisioned (an optional dependency, a JDK platform module) contributes
     * nothing.
     *
     * <p>Recursive rather than iterative: recursion depth is bounded by the
     * number of modules (~490 for WildFly) and {@code visited} prevents
     * revisiting a module, so there is no practical risk of stack overflow.</p>
     */
    private void collectDependencyArtifacts(String moduleId, Map<ArtifactCoords, ComponentId> idsByCoords,
            Set<String> visited, Set<ComponentId> targets) {
        if (!visited.add(moduleId)) {
            return;
        }
        final JBossModule module = modules.get(moduleId);
        if (module == null) {
            return;
        }
        final List<ComponentId> members = componentIds(module, idsByCoords);
        if (!members.isEmpty()) {
            targets.addAll(members);
            return;
        }
        for (String dependency : module.dependencies()) {
            collectDependencyArtifacts(dependency, idsByCoords, visited, targets);
        }
    }

    /**
     * Adds an {@value #EXPORTS_PROPERTY} property to each top-level component of
     * a module's artifact for each artifact the module re-exports (see
     * {@link #collectReexportedArtifacts}). Module artifacts are top-level
     * components, whose bom-ref is their purl.
     */
    private void addModuleExportProperties(Bom bom) {
        // Indexing every component is worth it only if some module re-exports something.
        if (bom.getComponents() == null || !anyModuleExports()) {
            return;
        }
        final List<Component> components = bom.getComponents();
        final Map<String, Component> componentsByRef = new HashMap<>((int) (components.size() / 0.75f) + 1);
        for (Component component : components) {
            componentsByRef.put(component.getBomRef(), component);
        }
        final Map<Component, Set<String>> exportsByComponent = new LinkedHashMap<>();
        for (JBossModule module : modules.values()) {
            if (module.exports().isEmpty()) {
                continue;
            }
            final Set<String> exported = new TreeSet<>();
            final Set<String> visited = new HashSet<>();
            visited.add(module.id());
            collectReexportedArtifacts(module, componentsByRef, visited, exported);
            for (MavenArtifact artifact : module.artifacts()) {
                final String ref = toCoords(artifact).toPurl().toString();
                final Component component = componentsByRef.get(ref);
                if (component == null) {
                    continue;
                }
                for (String exportedRef : exported) {
                    if (!exportedRef.equals(ref)) {
                        exportsByComponent.computeIfAbsent(component, k -> new TreeSet<>()).add(exportedRef);
                    }
                }
            }
        }
        exportsByComponent.forEach(SbomArtifactRecorder::addExportProperties);
    }

    /** Whether any recorded module re-exports at least one of its dependencies. */
    private boolean anyModuleExports() {
        for (JBossModule module : modules.values()) {
            if (!module.exports().isEmpty()) {
                return true;
            }
        }
        return false;
    }

    /**
     * Appends one {@value #EXPORTS_PROPERTY} property per re-exported bom-ref to
     * the properties the component already carries.
     */
    private static void addExportProperties(Component component, Set<String> refs) {
        final List<Property> existing = component.getProperties();
        final List<Property> properties = new ArrayList<>((existing == null ? 0 : existing.size()) + refs.size());
        if (existing != null) {
            properties.addAll(existing);
        }
        for (String ref : refs) {
            final Property property = new Property();
            property.setName(EXPORTS_PROPERTY);
            property.setValue(ref);
            properties.add(property);
        }
        component.setProperties(properties);
    }

    /**
     * Collects the bom-refs of the artifacts a module re-exports: those of each
     * dependency it declares with {@code export="true"} and, transitively, of
     * what those re-export. A re-exported module whose artifacts are not in the
     * SBOM (an alias, or filtered out) contributes only its own re-exports; one
     * that was not provisioned contributes nothing.
     *
     * <p>Recursive rather than iterative: recursion depth is bounded by the
     * number of modules (~490 for WildFly) and {@code visited} prevents
     * revisiting a module, so there is no practical risk of stack overflow.</p>
     */
    private void collectReexportedArtifacts(JBossModule module, Map<String, Component> componentsByRef,
            Set<String> visited, Set<String> exported) {
        for (String exportedId : module.exports()) {
            if (!visited.add(exportedId)) {
                continue;
            }
            final JBossModule exportedModule = modules.get(exportedId);
            if (exportedModule == null) {
                continue;
            }
            for (MavenArtifact artifact : exportedModule.artifacts()) {
                final String ref = toCoords(artifact).toPurl().toString();
                if (componentsByRef.containsKey(ref)) {
                    exported.add(ref);
                }
            }
            collectReexportedArtifacts(exportedModule, componentsByRef, visited, exported);
        }
    }

    /** Returns the components of a module's artifacts that are in the SBOM. */
    private static List<ComponentId> componentIds(JBossModule module, Map<ArtifactCoords, ComponentId> idsByCoords) {
        final List<ComponentId> ids = new ArrayList<>(module.artifacts().size());
        for (MavenArtifact artifact : module.artifacts()) {
            final ComponentId id = idsByCoords.get(toCoords(artifact));
            if (id != null) {
                ids.add(id);
            }
        }
        return ids;
    }

    /**
     * A coordinate is shaded-only when it appears as a shaded dependency and was
     * never recorded independently; such an artifact must not be a top-level
     * component. Identity includes classifier and type (via {@link ArtifactCoords}
     * equality), so classifier variants are treated as distinct.
     */
    private boolean isShadedOnly(ArtifactCoords coords) {
        return shadedDependencyCoords.contains(coords) && !independentCoords.contains(coords);
    }

    private AssemblyMetadata buildMetadata(ProductRelease release) {
        final AssemblyMetadata md = new AssemblyMetadata();
        md.setHashAlgorithmSpec("SHA-256");
        // Record wildfly-galleon-plugins as the SBOM-generating tool (rather
        // than the underlying assembly-sbom-core engine used by default).
        md.setToolGroupId(MAIN_GROUP_ID);
        md.setToolArtifactId(MAIN_ARTIFACT_ID);
        md.setToolVersion(resolveToolVersion());
        // Main component: the provisioned product distribution, identified from
        // the distribution's own product-conf branding (WildFly / JBoss EAP).
        if (release != null) {
            md.setProjectArtifactId(release.name());
            md.setProjectVersion(release.version());
            md.setMainComponentPurl(syntheticProductPurl(release.name(), release.version()));
            // The CPE normally comes from the product manifest; a configured CPE
            // overrides it for the exceptional case where it must be corrected.
            final String cpe = productCpe != null ? productCpe : release.cpe();
            if (release.vendor() != null || cpe != null) {
                final ProductInfo product = new ProductInfo();
                if (release.vendor() != null) {
                    product.setPublisher(release.vendor());
                }
                if (cpe != null) {
                    product.setCpe(cpe);
                }
                md.setProduct(product);
            }
        } else {
            // No product branding available (e.g. a non-server provisioning):
            // fall back to a generic distribution identity.
            md.setProjectArtifactId("wildfly");
            md.setMainComponentPurl("pkg:generic/wildfly");
        }
        // Configured identity overrides whatever was derived from the distribution.
        if (componentName != null) {
            md.setProjectArtifactId(componentName);
        }
        if (componentPurl != null) {
            md.setMainComponentPurl(componentPurl);
        }
        return md;
    }

    /**
     * Builds a synthetic {@code pkg:generic} purl for the product distribution.
     * A distribution is not a Maven artifact, so its identity is derived from
     * the product release name and version rather than Maven coordinates.
     */
    private static String syntheticProductPurl(String name, String version) {
        return new GenericPackageRef(slug(name), slug(version)).toPurl().toString();
    }

    static String slug(String value) {
        return value.trim().toLowerCase(Locale.ROOT)
                .replaceAll("\\s+", "-")
                .replaceAll("[^a-z0-9.+_-]", "");
    }

    /** Product release branding read from the provisioned distribution. */
    record ProductRelease(String name, String version, String vendor, String cpe) {
    }

    /**
     * Derives the product release (name, version, vendor, build id) from the
     * distribution's product-conf artifact. WildFly/EAP feature packs contribute
     * an {@code org.jboss.as.product} module whose content is a Maven artifact
     * (artifactId ending {@code -product-conf}) whose manifest carries
     * {@code JBoss-Product-Release-Name}/{@code -Version} and, optionally,
     * {@code JBoss-Product-CPE}. That artifact is
     * recorded as a module dependency, so this works in both a full provision
     * and SBOM-only mode (where no modules or files are installed). Returns
     * {@code null} when no such artifact is present.
     */
    private ProductRelease deriveProductRelease() {
        for (Map.Entry<ArtifactCoords, Path> entry : resolvedJarPaths.entrySet()) {
            if (!isProductConfArtifact(entry.getKey())) {
                continue;
            }
            final ProductRelease release = productReleaseFromManifest(readJarManifest(entry.getValue()));
            if (release != null) {
                return release;
            }
        }
        // No product-conf artifact (e.g. JBoss EAP 7): best-effort fallback to the
        // provisioned product module manifest. This is only available in a full
        // provision — in SBOM-only mode no modules are installed, so it yields no
        // product branding.
        return readStagedProductManifest();
    }

    /**
     * Builds a {@link ProductRelease} from a product manifest's main attributes,
     * or {@code null} when the required release name/version are absent. Shared by
     * the product-conf artifact and the provisioned product module manifest.
     */
    private static ProductRelease productReleaseFromManifest(Attributes attrs) {
        if (attrs == null) {
            return null;
        }
        final String name = attrs.getValue("JBoss-Product-Release-Name");
        final String version = attrs.getValue("JBoss-Product-Release-Version");
        if (name == null || version == null) {
            return null;
        }
        return new ProductRelease(name, version,
                attrs.getValue("Implementation-Vendor"),
                attrs.getValue("JBoss-Product-CPE"));
    }

    /**
     * Reads the provisioned product module manifest
     * ({@code modules/system/layers/base/org/jboss/as/product/<slot>/dir/META-INF/MANIFEST.MF})
     * from the staged distribution, returning the first slot that carries a
     * release name/version, or {@code null} if none is present.
     */
    private ProductRelease readStagedProductManifest() {
        final Path productDir = stagedDir.resolve(
                Path.of("modules", "system", "layers", "base", "org", "jboss", "as", "product"));
        if (!Files.isDirectory(productDir)) {
            return null;
        }
        try (Stream<Path> slots = Files.list(productDir)) {
            for (Path slot : (Iterable<Path>) slots::iterator) {
                final Path mf = slot.resolve(Path.of("dir", "META-INF", "MANIFEST.MF"));
                if (!Files.isRegularFile(mf)) {
                    continue;
                }
                final ProductRelease release = productReleaseFromManifest(readManifestFile(mf));
                if (release != null) {
                    return release;
                }
            }
        } catch (IOException e) {
            // best-effort: no product branding
        }
        return null;
    }

    private static Attributes readManifestFile(Path manifestFile) {
        try (InputStream is = Files.newInputStream(manifestFile)) {
            return new Manifest(is).getMainAttributes();
        } catch (IOException e) {
            return null;
        }
    }

    /**
     * Whether a recorded artifact is the product-conf artifact that brands the
     * distribution, identified by the WildFly/EAP {@code *-product-conf}
     * artifactId convention on a plain (unclassified) JAR.
     */
    private static boolean isProductConfArtifact(ArtifactCoords coords) {
        final String artifactId = coords.artifactId();
        return artifactId != null && artifactId.endsWith("-product-conf")
                && "jar".equals(coords.type())
                && (coords.classifier() == null || coords.classifier().isEmpty());
    }

    private static Attributes readJarManifest(Path jar) {
        if (jar == null || !Files.exists(jar)) {
            return null;
        }
        try (JarFile jf = new JarFile(jar.toFile())) {
            final Manifest mf = jf.getManifest();
            return mf != null ? mf.getMainAttributes() : null;
        } catch (IOException e) {
            return null;
        }
    }

    /**
     * Merges any CycloneDX SBOM embedded inside a resolved JAR under that JAR's
     * component in the rendered BOM. The parent bom-ref is the component's PURL,
     * matching how {@link BomRenderer} assigns bom-refs.
     */
    private void mergeEmbeddedSboms(Bom bom) {
        for (var entry : resolvedJarPaths.entrySet()) {
            final Path jarPath = entry.getValue();
            if (jarPath == null || !Files.exists(jarPath)) {
                continue;
            }
            try {
                final Bom embedded = scanForEmbeddedSbom(jarPath);
                if (embedded == null) {
                    continue;
                }
                final String parentRef = entry.getKey().toPurl().toString();
                if (BomMerger.findComponentByBomRef(bom, parentRef) != null) {
                    BomMerger.mergeUnder(bom, parentRef, embedded);
                }
            } catch (Exception e) {
                // best-effort embedded-SBOM merge
            }
        }
    }

    private Bom scanForEmbeddedSbom(Path jarPath) {
        if (!jarPath.getFileName().toString().endsWith(".jar")) {
            return null;
        }
        try (FileSystem fs = FileSystems.newFileSystem(jarPath, (ClassLoader) null)) {
            Path root = fs.getPath("/");
            try (Stream<Path> walk = Files.walk(root)) {
                return walk
                        .filter(p -> {
                            String name = p.getFileName() == null ? "" : p.getFileName().toString();
                            return name.endsWith(".cdx.json") || name.endsWith(".cdx.xml");
                        })
                        .findFirst()
                        .map(p -> {
                            try (InputStream is = Files.newInputStream(p)) {
                                return BomReader.readBom(is);
                            } catch (Exception e) {
                                return null;
                            }
                        })
                        .orElse(null);
            }
        } catch (IOException e) {
            return null;
        }
    }

    private void stashJar(ArtifactCoords coords, MavenArtifact artifact) {
        final Path resolved = resolvedPath(artifact);
        if (resolved != null && Files.exists(resolved)) {
            resolvedJarPaths.put(coords, resolved);
        }
        // Filtering applies to MavenArtifact
        // We must keep a reference on it.
        mavenArtifacts.put(coords, artifact);
    }

    private Path resolvedPath(MavenArtifact artifact) {
        try {
            return artifact.getPath();
        } catch (Exception e) {
            return null;
        }
    }

    private boolean isInsideDistribution(Path target) {
        return target.toAbsolutePath().startsWith(stagedDir.toAbsolutePath());
    }

    private String relativize(Path target) {
        if (target == null) {
            return null;
        }
        final Path absTarget = target.toAbsolutePath();
        final Path absStagedDir = stagedDir.toAbsolutePath();
        if (!absTarget.startsWith(absStagedDir)) {
            return null;
        }
        return absStagedDir.relativize(absTarget).toString().replace(File.separatorChar, '/');
    }

    static String deriveShadedName(String toLocation) {
        String fileName = toLocation;
        final int lastSlash = toLocation.lastIndexOf('/');
        if (lastSlash >= 0) {
            fileName = toLocation.substring(lastSlash + 1);
        }
        if (fileName.endsWith(".jar")) {
            fileName = fileName.substring(0, fileName.length() - 4);
        }
        return fileName;
    }

    static ArtifactCoords toCoords(MavenArtifact artifact) {
        return new ArtifactCoords(
                artifact.getGroupId(),
                artifact.getArtifactId(),
                artifact.getVersion(),
                artifact.getExtension(),
                artifact.getClassifier());
    }

    private static String computeHash(Path file) {
        if (file == null || !Files.exists(file)) {
            return null;
        }
        try {
            final MessageDigest digest = MessageDigest.getInstance("SHA-256");
            try (InputStream is = Files.newInputStream(file)) {
                byte[] buf = new byte[8192];
                int n;
                while ((n = is.read(buf)) != -1) {
                    digest.update(buf, 0, n);
                }
            }
            return HexFormat.of().formatHex(digest.digest());
        } catch (NoSuchAlgorithmException | IOException e) {
            return null;
        }
    }

    private static String resolveToolVersion() {
        final String version = WfInstallPlugin.class.getPackage().getImplementationVersion();
        return version != null ? version : "dev";
    }

    private static boolean toRecord(MavenArtifact artifact) {
        // An artifact with incomplete coordinates is always recorded, the filter decides where it is
        // reported (or if it is skipped) once the release, and its CPE, is known.
        if (artifact.getMetadata().containsKey(INCOMPLETE_COORDS_IN_SBOM)) {
            return true;
        }
        String skip = artifact.getMetadata().get(SKIP_IN_SBOM);
        return skip == null || skip.equals("false");
    }
}
