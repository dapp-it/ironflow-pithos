// SPDX-License-Identifier: Apache-2.0
// Copyright (c) Dapp-IT Solutions GmbH in der Gründung

package de.dappit.iron.testkit.containers;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.List;
import org.junit.jupiter.api.Test;

/** The table of data folders, judged without Docker: what each image maps to and what a malformed line is refused with. */
class ImageDataTest {

    /** The tags are INPUT to the table's version rule, never a pin: they are joined to the repository so no file spells a second tag. */
    private static List<String> pathsOf(String repository, String tag) {
        return ImageData.of(repository + ":" + tag).stream().map(ImageData.Folder::path).toList();
    }

    @Test
    void postgresFoldersFollowTheMajorVersionAndANewestTagIsTheNewestLayout() {
        for (String older : new String[] {"16", "16-alpine", "17.9-bookworm", "9.6.24", "10"}) {
            assertThat(pathsOf("postgres", older)).as(older).containsExactly("/var/lib/postgresql/data");
        }
        assertThat(ImageData.of("docker.io/library/" + "postgres:" + "9.6.24")).extracting(ImageData.Folder::path)
                .containsExactly("/var/lib/postgresql/data");
        for (String newest : new String[] {"18", "18.6", "19", "latest", "alpine", "bookworm", "20270101123456789"}) {
            assertThat(pathsOf("postgres", newest)).as("'" + newest + "'").containsExactly("/var/lib/postgresql");
        }
        assertThat(ImageData.of("postgres:16").getFirst().mode()).as("17 and older: PGDATA itself, which PostgreSQL wants 0700")
                .isEqualTo("0700");
        assertThat(ImageData.of("postgres:18.6").getFirst().mode()).isEqualTo("0755");
    }

    @Test
    void anImageWithoutATagIsRefusedWhereItsFoldersDependOnTheTag() {
        for (String image : new String[] {"postgres", "postgres@sha256:abc", "docker.io/library/postgres@sha256:abc"}) {
            assertThatThrownBy(() -> ImageData.of(image)).as(image).isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("'" + image + "' names no tag");
        }
        assertThat(ImageData.of("mysql@sha256:abc")).as("one line for every tag").hasSize(1);
    }

    @Test
    void anImageNoLineNamesHasNoFolderAndARegistryOrDigestChangesNothing() {
        assertThat(ImageData.of("redis:7-alpine")).isEmpty();
        assertThat(ImageData.of("nginx:1.31.8-alpine@sha256:785835ea65db4bba6f021acc0f3be91b0fef76a53fe41f8588c6698d2aed0606")).isEmpty();
        assertThat(ImageData.of("registry.example/mysql:9.7.4")).as("a repository on another registry is another image").isEmpty();
        assertThat(ImageData.of("mysql:9.7.4@sha256:abc")).extracting(ImageData.Folder::path).containsExactly("/var/lib/mysql");
    }

    @Test
    void everyImageTheTableNamesHasAMeasuredUserSoItsFoldersHaveAnOwner() {
        List<String> users = ImageUsers.rules().stream().map(ImageUsers.Rule::repository).toList();
        for (ImageData.Rule rule : ImageData.rules()) {
            assertThat(users).as("image-users.txt names " + rule.repository() + ", the owner of its tmpfs").contains(rule.repository());
        }
    }

    @Test
    void everyFolderIsAbsoluteBoundedAndTheOptionsNameTheOwnerTheModeAndTheSize() {
        for (ImageData.Rule rule : ImageData.rules()) {
            assertThat(rule.folders()).as(rule.repository()).isNotEmpty();
            for (ImageData.Folder folder : rule.folders()) {
                assertThat(folder.path()).startsWith("/");
                assertThat(folder.size()).matches("[1-9][0-9]*[kmg]");
                assertThat(folder.options("999:1000")).isEqualTo("uid=999,gid=1000,mode=" + folder.mode() + ",size=" + folder.size());
            }
        }
        assertThatThrownBy(() -> ImageData.of("postgres:18.6").getFirst().options("0:0")).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> ImageData.of("postgres:18.6").getFirst().options("postgres")).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void theFirstMatchingLineWins() {
        List<ImageData.Rule> rules = ImageData.parse("""
                postgres | <=17 | /old=1g:0700
                postgres | * | /new=2g
                """);
        assertThat(rules).hasSize(2);
        assertThat(rules.getFirst().matches("postgres", "16")).isTrue();
        assertThat(rules.getFirst().matches("postgres", "18")).isFalse();
        assertThat(rules.getFirst().matches("postgres", "latest")).as("no leading number: never a <= line").isFalse();
        assertThat(rules.get(1).matches("postgres", "latest")).isTrue();
        assertThat(rules.get(1).matches("mysql", "latest")).isFalse();
    }

    @Test
    void aMalformedLineIsRefusedAndNamesTheLine() {
        for (String bad : new String[] {
                "postgres | * ",                                   // too few fields
                "postgres:16 | * | /d=1g",                          // an image is a repository alone
                "postgres | >=18 | /d=1g",                          // only * and <=N
                "postgres | * | d=1g",                              // a relative folder
                "postgres | * | /d",                                // no size
                "postgres | * | /d=0g",                             // a zero size
                "postgres | * | /d=1t",                             // a unit the table does not use
                "postgres | * | /d=1g:755",                         // a mode is four octal digits
                "postgres | * | /d=1g:0780",                        // 8 is not octal
                "postgres | * | /d=1g:0700:x",                      // an extra field
                "postgres | * | /d=1g, /d=2g",                      // the same folder twice
                "postgres | * | ",                                  // no folder
        }) {
            assertThatThrownBy(() -> ImageData.parse(bad)).as(bad).isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining("image-data.txt");
        }
        assertThatThrownBy(() -> ImageData.parse("# nothing\n\n")).isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("no rule");
    }
}
