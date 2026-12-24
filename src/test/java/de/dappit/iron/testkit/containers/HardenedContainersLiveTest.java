// SPDX-License-Identifier: Apache-2.0
// Copyright (c) Dapp-IT Solutions GmbH in der Gründung

package de.dappit.iron.testkit.containers;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.github.dockerjava.api.model.HostConfig;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Stream;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestFactory;
import org.junit.jupiter.api.DynamicTest;
import org.testcontainers.DockerClientFactory;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.Container.ExecResult;
import org.testcontainers.containers.wait.strategy.Wait;
import org.testcontainers.postgresql.PostgreSQLContainer;
import org.testcontainers.mysql.MySQLContainer;
import org.testcontainers.pulsar.PulsarContainer;
import org.testcontainers.utility.DockerImageName;
import org.testcontainers.vault.VaultContainer;

/**
 * Every image of {@code image-users.txt} but caddy and iron-flow-starrocks, started THROUGH the helper against the real engine:
 * the measured user in the table is what the process runs as, with no capability and no privilege gain, and the service comes
 * up as it (a table line that does not start its image fails here, not in a module's suite an hour later). The same start
 * proves the data folders of {@code image-data.txt}: each is a tmpfs owned by that user, the engine's own data
 * directory lies in one of them and the engine wrote into it; a container that names {@code dataOnDisk} keeps the image's disk,
 * and a test's own tmpfs on the folder is not replaced.
 */
@Tag("docker")
class HardenedContainersLiveTest {

    /** uid, gid, effective capabilities and NoNewPrivs of PID 1 (its status file; tests read it as the container user). */
    private static Map<String, String> status(GenericContainer<?> c) throws Exception {
        ExecResult r = c.execInContainer("sh", "-c", "cat /proc/1/status");
        assertThat(r.getExitCode()).as(r.getStderr()).isZero();
        Map<String, String> out = new java.util.HashMap<>();
        for (String line : r.getStdout().split("\n")) {
            String[] kv = line.split(":\\s*", 2);
            if (kv.length == 2) {
                out.put(kv[0], kv[1].strip());
            }
        }
        return out;
    }

    private static void assertHardened(GenericContainer<?> c, String uidGid) throws Exception {
        Map<String, String> s = status(c);
        String[] want = uidGid.split(":");
        assertThat(s.get("Uid").split("\\s+")).as("real, effective, saved and fs uid of PID 1").containsOnly(want[0]);
        assertThat(s.get("Gid").split("\\s+")).as("every gid of PID 1").containsOnly(want[1]);
        assertThat(s.get("CapEff")).as("no effective capability").isEqualTo("0000000000000000");
        assertThat(s.get("CapPrm")).as("no permitted capability").isEqualTo("0000000000000000");
        assertThat(s.get("CapBnd")).as("an empty bounding set: cap_drop ALL").isEqualTo("0000000000000000");
        assertThat(s.get("NoNewPrivs")).as("no-new-privileges").isEqualTo("1");
        assertThat(c.getContainerInfo().getConfig().getLabels()).containsEntry(HardenedContainers.RUN_LABEL,
                HardenedContainers.runId(System::getenv));
    }

    private static final String REDIS_ON_DEBIAN = "redis:8@sha256:1a83f8503a70bf0197c8a1dbf96a12ade5954714e9170955cc6e9159431b7a71";

    record Case(String name, java.util.concurrent.Callable<GenericContainer<?>> container, String user) {
    }

    /** Every image as this test starts it; {@code StartupWaitsTest} reads a case's wait without Docker. */
    @SuppressWarnings({"rawtypes", "resource"})
    static List<Case> cases() {
        return List.of(
                new Case("postgres:16", () -> HardenedContainers.nonRoot(new PostgreSQLContainer("postgres:16")), "999:999"),
                new Case("postgres:16-alpine", () -> HardenedContainers.nonRoot(new PostgreSQLContainer("postgres:16-alpine")), "70:70"),
                new Case("postgres:18.6@sha256:e3d24f6906d0760bf4da0dae872415391ededefad23fd471c47dc53b0ddf3c42", () -> HardenedContainers.nonRoot(new PostgreSQLContainer(
                        DockerImageName.parse("postgres:18.6@sha256:e3d24f6906d0760bf4da0dae872415391ededefad23fd471c47dc53b0ddf3c42")
                                .asCompatibleSubstituteFor("postgres"))), "999:999"),
                new Case("mysql:9.7.4", () -> HardenedContainers.nonRoot(new MySQLContainer("mysql:9.7.4")
                        .withStartupTimeoutSeconds(StartupWaits.MYSQL_SECONDS)), "999:999"),
                new Case("hashicorp/vault:1.19", () -> HardenedContainers.nonRoot(
                        new VaultContainer<>("hashicorp/vault:1.19").withVaultToken("root")), "100:1000"),
                new Case("hashicorp/vault:1.21", () -> HardenedContainers.nonRoot(
                        new VaultContainer<>("hashicorp/vault:1.21").withVaultToken("root")), "100:1000"),
                new Case("apachepulsar/pulsar:4.2.2", () -> HardenedContainers.nonRoot(
                        new PulsarContainer(DockerImageName.parse("apachepulsar/pulsar:4.2.2")).withStartupTimeout(Duration.ofMinutes(4))),
                        "10000:10000"),
                new Case("redis:7-alpine", () -> HardenedContainers.nonRoot(new GenericContainer<>("redis:7-alpine")
                        .withExposedPorts(6379).waitingFor(Wait.forLogMessage(".*Ready to accept connections.*", 1)
                        .withStartupTimeout(Duration.ofMinutes(1)))), "999:1000"),
                new Case(REDIS_ON_DEBIAN, () -> HardenedContainers.nonRoot(new GenericContainer<>(REDIS_ON_DEBIAN)
                        .withExposedPorts(6379).waitingFor(Wait.forLogMessage(".*Ready to accept connections.*", 1)
                        .withStartupTimeout(Duration.ofMinutes(1)))), "999:999"),
                new Case("nginx:1.31.8-alpine@sha256:785835ea65db4bba6f021acc0f3be91b0fef76a53fe41f8588c6698d2aed0606", () -> HardenedContainers.nonRoot(new GenericContainer<>("nginx:1.31.8-alpine@sha256:785835ea65db4bba6f021acc0f3be91b0fef76a53fe41f8588c6698d2aed0606")
                        .withCommand("sh", "-c", "sleep 600")), "101:101"),
                new Case("quay.io/keycloak/keycloak:26.6.4", () -> HardenedContainers.nonRoot(new GenericContainer<>(
                        "quay.io/keycloak/keycloak:26.6.4").withCommand("start-dev").withEnv("KC_HTTP_PORT", "8080")
                        .withExposedPorts(8080).waitingFor(Wait.forLogMessage(".*Listening on.*", 1)
                        .withStartupTimeout(Duration.ofMinutes(3)))), "1000:10020"));
    }

    /** The images whose engine writes into its data folder while it starts (a dev-mode Vault keeps its data in memory and writes none). */
    private static final Set<String> WRITES_ON_START = Set.of("postgres", "mysql", "apachepulsar/pulsar", "quay.io/keycloak/keycloak");

    /** The mount of {@code folder} as the container's kernel lists it: {@code [filesystem type, options]}, or null when nothing is mounted there. */
    private static String[] mountOf(GenericContainer<?> c, String folder) throws Exception {
        ExecResult r = c.execInContainer("cat", "/proc/mounts");
        assertThat(r.getExitCode()).as(r.getStderr()).isZero();
        for (String line : r.getStdout().split("\n")) {
            String[] f = line.split(" ");
            if (f.length > 3 && f[1].equals(folder)) {
                return new String[] {f[2], f[3]};
            }
        }
        return null;
    }

    private static String run(GenericContainer<?> c, String... command) throws Exception {
        ExecResult r = c.execInContainer(command);
        assertThat(r.getExitCode()).as(String.join(" ", command) + ": " + r.getStderr()).isZero();
        return r.getStdout().strip();
    }

    /** Every data folder of the image: a tmpfs, owned by {@code uidGid}, bounded, and where the engine's own data directory lies. */
    private static void assertDataOnTmpfs(GenericContainer<?> c, String image, String uidGid) throws Exception {
        List<ImageData.Folder> folders = ImageData.of(image);
        assertThat(folders).as("image-data.txt names a folder for " + image).isNotEmpty();
        for (ImageData.Folder folder : folders) {
            String[] mount = mountOf(c, folder.path());
            assertThat(mount).as(folder.path() + " is a mount point of " + image).isNotNull();
            assertThat(mount[0]).as(folder.path() + " filesystem").isEqualTo("tmpfs");
            assertThat(mount[1]).as(folder.path() + " options (size is a ceiling the kernel lists in k)").contains("size=");
            assertThat(run(c, "stat", "-c", "%u:%g", folder.path())).as(folder.path() + " owner").isEqualTo(uidGid);
        }
        if (WRITES_ON_START.contains(ImageUsers.repository(image))) {
            for (ImageData.Folder folder : folders) {
                assertThat(run(c, "ls", "-A", folder.path())).as("the engine wrote into " + folder.path()).isNotEmpty();
            }
        }
        if (ImageUsers.repository(image).equals("postgres")) {
            String pgdata = run(c, "sh", "-c", "echo \"$PGDATA\"");
            assertThat(folders).as("PGDATA " + pgdata + " lies in a tmpfs folder").anyMatch(f -> pgdata.equals(f.path())
                    || pgdata.startsWith(f.path() + "/"));
            run(c, "test", "-s", pgdata + "/PG_VERSION");
        }
    }

    @TestFactory
    Stream<DynamicTest> everyTestImageStartsAsItsMeasuredNonRootUser() {
        return cases().stream().map(c -> DynamicTest.dynamicTest(c.name(), () -> {
            try (GenericContainer<?> container = c.container().call()) {
                assertThat(container.getDockerImageName()).as("the case is named after the image it starts").isEqualTo(c.name());
                container.start();
                assertHardened(container, c.user());
                if (!ImageData.of(c.name()).isEmpty()) {
                    assertDataOnTmpfs(container, c.name(), c.user());
                }
            }
        }));
    }

    /** A modifier the test adds last makes the container root: the engine is never asked to create it. */
    @Test
    void aContainerALaterModifierWeakensIsNeverCreated() {
        String name = "weakened-" + UUID.randomUUID();
        try (GenericContainer<?> c = HardenedContainers.nonRoot(new GenericContainer<>("redis:7-alpine"))
                .withCreateContainerCmdModifier(cmd -> cmd.withName(name).withUser("0:0").withHostConfig(new HostConfig()))) {
            assertThatThrownBy(c::start).hasStackTraceContaining("the user is '0:0'").hasStackTraceContaining("cap_drop is not ALL");
            assertThat(c.getContainerId()).isNull();
            assertThat(DockerClientFactory.instance().client().listContainersCmd().withShowAll(true).withNameFilter(List.of(name)).exec()).isEmpty();
        }
    }

    /** The opt-out: a container that names the disk keeps the image's own folder (not tmpfs) and carries the reason. */
    @Test
    @SuppressWarnings({"rawtypes", "resource"})
    void aContainerThatNamesTheDiskKeepsTheImagesFolderOnTheDiskWithItsReason() throws Exception {
        String reason = "this test reads the data folder from another container";
        try (GenericContainer<?> c = HardenedContainers.dataOnDisk(HardenedContainers.nonRoot(new PostgreSQLContainer("postgres:16-alpine")), reason)) {
            c.start();
            assertHardened(c, "70:70");
            String[] mount = mountOf(c, "/var/lib/postgresql/data");
            assertThat(mount == null ? "overlay" : mount[0]).as("the data folder is on the container's disk or an anonymous volume, not tmpfs")
                    .isNotEqualTo("tmpfs");
            assertThat(c.getContainerInfo().getConfig().getLabels()).containsEntry(HardenedContainers.DATA_ON_DISK_LABEL, reason);
        }
    }

    /** A test's own tmpfs on the folder is the test's choice: it keeps its size and is not replaced by the table's. */
    @Test
    @SuppressWarnings({"rawtypes", "resource"})
    void aTestsOwnTmpfsOnTheFolderIsNotReplaced() throws Exception {
        try (GenericContainer<?> c = HardenedContainers.nonRoot(new PostgreSQLContainer("postgres:16-alpine")
                .withTmpFs(Map.of("/var/lib/postgresql/data", "uid=70,gid=70,mode=0700,size=96m")))) {
            c.start();
            String[] mount = mountOf(c, "/var/lib/postgresql/data");
            assertThat(mount).isNotNull();
            assertThat(mount[0]).isEqualTo("tmpfs");
            assertThat(mount[1]).as("the kernel lists 96m as 98304k; the table's 2g would be 2097152k").contains("size=98304k");
        }
    }
}
