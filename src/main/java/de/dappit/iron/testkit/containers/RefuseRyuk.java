// SPDX-License-Identifier: Apache-2.0
// Copyright (c) Dapp-IT Solutions GmbH in der Gründung

package de.dappit.iron.testkit.containers;

import org.testcontainers.utility.DockerImageName;
import org.testcontainers.utility.ImageNameSubstitutor;

/**
 * Ryuk starts in no JVM that has this kit, whatever the test calls first. {@link HardenedContainers#nonRoot}
 * refuses when a container is made, and that was too late: Testcontainers starts Ryuk at its first call to Docker, and for
 * ten test classes that call is {@code Network.newNetwork()}. A run without the build's switch (an editor, a script) started
 * it three times on 2026-12-18, privileged and with the engine's socket.
 *
 * <p>Testcontainers asks this class for the name of every image before it looks for it, Ryuk's included, so the refusal
 * stands before anything is created; after it Testcontainers keeps the failure and starts nothing else in that JVM. It is
 * found through {@code META-INF/services}, so a module needs no setting of its own. A build that names a substitutor of its own
 * ({@code TESTCONTAINERS_IMAGE_SUBSTITUTOR}) puts it in this one's place: let it call {@link #apply} first.
 * {@link HardenedContainers#nonRoot} refuses in a JVM where it does not.
 */
public final class RefuseRyuk extends ImageNameSubstitutor {

    static final String IMAGE = "testcontainers/ryuk";

    @Override
    public DockerImageName apply(DockerImageName image) {
        if (image.getUnversionedPart().endsWith(IMAGE)) {
            throw HardenedContainers.ryukRefused();
        }
        return image;
    }

    @Override
    protected String getDescription() {
        return "every image by its own name, Ryuk never (" + getClass().getSimpleName() + ")";
    }
}
