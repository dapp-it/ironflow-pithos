// SPDX-License-Identifier: Apache-2.0
// Copyright (c) Dapp-IT Solutions GmbH in der Gründung

package de.dappit.iron.testkit.containers;

import com.github.dockerjava.api.command.CreateContainerCmd;
import com.github.dockerjava.api.model.Capability;
import com.github.dockerjava.api.model.Bind;
import com.github.dockerjava.api.model.HostConfig;
import com.github.dockerjava.api.model.Mount;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Function;
import java.util.function.UnaryOperator;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.utility.DockerImageName;
import org.testcontainers.utility.ImageNameSubstitutor;

/**
 * The ONE place a test container is hardened. A test container runs beside everything else on its machine, so it gets what a
 * container in production gets: no root, no capability, and no hold on the engine's socket, which is root on the host for whoever
 * has it.
 * <ul>
 *   <li>a NON-ROOT {@code uid:gid} (never 0, never group 0): the image's measured service user from {@code image-users.txt},
 *       or one the caller names; an image the table does not know is refused;</li>
 *   <li>{@code no-new-privileges} and {@code cap_drop: [ALL]}, with the {@code cap_add} an image's own container class
 *       asks for (Vault's {@code IPC_LOCK}) cleared and no privileged mode. A seccomp, AppArmor or SELinux profile the test names
 *       stays;</li>
 *   <li>the FINAL create command is judged ({@link FinalCommand}): a later modifier may change what it likes, an entrypoint, a
 *       name, a port, but a command that ends up with root, a capability, privileges, an unconfined profile, group 0, a namespace
 *       or device of the host or the engine's socket is refused by name, and the container is never created;</li>
 *   <li>NO Ryuk. Ryuk (Testcontainers' reaper) runs as root, privileged, holding the engine socket read-write.
 *       The build runs every test JVM with {@code TESTCONTAINERS_RYUK_DISABLED=true}
 *       (surefire's {@code environmentVariables}), and this helper REFUSES to harden a container in a JVM where it is not, or
 *       where another {@code ImageNameSubstitutor} took the place of {@link RefuseRyuk} and lets Ryuk's image pass.
 *       What Ryuk did is done here instead: a JVM shutdown hook stops the containers this helper hardened, and every
 *       container carries the label {@value #RUN_LABEL} = the id of its run. The program that starts your tests may set that id
 *       in {@value #RUNQ_RUN_ENV}, and can then remove by it what a run left behind (a killed JVM never runs its hook).</li>
 *   <li>NO Docker where the program that starts your tests refuses it. It may set each of the three variables below, and this
 *       helper then REFUSES to build a container and says why, so the test fails in seconds. A DOCKER_HOST that does not exist
 *       would not do: Testcontainers answers it by falling back to /var/run/docker.sock.
 *       <ul>
 *         <li>{@value #DOCKER_REFUSED_BY_ENV}={@code <job id>}: that job has the machine to itself. A container started beside it
 *             (a test selector that matched more than was meant is enough) takes the memory and the disk the job is measured or
 *             judged on.</li>
 *         <li>{@value #DOCKER_REFUSED_REASON_ENV}={@code <one line>}: no container may start now, for the reason it gives.</li>
 *         <li>{@value #PRIVATE_NET_ENV}=1: this JVM runs in a private network namespace, which has only loopback. The engine
 *             socket is a file, so a container still starts, but in the HOST's namespace: its published ports cannot be reached
 *             and the test would hang until its timeout (measured: 2892 s for the first one).</li>
 *       </ul></li>
 * </ul>
 * A database's or broker's data folders are mounted as TMPFS, owned by the container's measured user and bounded,
 * from the image's line in {@code image-data.txt} ({@link ImageData}): the box's one loop disk carries the repository, Docker's
 * data root and every test container, and WAL, journal and catalog fsyncs of five heavy jobs at once held it 94 percent busy
 * (docker run past its 180 s limit). A tmpfs is lost when its container STOPS, so a test that stops and starts a container, or
 * reads its data from the host or from another container, names the disk with {@link #dataOnDisk} and its reason. A restart of
 * the application under test, a {@code kill -9} of a server process the container keeps running and a
 * test's own {@code withTmpFs} or bind on the folder (it wins) need nothing: tmpfs and disk behave the same there. What a full
 * mount looks like to a test is in {@link ImageData}. A JVM that sets {@value #DATA_ON_DISK_ENV} keeps every container's data
 * on disk (the value says why): the way to measure the disk, or to debug a test with the files left behind.
 * <p>
 * Wrap the construction: {@code PG = HardenedContainers.nonRoot(new PostgreSQLContainer("postgres:18.6")...)}; a build guard of
 * the consumer's can fail a test file that constructs a container and does not.
 */
public final class HardenedContainers {

    /** The label every hardened container carries: the run that started it, so a finished run's containers can be found and removed. */
    public static final String RUN_LABEL = "ironflow.test-run";

    /** The program that starts your tests may set this to the id of the run: every container then carries it as its label. */
    public static final String RUNQ_RUN_ENV = "RUNQ_JOB_RUN";

    /** What a run without an id is labelled with: nothing else reaps it, the shutdown hook is its only cleanup. */
    public static final String UNMANAGED_RUN = "unmanaged";

    /** The program that starts your tests may set this to the id of a job that has the machine to itself: no container may start. */
    public static final String DOCKER_REFUSED_BY_ENV = "RUNQ_DOCKER_REFUSED_BY";

    /** The program that starts your tests may set this to one line that says why no container may start now. */
    public static final String DOCKER_REFUSED_REASON_ENV = "RUNQ_DOCKER_REFUSED_REASON";

    /** The program that starts your tests may set this for a JVM in a network namespace that has only loopback. */
    public static final String PRIVATE_NET_ENV = "RUNQ_PRIVATE_NET";

    /** Testcontainers reads this from the process environment only (ResourceReaper), never from a properties file. */
    public static final String RYUK_DISABLED_ENV = "TESTCONTAINERS_RYUK_DISABLED";

    /** The label of a container whose data stays on disk ({@link #dataOnDisk}); its value is the reason. */
    public static final String DATA_ON_DISK_LABEL = "ironflow.test-data-on-disk";

    /** A JVM that sets this (the value is the reason) keeps EVERY hardened container's data on disk. */
    public static final String DATA_ON_DISK_ENV = "IRON_TESTKIT_DATA_ON_DISK";

    private static final Set<GenericContainer<?>> OWNED = ConcurrentHashMap.newKeySet();
    private static final AtomicBoolean HOOKED = new AtomicBoolean();

    private HardenedContainers() {
    }

    /**
     * {@code container} as its image's measured non-root user, with the rest of the hardening. Returns the same container.
     * The image is judged when the engine's create command is built (the one point where Testcontainers has resolved it
     * without a side effect here: {@code getDockerImageName()} would pull): an image the table does not name stops the
     * start, the container is never created.
     */
    public static <C extends GenericContainer<?>> C nonRoot(C container) {
        return nonRoot(container, null, System::getenv);
    }

    /**
     * {@code container} as {@code user} ({@code uid:gid}, both non-zero), for an image the table cannot name (one built
     * from a Dockerfile, whose name is generated) - the caller states and owns the measurement.
     */
    public static <C extends GenericContainer<?>> C nonRoot(C container, String user) {
        return nonRoot(container, user, System::getenv);
    }

    /** Both of the above with the process environment injected, so a unit test judges the refusals without setting one. */
    static <C extends GenericContainer<?>> C nonRoot(C container, String user, Function<String, String> environment) {
        return harden(container, user == null ? null : ImageUsers.requireNumericNonRoot(user), environment);
    }

    static <C extends GenericContainer<?>> C harden(C container, String user, Function<String, String> environment) {
        requireRyukDisabled(environment);
        requireRyukRefused(ImageNameSubstitutor.instance()::apply);
        requireDockerAllowed(environment);
        container.withLabel(RUN_LABEL, runId(environment));
        container.withCreateContainerCmdModifier(cmd -> apply(cmd, user, keepsDataOnDisk(container, environment)));
        FinalCommand last = new FinalCommand(container, environment);
        container.getCreateContainerCmdModifiers().add(last);
        container.dependsOn(last);
        register(container);
        return container;
    }

    /**
     * {@code container}'s data folders stay on the container's disk, not on tmpfs: for a test that stops and starts the container, or
     * reads its data from the host or from another container (a tmpfs is gone when its container stops). The {@code reason} is
     * required, kept as the container's {@value #DATA_ON_DISK_LABEL} label, and read by whoever asks why a test is slow. The container
     * is hardened first ({@code dataOnDisk(nonRoot(new ...), "why")}): naming the disk for a container that never had a tmpfs would
     * be a flag that changes nothing.
     */
    public static <C extends GenericContainer<?>> C dataOnDisk(C container, String reason) {
        if (reason == null || reason.isBlank()) {
            throw new IllegalArgumentException("a container's data stays on disk for a stated reason: say what the test needs the disk for");
        }
        if (!OWNED.contains(container)) {
            throw new IllegalStateException("dataOnDisk takes a container already hardened by nonRoot(...): the data folders are "
                    + "decided there, and an unhardened container has none to keep");
        }
        container.withLabel(DATA_ON_DISK_LABEL, reason.strip());
        return container;
    }

    /** Decided when the engine's create command is built: the container's labels are final by then, whatever order its chain was written in. */
    static boolean keepsDataOnDisk(GenericContainer<?> container, Function<String, String> environment) {
        String all = environment.apply(DATA_ON_DISK_ENV);
        return container.getLabels().containsKey(DATA_ON_DISK_LABEL) || (all != null && !all.isBlank());
    }

    /**
     * The decision itself, on the engine's create command: package-private so a unit test can judge it without Docker.
     * {@code user} null = the measured user of the command's image.
     */
    static void apply(CreateContainerCmd cmd, String user) {
        apply(cmd, user, false);
    }

    /** {@code dataOnDisk} true = the image's data folders are left where the image puts them. */
    static void apply(CreateContainerCmd cmd, String user, boolean dataOnDisk) {
        HostConfig host = cmd.getHostConfig();
        if (host == null) {
            throw new IllegalStateException("the create command has no host config: the hardening cannot be applied, so the "
                    + "container is not started");
        }
        String uid = user;
        if (uid == null) {
            ImageUsers.Decision decision = ImageUsers.of(String.valueOf(cmd.getImage()));
            uid = decision.user();
            if (!decision.env().isEmpty()) {
                List<String> merged = new ArrayList<>(cmd.getEnv() == null ? List.of() : Arrays.asList(cmd.getEnv()));
                decision.env().forEach((name, value) -> {
                    merged.removeIf(e -> e.startsWith(name + "="));
                    merged.add(name + "=" + value);
                });
                cmd.withEnv(merged);
            }
        }
        cmd.withUser(uid);
        List<String> options = new ArrayList<>(host.getSecurityOpts() == null ? List.of() : host.getSecurityOpts());
        if (options.stream().noneMatch(option -> option.startsWith("no-new-privileges"))) {
            options.add("no-new-privileges:true");
        }
        host.withCapDrop(Capability.ALL).withCapAdd(new Capability[0]).withPrivileged(false).withSecurityOpts(options);
        if (!dataOnDisk) {
            mountDataFolders(host, String.valueOf(cmd.getImage()), uid);
        }
    }

    /**
     * The image's data folders ({@link ImageData}) as tmpfs owned by {@code uidGid}. A folder the test already placed a mount on
     * (its own tmpfs, a bind, a volume), or whose parent or child it did, is left to the test: its choice wins.
     */
    static void mountDataFolders(HostConfig host, String image, String uidGid) {
        List<ImageData.Folder> folders = ImageData.of(image);
        if (folders.isEmpty()) {
            return;
        }
        Map<String, String> tmpfs = new LinkedHashMap<>(host.getTmpFs() == null ? Map.of() : host.getTmpFs());
        List<String> placed = new ArrayList<>(tmpfs.keySet());
        if (host.getBinds() != null) {
            for (Bind bind : host.getBinds()) {
                placed.add(bind.getVolume().getPath());
            }
        }
        if (host.getMounts() != null) {
            for (Mount mount : host.getMounts()) {
                placed.add(mount.getTarget());
            }
        }
        for (ImageData.Folder folder : folders) {
            if (placed.stream().noneMatch(path -> overlaps(path, folder.path()))) {
                tmpfs.put(folder.path(), folder.options(uidGid));
            }
        }
        host.withTmpFs(tmpfs);
    }

    private static boolean overlaps(String a, String b) {
        return a.equals(b) || a.startsWith(b + "/") || b.startsWith(a + "/");
    }

    static void requireRyukDisabled(Function<String, String> environment) {
        if (!Boolean.parseBoolean(environment.apply(RYUK_DISABLED_ENV))) {      // as Testcontainers reads it: " true " starts Ryuk
            throw ryukRefused();
        }
    }

    /** {@code names} is the substitutor Testcontainers asks in this JVM: it must refuse Ryuk's image, as {@link RefuseRyuk} does. */
    static void requireRyukRefused(UnaryOperator<DockerImageName> names) {
        DockerImageName passed;
        try {
            passed = names.apply(DockerImageName.parse(RefuseRyuk.IMAGE));
        } catch (RuntimeException refused) {
            return;
        }
        throw new IllegalStateException("another ImageNameSubstitutor took the place of " + RefuseRyuk.class.getName() + " in this JVM "
                + "and lets " + RefuseRyuk.IMAGE + " pass as " + passed.asCanonicalNameString() + ": let it ask new RefuseRyuk().apply(image) first");
    }

    static IllegalStateException ryukRefused() {
        return new IllegalStateException("Testcontainers would start Ryuk, which runs as root, privileged, with the engine "
                + "socket read-write, and whoever holds that socket is root on the host. The build sets "
                + RYUK_DISABLED_ENV + "=true for every test JVM (surefire environmentVariables); a run outside Maven "
                + "exports it: " + RYUK_DISABLED_ENV + "=true");
    }

    static void requireDockerAllowed(Function<String, String> environment) {
        String privateNet = environment.apply(PRIVATE_NET_ENV);
        if (privateNet != null && !privateNet.isBlank()) {
            throw new IllegalStateException("this JVM runs in a private network namespace (" + PRIVATE_NET_ENV + "="
                    + privateNet.strip() + "): only loopback exists here, and a container the "
                    + "engine starts lives in the host's namespace, so its published ports cannot be reached and the test would "
                    + "hang until its timeout (measured: 2892 s for the first test). Run the Docker-backed test "
                    + "outside that namespace");
        }
        String job = environment.apply(DOCKER_REFUSED_BY_ENV);
        if (job != null && !job.isBlank()) {
            throw new IllegalStateException("job " + job.strip() + " is running and has the machine to itself: Docker is "
                    + "refused to this shell (" + DOCKER_REFUSED_BY_ENV + " is set by the program that started the tests). Run the "
                    + "Docker-backed test when that job has ended");
        }
        String reason = environment.apply(DOCKER_REFUSED_REASON_ENV);
        if (reason != null && !reason.isBlank()) {
            throw new IllegalStateException("Docker is refused to this shell: " + reason.strip() + " (" + DOCKER_REFUSED_REASON_ENV
                    + " is set by the program that started the tests). Run the Docker-backed test where the variable is not set");
        }
    }

    static String runId(Function<String, String> environment) {
        String run = environment.apply(RUNQ_RUN_ENV);
        return run == null || run.isBlank() ? UNMANAGED_RUN : run.strip();
    }

    private static void register(GenericContainer<?> container) {
        OWNED.add(container);
        if (HOOKED.compareAndSet(false, true)) {
            Runtime.getRuntime().addShutdownHook(new Thread(HardenedContainers::stopAll, "hardened-containers-reaper"));
        }
    }

    /** Stops every container this JVM hardened and left running (Ryuk's job on a normal exit); failures are printed, never hidden. */
    static void stopAll() {
        for (GenericContainer<?> container : OWNED) {
            try {
                if (container.isRunning()) {
                    container.stop();
                }
            } catch (RuntimeException e) {
                System.err.println("hardened-containers-reaper: could not stop container " + container.getContainerId() + ": " + e);
            }
        }
        OWNED.clear();
    }

    /** How many containers this JVM hardened and has not yet stopped at exit (for the unit test of the hook). */
    static int owned() {
        return OWNED.size();
    }
}
