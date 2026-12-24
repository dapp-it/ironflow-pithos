// SPDX-License-Identifier: Apache-2.0
// Copyright (c) Dapp-IT Solutions GmbH in der Gründung

package de.dappit.iron.testkit.containers;

import com.github.dockerjava.api.command.CreateContainerCmd;
import com.github.dockerjava.api.model.Bind;
import com.github.dockerjava.api.model.Capability;
import com.github.dockerjava.api.model.HostConfig;
import com.github.dockerjava.api.model.Mount;
import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.function.Function;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.core.CreateContainerCmdModifier;
import org.testcontainers.lifecycle.Startable;

/**
 * The last word on a hardened container: the create command is judged as the engine will get it, after every modifier of the
 * test's own, and a command that is weaker than {@link HardenedContainers} made it is refused. The container is never created.
 *
 * <p>Testcontainers runs the modifiers in the order they were added. This one is a dependency of its container too, and
 * Testcontainers starts the dependencies first: {@link #start()} puts it behind every modifier the test added until then. One
 * that is added later still (by a container class, while it configures itself) stands behind this one and is refused by that.
 *
 * <p>The contents of a seccomp, AppArmor or SELinux profile the test names are not judged, only whether it switches the
 * confinement off. The host's network is not judged either: a test may need it.
 */
final class FinalCommand implements CreateContainerCmdModifier, Startable {

    /** Where engines keep their socket; the one the environment names is added. */
    private static final List<String> SOCKETS = List.of("/var/run/docker.sock", "/run/docker.sock", "/run/podman/podman.sock",
            "/run/containerd/containerd.sock");

    private static final Set<String> SOCKET_NAMES = Set.of("docker.sock", "podman.sock", "containerd.sock");

    private final GenericContainer<?> container;
    private final Function<String, String> environment;

    FinalCommand(GenericContainer<?> container, Function<String, String> environment) {
        this.container = container;
        this.environment = environment;
    }

    @Override
    public void start() {
        Set<CreateContainerCmdModifier> modifiers = container.getCreateContainerCmdModifiers();
        modifiers.remove(this);
        modifiers.add(this);
    }

    @Override
    public void stop() {
        // it holds nothing
    }

    @Override
    public CreateContainerCmd modify(CreateContainerCmd command) {
        List<String> weaker = weaknesses(command, environment);
        boolean behind = false;
        for (CreateContainerCmdModifier modifier : container.getCreateContainerCmdModifiers()) {
            if (behind && !(modifier instanceof FinalCommand)) {
                weaker.add("a modifier that runs after this judgement (" + modifier.getClass().getName() + ")");
            }
            behind |= modifier == this;
        }
        if (!weaker.isEmpty()) {
            throw new IllegalStateException("the create command of " + command.getImage() + " is weaker than a hardened container's, "
                    + "so the container is not created: " + String.join("; ", weaker) + ". Change one setting on cmd.getHostConfig() "
                    + "and leave the rest of it in place");
        }
        return command;
    }

    /** What {@code command} gives away that a hardened container does not have, one phrase each; empty when it is as hard. */
    static List<String> weaknesses(CreateContainerCmd command, Function<String, String> environment) {
        List<String> weaker = new ArrayList<>();
        try {
            ImageUsers.requireNumericNonRoot(command.getUser());
        } catch (IllegalArgumentException e) {
            weaker.add("the user is '" + command.getUser() + "', not a numeric uid:gid without 0");
        }
        HostConfig host = command.getHostConfig();
        if (host == null) {
            weaker.add("it has no host config");
            return weaker;
        }
        if (Boolean.TRUE.equals(host.getPrivileged())) {
            weaker.add("it is privileged");
        }
        if (host.getCapDrop() == null || !Arrays.asList(host.getCapDrop()).contains(Capability.ALL)) {
            weaker.add("cap_drop is not ALL");
        }
        if (host.getCapAdd() != null && host.getCapAdd().length > 0) {
            weaker.add("cap_add is " + Arrays.toString(host.getCapAdd()));
        }
        List<String> options = host.getSecurityOpts() == null ? List.of() : host.getSecurityOpts();
        if (options.stream().noneMatch(FinalCommand::isNoNewPrivileges)) {
            weaker.add("no-new-privileges is missing");
        }
        options.stream().filter(option -> !confines(option)).forEach(option -> weaker.add("the security option " + option));
        if (host.getGroupAdd() != null) {
            host.getGroupAdd().stream().filter(group -> !group.matches("[1-9][0-9]*"))
                    .forEach(group -> weaker.add("group_add '" + group + "' is not a number other than 0"));
        }
        hostNamespace(weaker, "pid", host.getPidMode());
        hostNamespace(weaker, "ipc", host.getIpcMode());
        hostNamespace(weaker, "user", host.getUsernsMode());
        hostNamespace(weaker, "uts", host.getUtSMode());
        hostNamespace(weaker, "cgroup", host.getCgroupnsMode());
        if (host.getDevices() != null && host.getDevices().length > 0 || !isEmpty(host.getDeviceRequests())
                || !isEmpty(host.getDeviceCgroupRules())) {
            weaker.add("it asks for devices of the host");
        }
        for (String source : sources(host)) {
            if (reachesAnEngine(source, environment)) {
                weaker.add("the mount of " + source + " reaches the engine's socket, which is root on the host");
            }
        }
        return weaker;
    }

    static boolean isNoNewPrivileges(String option) {
        return option.equals("no-new-privileges") || option.equals("no-new-privileges:true") || option.equals("no-new-privileges=true");
    }

    /** A security option that confines: no-new-privileges, or a profile that is named and is not "none at all". */
    private static boolean confines(String option) {
        if (isNoNewPrivileges(option)) {
            return true;
        }
        String[] named = option.split("[=:]", 2);
        String value = named.length < 2 ? "" : named[1].strip().toLowerCase(Locale.ROOT);
        return switch (named[0]) {
            case "seccomp", "apparmor" -> !value.isEmpty() && !value.equals("unconfined");
            case "label" -> !value.isEmpty() && !value.equals("disable") && !value.endsWith("spc_t");   // SELinux's own "no confinement"
            default -> false;
        };
    }

    private static void hostNamespace(List<String> weaker, String name, String mode) {
        if ("host".equals(mode)) {
            weaker.add("it shares the host's " + name + " namespace");
        }
    }

    private static boolean isEmpty(List<?> list) {
        return list == null || list.isEmpty();
    }

    private static Set<String> sources(HostConfig host) {
        Set<String> sources = new LinkedHashSet<>();
        if (host.getBinds() != null) {
            for (Bind bind : host.getBinds()) {
                sources.add(bind.getPath());
            }
        }
        if (host.getMounts() != null) {
            host.getMounts().stream().map(Mount::getSource).filter(source -> source != null).forEach(sources::add);
        }
        return sources;
    }

    /** {@code source} is an engine's socket, a link to one, or a folder one lies in. A volume's name is no path and reaches none. */
    private static boolean reachesAnEngine(String source, Function<String, String> environment) {
        if (!source.startsWith("/")) {
            return false;
        }
        Path path = Path.of(source).normalize();
        Set<String> sockets = new LinkedHashSet<>(SOCKETS);
        for (String name : new String[] {"DOCKER_HOST", "TESTCONTAINERS_DOCKER_SOCKET_OVERRIDE"}) {
            String value = environment.apply(name);
            String file = value == null ? "" : value.strip().replaceFirst("^unix://", "");
            if (file.startsWith("/")) {
                sockets.add(file);
            }
        }
        for (Path mounted : List.of(path, real(path))) {
            if (mounted.getFileName() != null && SOCKET_NAMES.contains(mounted.getFileName().toString())) {
                return true;
            }
            for (String socket : sockets) {
                if (Path.of(socket).normalize().startsWith(mounted) || real(Path.of(socket)).startsWith(mounted)) {
                    return true;
                }
            }
        }
        return false;
    }

    private static Path real(Path path) {
        try {
            return path.toRealPath();
        } catch (IOException e) {
            return path.normalize();       // not on this machine: the engine may run elsewhere, the path as written is judged
        }
    }
}
