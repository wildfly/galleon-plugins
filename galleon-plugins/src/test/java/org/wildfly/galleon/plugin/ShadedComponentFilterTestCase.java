/*
 * Copyright 2016-2026 Red Hat, Inc. and/or its affiliates
 * and other contributors as indicated by the @author tags.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *   http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package org.wildfly.galleon.plugin;

import java.lang.reflect.Field;
import java.util.LinkedHashMap;
import java.util.Map;

import org.jboss.galleon.universe.FeaturePackLocation;
import org.jboss.galleon.universe.FeaturePackLocation.ProducerSpec;
import org.junit.Before;
import org.junit.Test;
import org.wildfly.galleon.plugin.SbomArtifactRecorder.ProductRelease;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

/**
 * Verifies that a shaded component is attributed to the feature-pack that provides it, so that the
 * CPE based filtering of the SBOM content can decide if it is reported.
 */
public class ShadedComponentFilterTestCase {

    private static final ProductRelease RELEASE_WITH_CPE =
            new ProductRelease("EAP", "8.1", "Red Hat", "cpe:/a:redhat:jboss_enterprise_application_platform:8.1");
    private static final ProductRelease RELEASE_WITHOUT_CPE = new ProductRelease("EAP", "8.1", "Red Hat", null);
    private static final String SHADED_LOCATION = "bin/wildfly-elytron-tool.jar";
    private static final ProducerSpec PRODUCER = FeaturePackLocation.fromString("org.foo:server@maven(org.jboss.universe:community-universe):1.0").getProducer();

    private WfInstallPlugin plugin;
    private ComponentsFilter filter;

    @Before
    public void setUp() throws Exception {
        plugin = new WfInstallPlugin();
        filter = plugin.new PluginComponentsFilter();
    }

    private void setCpeResolutionMode(CpeResolutionMode mode) throws Exception {
        final Field field = WfInstallPlugin.class.getDeclaredField("featurePackSboms");
        field.setAccessible(true);
        final Map<String, WfInstallPlugin.FeaturePackSbom> sboms = new LinkedHashMap<>();
        sboms.put(PRODUCER.toString(), new WfInstallPlugin.FeaturePackSbom(mode, null));
        field.set(plugin, sboms);
    }

    private String shadedName() {
        return SbomArtifactRecorder.deriveShadedName(SHADED_LOCATION);
    }

    @Test
    public void shadedWithoutRegisteredProducerIsNotReportedWhenCpeIsSet() throws Exception {
        setCpeResolutionMode(CpeResolutionMode.SERVER_PRODUCT_CONF);
        assertFalse(filter.placeShaded(shadedName(), RELEASE_WITH_CPE).included());
    }

    @Test
    public void shadedOfServerFeaturePackIsReportedWhenCpeIsSet() throws Exception {
        setCpeResolutionMode(CpeResolutionMode.SERVER_PRODUCT_CONF);
        plugin.registerShadedProducer(SHADED_LOCATION, PRODUCER);
        assertTrue(filter.placeShaded(shadedName(), RELEASE_WITH_CPE).included());
    }

    @Test
    public void shadedOfLocalFeaturePackIsNotReportedWhenCpeIsSet() throws Exception {
        setCpeResolutionMode(CpeResolutionMode.LOCAL);
        plugin.registerShadedProducer(SHADED_LOCATION, PRODUCER);
        assertFalse(filter.placeShaded(shadedName(), RELEASE_WITH_CPE).included());
    }

    @Test
    public void shadedIsReportedWhenNoCpe() throws Exception {
        setCpeResolutionMode(CpeResolutionMode.LOCAL);
        assertTrue(filter.placeShaded(shadedName(), RELEASE_WITHOUT_CPE).included());
    }
}
