// SPDX-License-Identifier: Apache-2.0
// Copyright (c) Dapp-IT Solutions GmbH in der Gründung

package de.dappit.iron.testkit.containers;

import static org.assertj.core.api.Assertions.assertThat;

import java.lang.reflect.Method;
import java.time.Duration;
import java.util.Map;
import java.util.function.Function;
import org.junit.jupiter.api.Test;
import org.testcontainers.containers.JdbcDatabaseContainer;
import org.testcontainers.mysql.MySQLContainer;

/**
 * The measured waits reach the wait Testcontainers really runs, without Docker (no container starts). A
 * MySQL's first start beside other heavy jobs outlasted the 120 s an attempt Testcontainers waits by default, in all
 * three attempts, in three jobs ({@code HardenedContainersLiveTest[5]}).
 */
class StartupWaitsTest {

    private static final Function<String, String> NO_RYUK = Map.of("TESTCONTAINERS_RYUK_DISABLED", "true")::get;

    /** The seconds a JDBC container's readiness check runs for: what its wait loop reads (2.0.5's protected getter). */
    private static int startupTimeoutSeconds(Object container) throws Exception {
        Method seconds = JdbcDatabaseContainer.class.getDeclaredMethod("getStartupTimeoutSeconds");
        seconds.setAccessible(true);
        return (int) seconds.invoke(container);
    }

    @Test
    void testcontainersOwnMysqlWaitIsTheOneMeasuredTooShort() throws Exception {
        MySQLContainer plain = HardenedContainers.nonRoot(new MySQLContainer("mysql:9.7.4"), "999:999", NO_RYUK);
        assertThat(startupTimeoutSeconds(plain)).as("Testcontainers' own wait, an attempt").isEqualTo(120)
                .isLessThan(StartupWaits.MYSQL_SECONDS);
        MySQLContainer waited = HardenedContainers.nonRoot(new MySQLContainer("mysql:9.7.4")
                .withStartupTimeoutSeconds(StartupWaits.MYSQL_SECONDS), "999:999", NO_RYUK);
        assertThat(startupTimeoutSeconds(waited)).isEqualTo(StartupWaits.MYSQL_SECONDS);
    }

    /**
     * Why the wait is raised with {@code withStartupTimeoutSeconds} and nothing else. {@code
     * GenericContainer.withStartupTimeout(Duration)} configures the wait strategy, which a {@code JdbcDatabaseContainer}
     * replaces with its own readiness loop (a JDBC connect and a test query), and that loop reads only the seconds field.
     * A Duration wait on a MySQL container looks like a fix and leaves the 120 s an attempt untouched.
     */
    @Test
    void aDurationWaitDoesNotReachAJdbcContainersReadinessLoop() throws Exception {
        MySQLContainer durationOnly = HardenedContainers.nonRoot(new MySQLContainer("mysql:9.7.4")
                .withStartupTimeout(Duration.ofSeconds(StartupWaits.MYSQL_SECONDS)), "999:999", NO_RYUK);
        assertThat(startupTimeoutSeconds(durationOnly)).isEqualTo(120);
    }

    @Test
    void theLiveTestWaitsForMysqlsFirstStartAsLongAsMeasured() throws Exception {
        HardenedContainersLiveTest.Case mysql = HardenedContainersLiveTest.cases().stream()
                .filter(c -> c.name().startsWith("mysql:")).findFirst().orElseThrow();
        assertThat(startupTimeoutSeconds(mysql.container().call())).as(mysql.name())
                .isEqualTo(StartupWaits.MYSQL_SECONDS);
    }

    @Test
    void theLiveTestStartsNoImageWhoseNameMovesToTheNextRelease() {
        assertThat(HardenedContainersLiveTest.cases()).extracting(HardenedContainersLiveTest.Case::name)
                .allSatisfy(image -> assertThat(ImageUsers.tag(image)).as(image).isNotEmpty().isNotEqualTo("latest"));
    }
}
