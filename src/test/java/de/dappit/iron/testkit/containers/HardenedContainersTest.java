// SPDX-License-Identifier: Apache-2.0
// Copyright (c) Dapp-IT Solutions GmbH in der Gründung

package de.dappit.iron.testkit.containers;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.github.dockerjava.api.command.CreateContainerCmd;
import com.github.dockerjava.api.model.Bind;
import com.github.dockerjava.api.model.Capability;
import com.github.dockerjava.api.model.Device;
import com.github.dockerjava.api.model.DeviceRequest;
import com.github.dockerjava.api.model.HostConfig;
import com.github.dockerjava.api.model.Mount;
import com.github.dockerjava.api.model.MountType;
import com.github.dockerjava.api.model.Volume;
import java.lang.reflect.Proxy;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;
import java.util.function.Function;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.lifecycle.Startable;
import org.testcontainers.shaded.com.github.dockerjava.core.command.CreateContainerCmdImpl;
import org.testcontainers.utility.DockerImageName;
import org.testcontainers.utility.ImageNameSubstitutor;

/** The decision, judged without a Docker daemon: the engine's create command is recorded, never sent. */
class HardenedContainersTest {

    private static final Function<String, String> NO_RYUK = Map.of("TESTCONTAINERS_RYUK_DISABLED", "true")::get;

    /** A create command that answers getHostConfig with {@code host} and records each withX call as "name=arg". */
    private static CreateContainerCmd command(HostConfig host, List<String> calls) {
        return command(host, "postgres:18.6", null, calls);
    }

    private static CreateContainerCmd command(HostConfig host, String image, String[] env, List<String> calls) {
        return (CreateContainerCmd) Proxy.newProxyInstance(CreateContainerCmd.class.getClassLoader(),
                new Class<?>[] {CreateContainerCmd.class}, (proxy, method, args) -> {
                    if (method.getName().equals("getHostConfig")) {
                        return host;
                    }
                    if (method.getName().equals("getImage")) {
                        return image;
                    }
                    if (method.getName().equals("getEnv")) {
                        return env;
                    }
                    if (method.getName().equals("withEnv")) {
                        calls.add("withEnv=" + java.util.Arrays.asList((List<?>) args[0]).get(0));
                        return proxy;
                    }
                    calls.add(method.getName() + "=" + (args == null ? "" : args[0]));
                    return proxy;
                });
    }

    @Test
    void theCreateCommandGetsTheUserNoNewPrivilegesAndNoCapabilities() {
        HostConfig host = HostConfig.newHostConfig().withCapAdd(Capability.IPC_LOCK).withPrivileged(true);
        List<String> calls = new ArrayList<>();
        HardenedContainers.apply(command(host, calls), "999:999");
        assertThat(calls).containsExactly("withUser=999:999");
        assertThat(host.getCapDrop()).as("cap_drop: [ALL]").containsExactly(Capability.ALL);
        assertThat(host.getCapAdd()).as("the IPC_LOCK a container class asked for is cleared").isEmpty();
        assertThat(host.getSecurityOpts()).containsExactly("no-new-privileges:true");
        assertThat(host.getPrivileged()).isFalse();
    }

    @Test
    void theUserComesFromTheCommandsImageWhenTheCallerNamesNone() {
        List<String> calls = new ArrayList<>();
        HardenedContainers.apply(command(HostConfig.newHostConfig(), "postgres:16-alpine", null, calls), null);
        assertThat(calls).containsExactly("withUser=70:70");
        List<String> vault = new ArrayList<>();
        HardenedContainers.apply(command(HostConfig.newHostConfig(), "hashicorp/vault:1.21", new String[] {"A=1", "SKIP_CHOWN=false"}, vault), null);
        assertThat(vault).as("the image's env is merged over the container's: SKIP_CHOWN replaced, A kept")
                .containsExactly("withEnv=[A=1, SKIP_SETCAP=true, SKIP_CHOWN=true]", "withUser=100:1000");
    }

    @Test
    void anImageTheTableDoesNotNameStopsTheStartBeforeTheContainerExists() {
        HostConfig host = HostConfig.newHostConfig();
        List<String> calls = new ArrayList<>();
        assertThatThrownBy(() -> HardenedContainers.apply(command(host, "unmeasured/image:1", null, calls), null))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("no measured non-root user");
        assertThat(calls).as("nothing was applied to a container of an unmeasured image").isEmpty();
        assertThat(host.getCapDrop()).isNullOrEmpty();
    }

    @Test
    void aCommandWithoutAHostConfigIsRefusedNotLeftUnhardened() {
        assertThatThrownBy(() -> HardenedContainers.apply(command(null, new ArrayList<>()), "999:999"))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("no host config");
    }

    @Test
    void aJvmWhereRyukWouldStartIsRefused() {
        for (String value : new String[] {null, "", "false", "0", "yes"}) {
            Function<String, String> env = name -> value;
            assertThatThrownBy(() -> HardenedContainers.requireRyukDisabled(env)).as("'%s'", value)
                    .isInstanceOf(IllegalStateException.class).hasMessageContaining("Ryuk")
                    .hasMessageContaining("TESTCONTAINERS_RYUK_DISABLED=true");
        }
        HardenedContainers.requireRyukDisabled(NO_RYUK);
        HardenedContainers.requireRyukDisabled(name -> "TRUE");
        assertThatThrownBy(() -> HardenedContainers.requireRyukDisabled(name -> " true "))
                .as("Testcontainers does not strip the value: with blanks around it Ryuk starts").hasMessageContaining("Ryuk");
    }

    @Test
    void aJvmWhoseOwnSubstitutorLetsRyukPassIsRefused() throws Exception {
        assertThatThrownBy(() -> HardenedContainers.requireRyukRefused(image -> image)).isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("took the place of " + RefuseRyuk.class.getName()).hasMessageContaining("new RefuseRyuk().apply(image)");
        HardenedContainers.requireRyukRefused(new RefuseRyuk()::apply);

        for (Class<?> own : List.of(LetsRyukPass.class, AsksFirst.class)) {       // a JVM that Testcontainers itself gives the substitutor
            ProcessBuilder java = new ProcessBuilder(Path.of(System.getProperty("java.home"), "bin", "java").toString(), "-cp",
                    System.getProperty("java.class.path"), HardensOne.class.getName()).redirectErrorStream(true);
            java.environment().keySet().removeIf(name -> name.startsWith("RUNQ_"));
            java.environment().put("TESTCONTAINERS_RYUK_DISABLED", "true");
            java.environment().put("TESTCONTAINERS_IMAGE_SUBSTITUTOR", own.getName());
            Process process = java.start();
            String out = new String(process.getInputStream().readAllBytes());
            process.waitFor();
            assertThat(out).contains(own == AsksFirst.class ? "HARDENED" : "REFUSED java.lang.IllegalStateException: another ImageNameSubstitutor");
        }
    }

    /** What a build with a registry of its own may name in TESTCONTAINERS_IMAGE_SUBSTITUTOR. */
    public static class LetsRyukPass extends ImageNameSubstitutor {
        @Override
        public DockerImageName apply(DockerImageName image) {
            return image;
        }

        @Override
        protected String getDescription() {
            return getClass().getSimpleName();
        }
    }

    public static class AsksFirst extends LetsRyukPass {
        @Override
        public DockerImageName apply(DockerImageName image) {
            return super.apply(new RefuseRyuk().apply(image));
        }
    }

    public static class HardensOne {
        public static void main(String[] args) {
            try {
                HardenedContainers.nonRoot(new GenericContainer<>("postgres:18.6"));
                System.out.println("HARDENED");
            } catch (IllegalStateException e) {
                System.out.println("REFUSED " + e);
            }
        }
    }

    // ------------------------------------------------------------------------------ the final create command

    /** A hardened container of an image the table knows, with what the test itself adds after it. */
    private static GenericContainer<?> hardened(Consumer<CreateContainerCmd> later) {
        GenericContainer<?> c = HardenedContainers.nonRoot(new GenericContainer<>("redis:7-alpine"), null, NO_RYUK);
        return c.withCreateContainerCmdModifier(later);
    }

    /** The create command as Testcontainers sends it: the dependencies started, then every modifier in its order. */
    private static CreateContainerCmd created(GenericContainer<?> c, String image) {
        CreateContainerCmd cmd = new CreateContainerCmdImpl(command -> null, null, image);
        c.getDependencies().forEach(Startable::start);
        c.getCreateContainerCmdModifiers().forEach(modifier -> modifier.modify(cmd));
        return cmd;
    }

    private static HostConfig createdHost(GenericContainer<?> c) {
        return created(c, "postgres:18.6").getHostConfig();
    }

    private static void refused(String named, Consumer<HostConfig> later) {
        assertThatThrownBy(() -> created(hardened(cmd -> later.accept(cmd.getHostConfig())), "redis:7-alpine")).as(named)
                .isInstanceOf(IllegalStateException.class).hasMessageStartingWith("the create command of redis:7-alpine is weaker")
                .hasMessageContaining("the container is not created").hasMessageContaining(named);
    }

    @Test
    void aLaterModifierThatUndoesTheHardeningIsRefusedAndNamesWhatItUndid() {
        assertThatThrownBy(() -> created(hardened(cmd -> cmd.withHostConfig(new HostConfig().withReadonlyRootfs(true))), "redis:7-alpine"))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("cap_drop is not ALL")
                .hasMessageContaining("no-new-privileges is missing").hasMessageContaining("cmd.getHostConfig()");
        for (String user : new String[] {"0:0", "root", "1000", "1000:0"}) {
            assertThatThrownBy(() -> created(hardened(cmd -> cmd.withUser(user)), "redis:7-alpine")).as(user)
                    .isInstanceOf(IllegalStateException.class).hasMessageContaining("the user is '" + user + "'");
        }
        refused("it is privileged", host -> host.withPrivileged(true));
        refused("cap_add is [SYS_ADMIN]", host -> host.withCapAdd(Capability.SYS_ADMIN));
        refused("cap_drop is not ALL", host -> host.withCapDrop(Capability.NET_RAW));
    }

    @Test
    void aLaterModifierThatChangesSomethingElseWorks() {
        CreateContainerCmd cmd = created(hardened(c -> c.withEntrypoint("sh").withName("mine").withUser("1234:1234").getHostConfig()
                .withReadonlyRootfs(true).withNetworkMode("host").withBinds(Bind.parse("/data/x:/x:ro"), Bind.parse("run:/y"))
                .withGroupAdd(List.of("1000"))), "redis:7-alpine");
        assertThat(cmd.getEntrypoint()).containsExactly("sh");
        assertThat(cmd.getName()).isEqualTo("mine");
        assertThat(cmd.getHostConfig().getCapDrop()).containsExactly(Capability.ALL);
    }

    @Test
    void aModifierAddedWhileTheContainerStartsIsRefusedBecauseNothingJudgesItsWork() {
        GenericContainer<?> c = hardened(cmd -> { });
        c.getDependencies().forEach(Startable::start);
        c.withCreateContainerCmdModifier(cmd -> cmd.withUser("0:0"));
        CreateContainerCmd cmd = new CreateContainerCmdImpl(command -> null, null, "redis:7-alpine");
        assertThatThrownBy(() -> c.getCreateContainerCmdModifiers().forEach(modifier -> modifier.modify(cmd)))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("a modifier that runs after this judgement");
    }

    @Test
    void aContainerHardenedTwiceStartsAndIsJudged() {
        GenericContainer<?> c = HardenedContainers.nonRoot(hardened(cmd -> { }), "999:999", NO_RYUK);
        assertThat(created(c, "redis:7-alpine").getUser()).isEqualTo("999:999");
        c.withCreateContainerCmdModifier(cmd -> cmd.withUser("0:0"));
        assertThatThrownBy(() -> created(c, "redis:7-alpine")).hasMessageContaining("the user is '0:0'");
    }

    @Test
    void aHoldOnTheHostIsRefusedByName() {
        for (String group : new String[] {"0", "00", "root", "docker"}) {
            refused("group_add '" + group + "'", host -> host.withGroupAdd(List.of("1000", group)));
        }
        refused("the host's pid namespace", host -> host.withPidMode("host"));
        refused("the host's ipc namespace", host -> host.withIpcMode("host"));
        refused("the host's user namespace", host -> host.withUsernsMode("host"));
        refused("the host's uts namespace", host -> host.withUtSMode("host"));
        refused("the host's cgroup namespace", host -> host.withCgroupnsMode("host"));
        refused("devices of the host", host -> host.withDevices(Device.parse("/dev/kvm")));
        refused("devices of the host", host -> host.withDeviceRequests(List.of(new DeviceRequest().withCount(-1))));
        refused("devices of the host", host -> host.withDeviceCgroupRules(List.of("c 1:3 rwm")));
    }

    @Test
    void theEnginesSocketIsRefusedHoweverItIsMounted(@TempDir Path dir) throws Exception {
        Path link = Files.createSymbolicLink(dir.resolve("harmless"), Path.of("/var/run"));
        for (String source : new String[] {"/var/run/docker.sock", "/run/docker.sock", "/var/run", "/run/", "/var", "/", "/srv/../run/docker.sock",
                "/run/user/1000/docker.sock", "/run/user/1000/podman/podman.sock", link.toString()}) {
            refused("the mount of " + source + " reaches the engine's socket", host -> host.withBinds(new Bind(source, new Volume("/x"))));
            refused("the mount of " + source + " reaches the engine's socket",
                    host -> host.withMounts(List.of(new Mount().withType(MountType.BIND).withSource(source).withTarget("/x"))));
        }
        Function<String, String> elsewhere = Map.of("DOCKER_HOST", "unix:///srv/engine/api", "TESTCONTAINERS_DOCKER_SOCKET_OVERRIDE", "/opt/vm/api")::get;
        for (String source : new String[] {"/srv/engine", "/srv/engine/api", "/opt/vm/api"}) {
            CreateContainerCmd cmd = created(hardened(c -> c.getHostConfig().withBinds(new Bind(source, new Volume("/x")))), "redis:7-alpine");
            assertThat(FinalCommand.weaknesses(cmd, elsewhere)).singleElement().asString().contains("the mount of " + source);
        }
    }

    @Test
    void aProfileTheTestNamesStaysAndOneThatSwitchesConfinementOffIsRefused() {
        List<String> own = List.of("seccomp={\"defaultAction\":\"SCMP_ACT_ERRNO\"}", "apparmor=mine", "label=type:svirt_t");
        HostConfig host = HostConfig.newHostConfig().withSecurityOpts(own);
        HardenedContainers.apply(command(host, new ArrayList<>()), "999:999");
        assertThat(host.getSecurityOpts()).containsExactly(own.get(0), own.get(1), own.get(2), "no-new-privileges:true");

        for (String off : new String[] {"seccomp=unconfined", "seccomp:unconfined", "apparmor=unconfined", "systempaths=unconfined", "label=disable",
                "label:disable", "label=type:spc_t", "no-new-privileges:false", "no-new-privileges=false", "writable-cgroups=true", "seccomp"}) {
            GenericContainer<?> c = HardenedContainers.nonRoot(new GenericContainer<>("redis:7-alpine")
                    .withCreateContainerCmdModifier(cmd -> cmd.getHostConfig().withSecurityOpts(List.of(off))), null, NO_RYUK);
            assertThatThrownBy(() -> created(c, "redis:7-alpine")).as(off)
                    .isInstanceOf(IllegalStateException.class).hasMessageContaining("the security option " + off);
        }
    }

    @Test
    void aJvmThatAJobWithTheMachineToItselfRefusesDockerToIsRefusedBeforeAContainerIsBuilt() {
        int before = HardenedContainers.owned();
        Function<String, String> refused = Map.of("TESTCONTAINERS_RYUK_DISABLED", "true", "RUNQ_DOCKER_REFUSED_BY", " 1760 ")::get;
        assertThatThrownBy(() -> HardenedContainers.nonRoot(new GenericContainer<>("postgres:18.6"), "999:999", refused))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("job 1760 is running and has the machine to itself")
                .hasMessageContaining("RUNQ_DOCKER_REFUSED_BY").hasMessageContaining("when that job has ended")
                .as("a program that reads test reports knows a refusal by these words").hasMessageContaining("Docker is refused to this shell");
        assertThat(HardenedContainers.owned()).as("a refused container is not registered").isEqualTo(before);
        Function<String, String> reason = Map.of("RUNQ_DOCKER_REFUSED_REASON", " the engine is being repaired ")::get;
        assertThatThrownBy(() -> HardenedContainers.requireDockerAllowed(reason)).isInstanceOf(IllegalStateException.class)
                .hasMessageStartingWith("Docker is refused to this shell: the engine is being repaired (RUNQ_DOCKER_REFUSED_REASON is set")
                .hasMessageContaining("where the variable is not set");
        for (String value : new String[] {null, "", "  "}) {
            Function<String, String> allowed = name -> name.equals("TESTCONTAINERS_RYUK_DISABLED") ? "true" : value;
            HardenedContainers.requireDockerAllowed(allowed);
        }
    }

    @Test
    void aJvmInsideAPrivateNetworkNamespaceIsRefusedBeforeAContainerIsBuiltAndTheMessageNamesIt() {
        int before = HardenedContainers.owned();
        Function<String, String> privateNet = Map.of("TESTCONTAINERS_RYUK_DISABLED", "true", "RUNQ_PRIVATE_NET", " 1 ")::get;
        assertThatThrownBy(() -> HardenedContainers.nonRoot(new GenericContainer<>("postgres:18.6"), "999:999", privateNet))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("private network namespace")
                .hasMessageContaining("RUNQ_PRIVATE_NET=1").hasMessageContaining("published ports cannot be reached")
                .hasMessageContaining("outside that namespace");
        assertThat(HardenedContainers.owned()).as("a refused container is not registered").isEqualTo(before);
        Function<String, String> both = Map.of("TESTCONTAINERS_RYUK_DISABLED", "true", "RUNQ_PRIVATE_NET", "1",
                "RUNQ_DOCKER_REFUSED_BY", "1760")::get;
        assertThatThrownBy(() -> HardenedContainers.requireDockerAllowed(both)).as("the namespace is the process's own, so it is named first")
                .hasMessageContaining("RUNQ_PRIVATE_NET");
        for (String value : new String[] {null, "", "  "}) {
            Function<String, String> allowed = name -> name.equals("TESTCONTAINERS_RYUK_DISABLED") ? "true" : value;
            HardenedContainers.requireDockerAllowed(allowed);
        }
    }

    @Test
    void theRunLabelIsTheRunsIdOrUnmanaged() {
        assertThat(HardenedContainers.runId(Map.of("RUNQ_JOB_RUN", "0842-abc123")::get)).isEqualTo("0842-abc123");
        assertThat(HardenedContainers.runId(name -> null)).isEqualTo("unmanaged");
        assertThat(HardenedContainers.runId(name -> "  ")).isEqualTo("unmanaged");
    }

    @Test
    void hardeningLabelsAndRegistersTheContainerAndRefusesRootBeforeAnythingStarts() {
        int before = HardenedContainers.owned();
        GenericContainer<?> c = HardenedContainers.nonRoot(new GenericContainer<>("postgres:18.6"), "999:999", NO_RYUK);
        assertThat(c.getLabels()).containsEntry("ironflow.test-run", HardenedContainers.runId(NO_RYUK));
        assertThat(HardenedContainers.owned()).isEqualTo(before + 1);
        assertThatThrownBy(() -> HardenedContainers.nonRoot(new GenericContainer<>("postgres:18.6"), "0:0", NO_RYUK))
                .isInstanceOf(IllegalArgumentException.class);
        assertThat(HardenedContainers.owned()).as("a refused container is not registered").isEqualTo(before + 1);
    }

    @Test
    void testcontainersItselfIsToldThatRyukNeverStartsWhateverIsCalledFirst() {
        ImageNameSubstitutor names = ImageNameSubstitutor.instance();     // as RyukContainer and every other container asks it

        for (String ryuk : new String[] {"testcontainers/ryuk:0.14.0", "docker.io/testcontainers/ryuk:0.14.0", "mirror.example:5000/hub/testcontainers/ryuk"}) {
            assertThatThrownBy(() -> names.apply(DockerImageName.parse(ryuk))).as(ryuk)
                    .isInstanceOf(IllegalStateException.class).hasMessageContaining("Ryuk").hasMessageContaining("TESTCONTAINERS_RYUK_DISABLED=true");
        }
        assertThat(names.apply(DockerImageName.parse("postgres:18.6")).asCanonicalNameString()).isEqualTo("postgres:18.6");
    }

    @Test
    void thisBuildRunsTheTestJvmWithRyukDisabled() {
        assertThat(System.getenv(HardenedContainers.RYUK_DISABLED_ENV))
                .as("the root pom's surefire environmentVariables").isEqualTo("true");
    }
    // ------------------------------------------------------------------------------ data folders on tmpfs

    /** The tmpfs of {@code host} after the hardening was applied to a create command of {@code image} (user null: the measured one). */
    private static Map<String, String> tmpfsAfter(HostConfig host, String image, String user) {
        HardenedContainers.apply(command(host, image, null, new ArrayList<>()), user);
        return host.getTmpFs();
    }

    @Test
    void aDatabaseImagesDataFoldersAreTmpfsOwnedByTheContainersUserAndBounded() {
        assertThat(tmpfsAfter(HostConfig.newHostConfig(), "postgres:18.6", "999:999"))
                .as("18 moved PGDATA below the image's VOLUME /var/lib/postgresql")
                .containsExactly(Map.entry("/var/lib/postgresql", "uid=999,gid=999,mode=0755,size=2g"));
        assertThat(tmpfsAfter(HostConfig.newHostConfig(), "postgres:latest", null))
                .containsExactly(Map.entry("/var/lib/postgresql", "uid=999,gid=999,mode=0755,size=2g"));
        assertThat(tmpfsAfter(HostConfig.newHostConfig(), "postgres:16", null))
                .as("17 and older: PGDATA is the VOLUME itself, and PostgreSQL wants it 0700")
                .containsExactly(Map.entry("/var/lib/postgresql/data", "uid=999,gid=999,mode=0700,size=2g"));
        assertThat(tmpfsAfter(HostConfig.newHostConfig(), "postgres:16-alpine", null))
                .as("the alpine variant's own user")
                .containsExactly(Map.entry("/var/lib/postgresql/data", "uid=70,gid=70,mode=0700,size=2g"));
        assertThat(tmpfsAfter(HostConfig.newHostConfig(), "mysql:9.7.4", null))
                .containsExactly(Map.entry("/var/lib/mysql", "uid=999,gid=999,mode=0755,size=2g"));
        assertThat(tmpfsAfter(HostConfig.newHostConfig(), "hashicorp/vault:1.21", null))
                .containsOnly(Map.entry("/vault/file", "uid=100,gid=1000,mode=0755,size=256m"),
                        Map.entry("/vault/logs", "uid=100,gid=1000,mode=0755,size=128m"));
        assertThat(tmpfsAfter(HostConfig.newHostConfig(), "apachepulsar/pulsar:4.2.2", null))
                .containsExactly(Map.entry("/pulsar/data", "uid=10000,gid=10000,mode=0755,size=2g"));
        assertThat(tmpfsAfter(HostConfig.newHostConfig(), "quay.io/keycloak/keycloak:26.6.4", null))
                .as("the dev database only: the realm import folder next to it takes copies before the container runs")
                .containsExactly(Map.entry("/opt/keycloak/data/h2", "uid=1000,gid=10020,mode=0755,size=512m"));
        assertThat(tmpfsAfter(HostConfig.newHostConfig(), "iron-flow-starrocks:4.1.0-abc", null))
                .containsOnly(Map.entry("/data/deploy/starrocks/fe/meta", "uid=10010,gid=10010,mode=0755,size=6g"),
                        Map.entry("/data/deploy/starrocks/be/storage", "uid=10010,gid=10010,mode=0755,size=2g"));
    }

    @Test
    void theOwnerIsTheUserTheCallerNamedNotTheTablesWhenTheyDiffer() {
        assertThat(tmpfsAfter(HostConfig.newHostConfig(), "postgres:18.6", "1234:5678"))
                .containsExactly(Map.entry("/var/lib/postgresql", "uid=1234,gid=5678,mode=0755,size=2g"));
    }

    @Test
    void anImageNoLineNamesKeepsItsFilesWhereTheImagePutsThem() {
        assertThat(tmpfsAfter(HostConfig.newHostConfig(), "redis:7-alpine", null)).isNullOrEmpty();
        assertThat(tmpfsAfter(HostConfig.newHostConfig(), "nginx:1.31.8-alpine", null)).isNullOrEmpty();
    }

    @Test
    void aFolderTheTestMountedItselfIsLeftToTheTestAndItsOtherMountsAreKept() {
        HostConfig own = HostConfig.newHostConfig().withTmpFs(Map.of("/var/lib/postgresql", "rw,mode=1777", "/tmp", "size=1m"));
        assertThat(tmpfsAfter(own, "postgres:18.6", null)).as("the test's own tmpfs on the folder wins; the unrelated one stays")
                .containsOnly(Map.entry("/var/lib/postgresql", "rw,mode=1777"), Map.entry("/tmp", "size=1m"));
        HostConfig bound = HostConfig.newHostConfig().withBinds(Bind.parse("/host/pgdata:/var/lib/postgresql/data"));
        assertThat(tmpfsAfter(bound, "postgres:16", null)).as("a bind on the folder").isEmpty();
        HostConfig parent = HostConfig.newHostConfig().withBinds(Bind.parse("/host/pg:/var/lib/postgresql"));
        assertThat(tmpfsAfter(parent, "postgres:16", null)).as("a bind on the folder's parent").isEmpty();
        HostConfig child = HostConfig.newHostConfig().withBinds(Bind.parse("/host/pg:/var/lib/postgresql/18/docker"));
        assertThat(tmpfsAfter(child, "postgres:18.6", null)).as("a bind below the folder").isEmpty();
        HostConfig sibling = HostConfig.newHostConfig().withBinds(Bind.parse("/host/pg:/var/lib/postgresql-other"));
        assertThat(tmpfsAfter(sibling, "postgres:18.6", null)).as("a path that only shares a name prefix is no overlap")
                .containsOnlyKeys("/var/lib/postgresql");
    }

    @Test
    void dataOnDiskLeavesTheFoldersAndTheReasonIsRequiredAndKeptAsALabel() {
        GenericContainer<?> c = HardenedContainers.nonRoot(new GenericContainer<>("postgres:18.6"), "999:999", NO_RYUK);
        assertThat(HardenedContainers.keepsDataOnDisk(c, NO_RYUK)).isFalse();
        assertThatThrownBy(() -> HardenedContainers.dataOnDisk(c, " ")).isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("stated reason");
        assertThatThrownBy(() -> HardenedContainers.dataOnDisk(c, null)).isInstanceOf(IllegalArgumentException.class);
        assertThat(HardenedContainers.dataOnDisk(c, " the test stops the container and starts it again ")).isSameAs(c);
        assertThat(c.getLabels()).containsEntry("ironflow.test-data-on-disk", "the test stops the container and starts it again");
        assertThat(HardenedContainers.keepsDataOnDisk(c, NO_RYUK)).isTrue();

        HostConfig host = createdHost(c);
        assertThat(host.getTmpFs()).as("the container's own modifier, run on a create command, left the data on disk").isNullOrEmpty();
        assertThat(host.getCapDrop()).as("and still hardened").containsExactly(Capability.ALL);
    }

    @Test
    void theModifierThatHardensAlsoMountsTheDataAndReadsTheReasonWhenTheCommandIsBuiltNotBefore() {
        GenericContainer<?> c = HardenedContainers.nonRoot(new GenericContainer<>("postgres:18.6"), "999:999", NO_RYUK);
        HostConfig first = createdHost(c);
        assertThat(first.getTmpFs()).containsOnlyKeys("/var/lib/postgresql");
        HardenedContainers.dataOnDisk(c, "reads the files from another container");
        HostConfig second = createdHost(c);
        assertThat(second.getTmpFs()).as("the reason was named after the container was hardened: read at create time").isNullOrEmpty();
    }

    @Test
    void aContainerTheHelperDoesNotHoldCannotNameTheDisk() {
        // Iron-Flow's build refuses a bare construction, so "not hardened" is modelled as "not registered":
        // stopAll() (the shutdown hook's body) forgets every container this JVM hardened, this one included
        GenericContainer<?> c = HardenedContainers.nonRoot(new GenericContainer<>("postgres:18.6"), "999:999", NO_RYUK);
        HardenedContainers.stopAll();
        assertThatThrownBy(() -> HardenedContainers.dataOnDisk(c, "why"))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("already hardened");
    }

    @Test
    void aJvmThatSetsTheEnvironmentVariableKeepsEveryContainersDataOnDisk() {
        GenericContainer<?> c = HardenedContainers.nonRoot(new GenericContainer<>("postgres:18.6"), "999:999", NO_RYUK);
        Function<String, String> measuring = Map.of("TESTCONTAINERS_RYUK_DISABLED", "true",
                "IRON_TESTKIT_DATA_ON_DISK", "measuring the disk")::get;
        assertThat(HardenedContainers.keepsDataOnDisk(c, measuring)).isTrue();
        assertThat(HardenedContainers.keepsDataOnDisk(c, Map.of("IRON_TESTKIT_DATA_ON_DISK", "  ")::get)).as("blank is unset").isFalse();
        GenericContainer<?> hardened = HardenedContainers.nonRoot(new GenericContainer<>("postgres:18.6"), "999:999", measuring);
        HostConfig host = createdHost(hardened);
        assertThat(host.getTmpFs()).as("no tmpfs with the variable set").isNullOrEmpty();
    }
}
