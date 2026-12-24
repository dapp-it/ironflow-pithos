// SPDX-License-Identifier: Apache-2.0
// Copyright (c) Dapp-IT Solutions GmbH in der Gründung

package de.dappit.iron.testkit.containers;

import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;

/**
 * The measured non-root user of each test image, read from {@code image-users.txt}. A decision is data, so a build guard
 * can read the same file; an image no line names is REFUSED, never given a guessed uid.
 */
public final class ImageUsers {

    /** The resource the table lives in, next to this class. */
    public static final String RESOURCE = "image-users.txt";

    private static final Pattern USER = Pattern.compile("([1-9][0-9]*):([1-9][0-9]*)");

    /** One line of the table. */
    public record Rule(String repository, String tagFragment, String user, Map<String, String> env) {
        boolean matches(String repo, String tag) {
            return repository.equals(repo) && (tagFragment.isEmpty() || tag.contains(tagFragment));
        }
    }

    /** What a container of a given image runs as. */
    public record Decision(String user, Map<String, String> env) {
    }

    private static final List<Rule> RULES = parse(read());

    private ImageUsers() {
    }

    /** The rules of the shipped table, first match first. */
    public static List<Rule> rules() {
        return RULES;
    }

    /** The user and environment for {@code image} (a name as Testcontainers reports it), or an exception naming it. */
    public static Decision of(String image) {
        String repo = repository(image);
        String tag = tag(image);
        if (tag.isEmpty() && RULES.stream().anyMatch(rule -> rule.repository().equals(repo) && !rule.tagFragment().isEmpty())) {
            throw noTag(image);
        }
        for (Rule rule : RULES) {
            if (rule.matches(repo, tag)) {
                return new Decision(rule.user(), rule.env());
            }
        }
        throw new IllegalArgumentException("no measured non-root user for the test image '" + image + "': measure it (the "
                + "image's own service user, started through HardenedContainers) and add a line to " + RESOURCE
                + " - a test container never runs as a guessed or default (root) user");
    }

    /** An image named without a tag (a digest alone, say) whose line depends on the tag: which line is right cannot be told. */
    static IllegalArgumentException noTag(String image) {
        return new IllegalArgumentException("the test image '" + image + "' names no tag, and the right line for its repository depends on "
                + "the tag: name both, repository:tag@sha256:...");
    }

    /** A user as {@code uid:gid}, both non-zero numbers: a name, a bare uid and anything in the root group are refused. */
    public static String requireNumericNonRoot(String user) {
        if (user == null || !USER.matcher(user).matches()) {
            throw new IllegalArgumentException("a test container's user is numeric uid:gid with neither 0 (root, nor its group), got '"
                    + user + "'");
        }
        return user;
    }

    /** The repository of an image name, without registry host {@code docker.io}, {@code library/}, tag or digest. */
    static String repository(String image) {
        String name = withoutDigest(image);
        int colon = name.lastIndexOf(':');
        if (colon > name.lastIndexOf('/')) {
            name = name.substring(0, colon);
        }
        for (String dropped : new String[] {"docker.io/", "index.docker.io/", "library/"}) {
            if (name.startsWith(dropped)) {
                name = name.substring(dropped.length());
            }
        }
        return name;
    }

    static String tag(String image) {
        String name = withoutDigest(image);
        int colon = name.lastIndexOf(':');
        return colon > name.lastIndexOf('/') ? name.substring(colon + 1) : "";
    }

    private static String withoutDigest(String image) {
        int at = image.indexOf('@');
        return at < 0 ? image : image.substring(0, at);
    }

    static List<Rule> parse(String text) {
        List<Rule> rules = new ArrayList<>();
        for (String raw : text.split("\n")) {
            String line = raw.strip();
            if (line.isEmpty() || line.startsWith("#")) {
                continue;
            }
            String[] f = line.split("\\|", -1);
            if (f.length != 3) {
                throw new IllegalStateException(RESOURCE + ": a line is 'image | uid:gid | env', got '" + line + "'");
            }
            String image = f[0].strip();
            int colon = image.indexOf(':');
            Map<String, String> env = new LinkedHashMap<>();
            for (String pair : f[2].strip().split(",")) {
                if (!pair.isBlank()) {
                    int eq = pair.indexOf('=');
                    if (eq < 1) {
                        throw new IllegalStateException(RESOURCE + ": env entry '" + pair + "' is NAME=value (line '" + line + "')");
                    }
                    env.put(pair.substring(0, eq).strip(), pair.substring(eq + 1).strip());
                }
            }
            rules.add(new Rule(colon < 0 ? image : image.substring(0, colon), colon < 0 ? "" : image.substring(colon + 1),
                    requireNumericNonRoot(f[1].strip()), java.util.Collections.unmodifiableMap(env)));
        }
        if (rules.isEmpty()) {
            throw new IllegalStateException(RESOURCE + " holds no rule: the table is empty or unread");
        }
        return List.copyOf(rules);
    }

    private static String read() {
        try (InputStream in = ImageUsers.class.getResourceAsStream(RESOURCE)) {
            if (in == null) {
                throw new IllegalStateException(RESOURCE + " is not on the classpath next to " + ImageUsers.class.getName());
            }
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }
}
