// SPDX-License-Identifier: Apache-2.0
// Copyright (c) Dapp-IT Solutions GmbH in der Gründung

package de.dappit.iron.testkit.heap;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.junit.jupiter.api.Test;

class HeapMeterTest {

    @Test
    void theAnswersSizeAndTheFailureOfACallAreRead() throws Exception {
        for (long before = Long.MAX_VALUE, now; (now = HeapMeter.usedAfterGc()) < before - (1 << 20); before = now) {
            Thread.sleep(50);                   // what the tests before this one left is collected first
        }
        HeapMeter.Reading held = HeapMeter.measure("64 MiB", () -> new byte[64 << 20], answer -> answer.length + " bytes");
        assertThat(held.outcome()).isEqualTo("ok");
        assertThat(held.size()).isEqualTo("67108864 bytes");
        assertThat(held.retainedBytes()).as("half of it: what other tests left may be collected meanwhile").isGreaterThan(32L << 20);

        HeapMeter.Reading failed = HeapMeter.measure("fails", () -> {
            throw new IllegalStateException("no | answer");
        }, String::valueOf);
        assertThat(failed.outcome()).isEqualTo("IllegalStateException: no / answer");
    }

    @Test
    void anAssertionThatFailsInTheCallLeavesNoSamplerBehind() {
        assertThatThrownBy(() -> HeapMeter.measure("asserts", () -> {
            throw new AssertionError("the call's own assertion");
        }, String::valueOf)).isInstanceOf(AssertionError.class).hasMessage("the call's own assertion");
        assertThat(Thread.getAllStackTraces().keySet()).extracting(Thread::getName).doesNotContain("heap-meter");
    }
}
