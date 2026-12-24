// SPDX-License-Identifier: Apache-2.0
// Copyright (c) Dapp-IT Solutions GmbH in der Gründung

package de.dappit.iron.testkit.containers;

/**
 * How long a test image's start is waited for where Testcontainers' own wait was MEASURED too short.
 * Each value carries its measurement: a wait is raised on evidence, never guessed, and a start that never becomes
 * ready still fails the run.
 */
public final class StartupWaits {

    /**
     * MySQL's first start ({@code MySQLContainer.withStartupTimeoutSeconds}): the entrypoint initializes the data
     * directory, starts a temporary server, loads the time zones, creates the user and the database, stops it and
     * starts the server, all before the JDBC check that Testcontainers waits 120 s for, an attempt, three attempts each
     * booting from zero. Measured in the logs of Iron-Flow's test jobs to 2026-12-05: 635 starts of mysql:9.7.4, p50 33 s, p90
     * 80 s, p99 121 s, the longest 249 s (one attempt); 376 of mysql:8.4.13, the longest 122 s. Beside the
     * other heavy jobs (load 20-30 on 16 CPUs) a hardened mysql:9.7.4 took 135 s to be ready on 3306 (2026-12-05), and
     * three jobs lost all three attempts (in one, each temporary server up after 116-117 s, then cut).
     * 300 s is above the longest start measured.
     */
    public static final int MYSQL_SECONDS = 300;

    private StartupWaits() {
    }
}
