// SPDX-License-Identifier: Apache-2.0
// Copyright (c) Dapp-IT Solutions GmbH in der Gründung

package de.dappit.iron.testkit.containers;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.testcontainers.postgresql.PostgreSQLContainer;

/** The example of the library's README runs as it stands there, against a real engine. */
class ReadmeExampleTest {

    private static final String README = "iron.library.readme";

    @Test
    @Tag("docker")
    void theExampleOfTheReadmeRuns() throws Exception {
        String user;
        // the README's example
        try (PostgreSQLContainer db = HardenedContainers.nonRoot(new PostgreSQLContainer("postgres:18.6"))) {
            db.start();
            user = db.execInContainer("id", "-u").getStdout().strip();
        }
        // the README's example
        assertThat(user).as("the user postgres of the image, not root").isEqualTo("999");
    }

    @Test
    @EnabledIfSystemProperty(named = README, matches = ".+", disabledReason = "only the library's own repository has this README, and its pom names it")
    void theReadmeShowsTheLinesBetweenTheTwoMarksWordForWord() throws IOException {
        String source = Files.readString(Path.of("src/test/java/de/dappit/iron/testkit/containers/ReadmeExampleTest.java"));
        String example = source.split("// the README's example\n")[1].stripIndent().stripTrailing();
        Path readme = Path.of(System.getProperty(README));
        assertThat(Files.readString(readme)).contains("```java\n" + example + "\n```\n");
    }
}
