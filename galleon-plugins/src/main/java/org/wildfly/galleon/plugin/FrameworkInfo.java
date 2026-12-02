/*
 * Copyright The WildFly Authors
 * SPDX-License-Identifier: Apache-2.0
 */
package org.wildfly.galleon.plugin;

import java.util.Objects;

/**
 * SBOM identity of a feature-pack that is reported as a framework. A
 * {@link CpeResolutionMode#LOCAL} feature-pack that defines a cpe, a name and a purl has such an identity.
 * The publisher is optional.
 * It is reported in the SBOM as a framework that provides the artifacts it contributes.
 * A framework also reports the components that are not part of any product but selected by the user
 * at provisioning time, see {@link #ofUserSelection}. It has then no cpe.
 */
class FrameworkInfo {

    static final String UNKNOWN_VERSION = "unknown";
    static final String USER_SELECTION_NAME = "user-selected-components";

    private final String cpe;
    private final String name;
    private final String purl;
    private final String publisher;
    private final String version;

    /**
     * @param cpe the cpe, can be {@code null}.
     * @param publisher the publisher, can be {@code null}.
     * @param version the feature-pack version. The version of the purl, if it has one, is the version of the
     * framework. Otherwise {@code version} is used, or {@link #UNKNOWN_VERSION} if it is {@code null}, and is
     * appended to the purl.
     */
    FrameworkInfo(String cpe, String name, String purl, String publisher, String version) {
        this.cpe = cpe;
        this.name = Objects.requireNonNull(name);
        this.publisher = publisher;
        final int at = purl.indexOf('@');
        if (at >= 0) {
            this.version = purlVersion(purl, at);
            this.purl = purl;
        } else {
            this.version = version == null ? UNKNOWN_VERSION : version.toLowerCase();
            this.purl = purl + "@" + this.version;
        }
    }

    /** The version of a purl, without its qualifiers and subpath. */
    private static String purlVersion(String purl, int at) {
        int end = purl.length();
        for (char c : new char[] {'?', '#'}) {
            final int i = purl.indexOf(c, at);
            if (i >= 0 && i < end) {
                end = i;
            }
        }
        return purl.substring(at + 1, end);
    }

    /**
     * @param mode the resolution mode, {@code null} is the same as {@link CpeResolutionMode#LOCAL}.
     * @return the identity of the feature-pack, or {@code null} if the feature-pack has none: its resolution mode
     * is not {@link CpeResolutionMode#LOCAL}, or the cpe, the name or the purl is not set. The name and the purl
     * are always set by the {@code build-feature-pack} goal when it sets a cpe.
     */
    static FrameworkInfo of(CpeResolutionMode mode, String cpe, String name, String purl, String publisher, String version) {
        if ((mode != null && !CpeResolutionMode.LOCAL.equals(mode)) || cpe == null || name == null || purl == null) {
            return null;
        }
        return new FrameworkInfo(cpe, name, purl, publisher, version);
    }

    /**
     * The framework that provides the components that are not part of any product but selected by the user at
     * provisioning time (for example the artifacts whose coordinates are completely defined by the user
     * selection of layers). It has no cpe.
     *
     * @param version the version of the server, can be {@code null}. It is normalized as the version of the
     * purl of the main component (for example {@code 8.2 Beta} is {@code 8.2-beta}).
     */
    static FrameworkInfo ofUserSelection(String version) {
        return new FrameworkInfo(null, USER_SELECTION_NAME, "pkg:generic/" + USER_SELECTION_NAME, null,
                version == null ? null : SbomArtifactRecorder.slug(version));
    }

    /** @return the cpe, {@code null} if not set. */
    String getCpe() {
        return cpe;
    }

    String getName() {
        return name;
    }

    String getPurl() {
        return purl;
    }

    /** @return the publisher, {@code null} if not set. */
    String getPublisher() {
        return publisher;
    }

    String getVersion() {
        return version;
    }
}
