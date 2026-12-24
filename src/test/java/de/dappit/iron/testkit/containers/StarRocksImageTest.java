// SPDX-License-Identifier: Apache-2.0
// Copyright (c) Dapp-IT Solutions GmbH in der Gründung

package de.dappit.iron.testkit.containers;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.api.Assertions.assertTimeout;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * The one StarRocks image lookup, judged without Docker. A planted script stands in for the consumer's image script
 * (Iron-Flow's {@code scripts/starrocks-image.sh}): the lookup runs the one {@link StarRocksImage#SCRIPT_PROPERTY} names with
 * {@code --ensure} and takes what it prints, or fails. The kit reads no file of its consumer's repository; these tests
 * plant every file they read.
 */
class StarRocksImageTest {

    private static Path plant(Path dir, String body) throws IOException {
        Path script = dir.resolve("image.sh");
        Files.writeString(script, "#!/usr/bin/env bash\n" + body + "\n");
        return script;
    }

    @Test
    void theScriptIsTheOneThePropertyNames(@TempDir Path dir) throws IOException {
        Path script = plant(dir, "exit 0");
        assertThat(StarRocksImage.script(Map.of(StarRocksImage.SCRIPT_PROPERTY, script.toString())::get)).isEqualTo(script);
        assertThat(StarRocksImage.script(Map.of(StarRocksImage.SCRIPT_PROPERTY, dir + "/./image.sh")::get)).isEqualTo(script);
    }

    @Test
    void anUnnamedScriptOrOneThatIsNoFileIsRefusedByName(@TempDir Path dir) {
        Map<String, String> none = Map.of();
        assertThatThrownBy(() -> StarRocksImage.script(none::get)).isInstanceOf(IllegalStateException.class)
                .hasMessageStartingWith(StarRocksImage.SCRIPT_PROPERTY + " names no image script");
        assertThatThrownBy(() -> StarRocksImage.script(Map.of(StarRocksImage.SCRIPT_PROPERTY, "  ")::get))
                .hasMessageStartingWith(StarRocksImage.SCRIPT_PROPERTY + " names no image script");
        assertThatThrownBy(() -> StarRocksImage.script(Map.of(StarRocksImage.SCRIPT_PROPERTY, dir.resolve("gone.sh").toString())::get))
                .isInstanceOf(IllegalStateException.class)
                .hasMessage(StarRocksImage.SCRIPT_PROPERTY + " names " + dir.resolve("gone.sh") + ", which is no file");
        assertThatThrownBy(() -> StarRocksImage.script(Map.of(StarRocksImage.SCRIPT_PROPERTY, dir.toString())::get))
                .as("a folder is no script").hasMessageEndingWith(", which is no file");
    }

    @Test
    void theImageIsWhatTheScriptPrintsWhenAskedToEnsure(@TempDir Path dir) throws IOException {
        Path script = plant(dir, "[ \"$1\" = --ensure ] || { echo \"asked $1\" >&2; exit 3; }\necho 'building' >&2\nprintf '  iron-flow-starrocks:test  \\n'");
        assertThat(StarRocksImage.run(script)).isEqualTo("iron-flow-starrocks:test");
    }

    @Test
    void aScriptThatRefusesOrPrintsNothingGivesNoImage(@TempDir Path dir) throws IOException {
        Path script = plant(dir, "echo 'runs as root, not starrocks - refusing' >&2\nexit 1");
        assertThatThrownBy(() -> StarRocksImage.run(script)).isInstanceOf(IllegalStateException.class)
                .hasMessage(script + " gave no non-root StarRocks image (exit 1)");
        plant(dir, "exit 0");
        assertThatThrownBy(() -> StarRocksImage.run(script)).isInstanceOf(IllegalStateException.class)
                .hasMessage(script + " gave no non-root StarRocks image (exit 0)");
    }

    @Test
    void aScriptThatAsksAQuestionIsAnsweredWithEndOfFile(@TempDir Path dir) throws IOException {
        Path script = plant(dir, "read -r answer && exit 4\necho iron-flow-starrocks:test");
        assertThat(StarRocksImage.run(script, Duration.ofSeconds(20))).isEqualTo("iron-flow-starrocks:test");
    }

    @Test
    void aScriptThatDoesNotEndIsStoppedWithWhatItStarted(@TempDir Path dir) throws Exception {
        Path script = plant(dir, "sleep 300 &\necho $! > '" + dir + "/child'\nwait");
        assertTimeout(Duration.ofSeconds(25), () -> assertThatThrownBy(() -> StarRocksImage.run(script, Duration.ofSeconds(2)))
                .isInstanceOf(IllegalStateException.class).hasMessage(script + " did not end within PT2S and was stopped"));
        ProcessHandle.of(Long.parseLong(Files.readString(dir.resolve("child")).strip()))
                .ifPresent(child -> child.onExit().orTimeout(10, TimeUnit.SECONDS).join());
    }

    @Test
    void aNamedImageIsTakenAsItIsAndABlankOneIsNotANaming() {
        assertThat(StarRocksImage.named("iron-flow-starrocks", () -> {
            throw new AssertionError("the script must not run when the property names an image");
        })).isEqualTo("iron-flow-starrocks");
        assertThat(StarRocksImage.named(null, () -> "iron-flow-starrocks:test")).isEqualTo("iron-flow-starrocks:test");
        assertThat(StarRocksImage.named("  ", () -> "iron-flow-starrocks:test")).isEqualTo("iron-flow-starrocks:test");
    }

    @Test
    void theStockRootImageHasNoMeasuredUser() {
        assertThatThrownBy(() -> ImageUsers.of("starrocks/allin1-ubuntu:4.1.0"))
                .as("a property naming the stock root image is refused when the container is built")
                .isInstanceOf(IllegalArgumentException.class);
        assertThat(ImageUsers.of("iron-flow-starrocks:test").user()).isEqualTo("10010:10010");
    }
}
