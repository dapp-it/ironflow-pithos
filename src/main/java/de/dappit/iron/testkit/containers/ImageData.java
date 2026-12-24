// SPDX-License-Identifier: Apache-2.0
// Copyright (c) Dapp-IT Solutions GmbH in der Gründung

package de.dappit.iron.testkit.containers;

import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Where a disposable test database or broker keeps its files, per image, read from {@code image-data.txt}. The
 * table is data for two readers: {@link HardenedContainers} mounts each folder as tmpfs (owned by the container's measured
 * user, bounded in size), and test fixtures in another language can read the same file for their {@code docker run --tmpfs}, so the
 * folders are stated once. An image no line names has NO data mount: its files stay where the image puts them (a cache, a
 * proxy, an object store a test fills on purpose are not databases this table knows).
 *
 * <p>Why tmpfs: the box's one loop disk carries the repository, Docker's data root and every test container, and a
 * database's WAL, a broker's journal and a catalog's bdb all end in {@code fsync}. With five heavy jobs at once the disk sat
 * at 94 percent busy for 6 MB/s of writes (123 flushes a second), and {@code docker run} passed its 180 s limit. A tmpfs
 * answers a flush from memory.
 *
 * <p>What a full mount looks like to a test: the bound is a ceiling, not a reservation (only the pages written are held).
 * When a test writes past it the engine's own "No space left on device" comes back at once - PostgreSQL's
 * {@code could not extend file}, InnoDB's {@code table is full} - and a WAL or journal write that fails stops the server (so
 * the container exits and the test's connection is refused). It is a loud red with the engine's text, never a hang or a wrong
 * answer; a test that really needs more names its own mount ({@code withTmpFs} on the same folder wins, see
 * {@link HardenedContainers}) or keeps the disk ({@link HardenedContainers#dataOnDisk}).
 */
public final class ImageData {

    /** The resource the table lives in, next to this class. */
    public static final String RESOURCE = "image-data.txt";

    /** The mode a data folder gets when its entry names none: the image's own folders are 0755. */
    static final String DEFAULT_MODE = "0755";

    private static final Pattern SIZE = Pattern.compile("[1-9][0-9]*[kmg]");
    private static final Pattern MODE = Pattern.compile("0[0-7]{3}");
    private static final Pattern TAG = Pattern.compile("\\*|<=([0-9]+)");
    private static final Pattern LEADING_NUMBER = Pattern.compile("^([0-9]+)");

    /** One data folder: where, the ceiling of its size ({@code 2g}, {@code 512m}) and its mode ({@code 0700}). */
    public record Folder(String path, String size, String mode) {
        /** The tmpfs options for a container running as {@code uidGid}: a tmpfs is root-owned unless told otherwise. */
        public String options(String uidGid) {
            String[] user = ImageUsers.requireNumericNonRoot(uidGid).split(":");
            return "uid=" + user[0] + ",gid=" + user[1] + ",mode=" + mode + ",size=" + size;
        }
    }

    /** One line: an image's repository, the tags it covers ({@code maxMajor} null = any) and its folders. */
    public record Rule(String repository, Integer maxMajor, List<Folder> folders) {
        boolean matches(String repo, String tag) {
            if (!repository.equals(repo)) {
                return false;
            }
            if (maxMajor == null) {
                return true;
            }
            Matcher leading = LEADING_NUMBER.matcher(tag);
            // a tag with no leading number (latest, alpine, bookworm) is the newest, never one of the "<=" lines; a date or a
            // build number may be longer than any int
            return leading.find() && new BigInteger(leading.group(1)).compareTo(BigInteger.valueOf(maxMajor)) <= 0;
        }
    }

    private static final List<Rule> RULES = parse(read());

    private ImageData() {
    }

    /** The rules of the shipped table, first match first. */
    public static List<Rule> rules() {
        return RULES;
    }

    /** The data folders of {@code image} (a name as Testcontainers reports it); empty when no line names its repository. */
    public static List<Folder> of(String image) {
        String repo = ImageUsers.repository(image);
        String tag = ImageUsers.tag(image);
        if (tag.isEmpty() && RULES.stream().anyMatch(rule -> rule.repository().equals(repo) && rule.maxMajor() != null)) {
            throw ImageUsers.noTag(image);
        }
        for (Rule rule : RULES) {
            if (rule.matches(repo, tag)) {
                return rule.folders();
            }
        }
        return List.of();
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
                throw new IllegalStateException(RESOURCE + ": a line is 'image | tag | folders', got '" + line + "'");
            }
            String repository = f[0].strip();
            if (repository.isEmpty() || repository.contains(":")) {
                throw new IllegalStateException(RESOURCE + ": the image is a repository alone, got '" + repository + "'");
            }
            Matcher tag = TAG.matcher(f[1].strip());
            if (!tag.matches()) {
                throw new IllegalStateException(RESOURCE + ": the tag is '*' or '<=N', got '" + f[1].strip() + "' (line '" + line + "')");
            }
            rules.add(new Rule(repository, tag.group(1) == null ? null : Integer.valueOf(tag.group(1)), folders(f[2], line)));
        }
        if (rules.isEmpty()) {
            throw new IllegalStateException(RESOURCE + " holds no rule: the table is empty or unread");
        }
        return List.copyOf(rules);
    }

    private static List<Folder> folders(String field, String line) {
        List<Folder> folders = new ArrayList<>();
        Set<String> paths = new LinkedHashSet<>();
        for (String entry : field.split(",")) {
            String e = entry.strip();
            int eq = e.indexOf('=');
            if (eq < 2 || !e.startsWith("/")) {
                throw new IllegalStateException(RESOURCE + ": a folder is '/path=size[:mode]', got '" + e + "' (line '" + line + "')");
            }
            String path = e.substring(0, eq);
            String[] sizeAndMode = e.substring(eq + 1).split(":", -1);
            if (sizeAndMode.length > 2 || !SIZE.matcher(sizeAndMode[0]).matches()
                    || (sizeAndMode.length == 2 && !MODE.matcher(sizeAndMode[1]).matches())) {
                throw new IllegalStateException(RESOURCE + ": a size is digits and k, m or g, a mode four octal digits, got '" + e
                        + "' (line '" + line + "')");
            }
            if (!paths.add(path)) {
                throw new IllegalStateException(RESOURCE + ": the folder " + path + " is named twice (line '" + line + "')");
            }
            folders.add(new Folder(path, sizeAndMode[0], sizeAndMode.length == 2 ? sizeAndMode[1] : DEFAULT_MODE));
        }
        return List.copyOf(folders);
    }

    private static String read() {
        try (InputStream in = ImageData.class.getResourceAsStream(RESOURCE)) {
            if (in == null) {
                throw new IllegalStateException(RESOURCE + " is not on the classpath next to " + ImageData.class.getName());
            }
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }
}
