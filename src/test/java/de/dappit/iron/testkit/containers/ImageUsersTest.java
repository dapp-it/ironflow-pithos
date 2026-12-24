// SPDX-License-Identifier: Apache-2.0
// Copyright (c) Dapp-IT Solutions GmbH in der Gründung

package de.dappit.iron.testkit.containers;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;
import org.junit.jupiter.api.Test;

class ImageUsersTest {

    @Test
    void theTableIsReadAndEveryRuleNamesANonRootUserAndGroup() throws IOException {
        List<ImageUsers.Rule> rules = ImageUsers.rules();
        assertThat(rules).as("the shipped table is read, not empty").hasSizeGreaterThan(8);
        for (ImageUsers.Rule rule : rules) {
            assertThat(rule.user()).as("%s runs as uid:gid, neither 0", rule.repository()).matches("[1-9][0-9]*:[1-9][0-9]*");
        }
        // The head of the table names every image the live test does not start.
        Set<ImageUsers.Rule> started = HardenedContainersLiveTest.cases().stream().map(HardenedContainersLiveTest.Case::name)
                .map(image -> rules.stream().filter(rule -> rule.matches(ImageUsers.repository(image), ImageUsers.tag(image)))
                        .findFirst().orElseThrow()).collect(Collectors.toSet());
        String without = rules.stream().filter(rule -> !started.contains(rule)).map(ImageUsers.Rule::repository)
                .collect(Collectors.joining(" and "));
        try (InputStream table = ImageUsers.class.getResourceAsStream(ImageUsers.RESOURCE)) {
            assertThat(new String(table.readAllBytes(), StandardCharsets.UTF_8)).contains("\n# It does not start " + without + ".\n");
        }
    }

    @Test
    void anImageGetsItsMeasuredUserAndTheNarrowerRuleWins() {
        assertThat(ImageUsers.of("postgres:18.6").user()).isEqualTo("999:999");
        assertThat(ImageUsers.of("postgres:latest").user()).isEqualTo("999:999");
        assertThat(ImageUsers.of("postgres:16-alpine").user()).as("alpine's postgres is uid 70").isEqualTo("70:70");
        assertThat(ImageUsers.of("mysql:9.7.4").user()).isEqualTo("999:999");
        assertThat(ImageUsers.of("apachepulsar/pulsar:4.2.2").user()).isEqualTo("10000:10000");
        assertThat(ImageUsers.of("quay.io/keycloak/keycloak:26.6.4").user()).as("a group of its own, not group 0").isEqualTo("1000:10020");
        assertThat(ImageUsers.of("nginx:1.31.8-alpine@sha256:785835ea65db4bba6f021acc0f3be91b0fef76a53fe41f8588c6698d2aed0606").user()).isEqualTo("101:101");
        assertThat(ImageUsers.of("redis:7-alpine").user()).as("the redis image's own user and its own group").isEqualTo("999:1000");
        assertThat(ImageUsers.of("redis:8").user()).as("Debian numbers the same group 999").isEqualTo("999:999");
    }

    @Test
    void anImageWithoutATagIsRefusedWhereItsUserDependsOnTheTagAndATagNobodyMeasuredHasNoLine() {
        for (String image : new String[] {"postgres", "postgres@sha256:abc", "redis@sha256:abc", "docker.io/library/nginx@sha256:abc"}) {
            assertThatThrownBy(() -> ImageUsers.of(image)).as(image).isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("'" + image + "' names no tag");
        }
        for (String debian : new String[] {"nginx:1.31", "caddy:2"}) {
            assertThatThrownBy(() -> ImageUsers.of(debian)).as(debian).hasMessageContaining("no measured non-root user");
        }
    }

    @Test
    void theNonRootStarRocksImageIsMeasuredUnderTheProductTagAndTheTestTag() {
        // the tests' image is built under a tag of its own, iron-flow-starrocks:test, so it never replaces a running one; a table
        // line narrowed to one tag would refuse it
        assertThat(ImageUsers.of("iron-flow-starrocks:test").user()).isEqualTo("10010:10010");
        assertThat(ImageUsers.of("iron-flow-starrocks").user()).isEqualTo("10010:10010");
    }

    @Test
    void vaultStartsWithoutSetcapAndChown() {
        ImageUsers.Decision vault = ImageUsers.of("hashicorp/vault:1.21");
        assertThat(vault.user()).isEqualTo("100:1000");
        assertThat(vault.env()).containsEntry("SKIP_SETCAP", "true").containsEntry("SKIP_CHOWN", "true");
    }

    @Test
    void aRegistryPrefixLibraryPathTagAndDigestDoNotChangeTheRepository() {
        assertThat(ImageUsers.repository("docker.io/library/postgres:16")).isEqualTo("postgres");
        assertThat(ImageUsers.repository("postgres@sha256:abc")).isEqualTo("postgres");
        assertThat(ImageUsers.repository("registry.local:5000/team/app:1")).isEqualTo("registry.local:5000/team/app");
        assertThat(ImageUsers.tag("caddy:2.11.9-alpine@sha256:003a")).isEqualTo("2.11.9-alpine");
        assertThat(ImageUsers.tag("postgres")).isEmpty();
        assertThat(ImageUsers.of("caddy:2.11.9-alpine@sha256:003a97808e781aa9f7e75cc2f43d34d461099031faf5e20faefb9f61126836f0").user())
                .isEqualTo("65534:65534");
    }

    @Test
    void anImageTheTableDoesNotNameIsRefusedNotGuessed() {
        assertThatThrownBy(() -> ImageUsers.of("someone/unmeasured:1")).isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("no measured non-root user").hasMessageContaining("someone/unmeasured:1");
        assertThatThrownBy(() -> ImageUsers.of("postgresql-extra:1")).as("a repository is matched whole, not by prefix")
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void rootBareUidsNamesAndGroupZeroAreRefused() {
        for (String bad : new String[] {"0:0", "0", "root", "1000", "1000:0", "0:1000", "postgres", "999:", "-1:5", " ", "",
                // Docker reads each of these as uid 0 or gid 0 (and a leading zero or a sign is no measured user)
                "00:1000", "+0:1000", "0000:1000", "-0:1000", "1000:00", "1000:+0", "1000:0000", "1000:-0", "+1000:1000", "01000:1000",
                "0o0:1000", "0x0:1000", "1000:0o0", "1000:0X0", "1000:0b0"}) {
            assertThatThrownBy(() -> ImageUsers.requireNumericNonRoot(bad)).as("'%s'", bad)
                    .isInstanceOf(IllegalArgumentException.class);
        }
        assertThatThrownBy(() -> ImageUsers.requireNumericNonRoot(null)).isInstanceOf(IllegalArgumentException.class);
        assertThat(ImageUsers.requireNumericNonRoot("10000:10000")).isEqualTo("10000:10000");
    }

    @Test
    void aTableWithARootLineOrABrokenLineDoesNotLoad() {
        assertThatThrownBy(() -> ImageUsers.parse("postgres | 0:0 |\n")).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> ImageUsers.parse("postgres | 999:0 |\n")).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> ImageUsers.parse("postgres | 999:999\n")).isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("image | uid:gid | env");
        assertThatThrownBy(() -> ImageUsers.parse("postgres | 999:999 | NOEQUALS\n")).isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> ImageUsers.parse("# only a comment\n")).isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("holds no rule");
    }
}
