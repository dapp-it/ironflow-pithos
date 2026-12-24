// SPDX-License-Identifier: Apache-2.0
// Copyright (c) Dapp-IT Solutions GmbH in der Gründung

package de.dappit.iron.testkit.containers;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;
import java.util.function.UnaryOperator;

/**
 * The ONE lookup of the non-root StarRocks image a test boots, so that its rule is written once and not in each test class
 * that boots one. It stands beside
 * {@link HardenedContainers}, which then runs the image as its measured user. The image is the one the consumer's image script
 * prints when run with {@code --ensure}: built when missing or stale, reused otherwise. The script holds the logic (the
 * source-hash label, the USER check) and refuses an image that does not run as the starrocks user, so the stock all-in-one image
 * (root: every root container draws from one host-wide root inotify budget, and once it is spent they all fail) never comes back
 * from here. Fails, never falls back to the root image. The script lies in the consumer's repository, never in this kit's: the
 * consumer's build names it in {@link #SCRIPT_PROPERTY}, so the kit works in a repository laid out in any other way.
 */
public final class StarRocksImage {

    /** The system property that names the image script; the build that runs the test sets it (a surefire system property). */
    public static final String SCRIPT_PROPERTY = "iron.testkit.starrocks-image.script";

    /** How long the script may take: a cold build is a few minutes. */
    static final Duration LIMIT = Duration.ofMinutes(20);

    private static String ensured;

    private StarRocksImage() {
    }

    /** The image the script gives, asked once per JVM (a cold build takes a few minutes; every later call reuses it). */
    public static synchronized String ensure() {
        if (ensured == null) {
            ensured = run(script(System::getProperty));
        }
        return ensured;
    }

    /**
     * The image the system property {@code property} names when it names one, else {@link #ensure()}. A named image is
     * taken as it is: {@link HardenedContainers#nonRoot} refuses it unless {@code image-users.txt} measures its user, and
     * the stock root image has no line there.
     */
    public static String orProperty(String property) {
        return named(System.getProperty(property), StarRocksImage::ensure);
    }

    /** {@code named} when it is not blank, else what {@code ensure} gives. */
    static String named(String named, Supplier<String> ensure) {
        return named != null && !named.isBlank() ? named : ensure.get();
    }

    /** The script {@code properties} name under {@link #SCRIPT_PROPERTY}: unnamed, or naming no file, is refused by name. */
    static Path script(UnaryOperator<String> properties) {
        String named = properties.apply(SCRIPT_PROPERTY);
        if (named == null || named.isBlank()) {
            throw new IllegalStateException(SCRIPT_PROPERTY + " names no image script: the build that runs this test names the"
                    + " script that prints its non-root StarRocks image, as a system property of its surefire");
        }
        Path script = Path.of(named).toAbsolutePath().normalize();
        if (!Files.isRegularFile(script)) {
            throw new IllegalStateException(SCRIPT_PROPERTY + " names " + script + ", which is no file");
        }
        return script;
    }

    /**
     * What {@code bash <script> --ensure} prints on stdout, stripped; its stderr (the build log, its refusal) goes to this
     * JVM's. Exit non-zero or nothing printed: no image. It gets an empty stdin, so a question it asks is answered with "end of
     * file", and it has {@link #LIMIT}: after that it is stopped with everything it started.
     */
    static String run(Path script) {
        return run(script, LIMIT);
    }

    static String run(Path script, Duration limit) {
        Path printed = null;
        Process p = null;
        try {
            printed = Files.createTempFile("starrocks-image", ".txt");      // a file: a child that outlives the script holds no pipe open
            p = new ProcessBuilder("bash", script.toString(), "--ensure").redirectInput(new File("/dev/null"))
                    .redirectOutput(printed.toFile()).redirectError(ProcessBuilder.Redirect.INHERIT).start();
            if (!p.waitFor(limit.toMillis(), TimeUnit.MILLISECONDS)) {
                throw new IllegalStateException(script + " did not end within " + limit + " and was stopped");
            }
            String out = Files.readString(printed).strip();
            if (p.exitValue() != 0 || out.isEmpty()) {
                throw new IllegalStateException(script + " gave no non-root StarRocks image (exit " + p.exitValue() + ")");
            }
            return out;
        } catch (IOException e) {
            throw new IllegalStateException("could not run " + script + ": " + e, e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("interrupted while " + script + " ran", e);
        } finally {
            if (p != null && p.isAlive()) {
                p.descendants().forEach(ProcessHandle::destroyForcibly);
                p.destroyForcibly();
            }
            if (printed != null) {
                printed.toFile().delete();
            }
        }
    }
}
