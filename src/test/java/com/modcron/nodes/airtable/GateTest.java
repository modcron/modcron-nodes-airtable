// SPDX-License-Identifier: Apache-2.0
package com.modcron.nodes.airtable;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/** Airtable's 5 requests a second to a base, kept on a clock the test moves. */
class GateTest {
  final AtomicLong now = new AtomicLong(1_000_000_000_000L);
  final List<Duration> slept = new ArrayList<>();

  @BeforeEach
  void clock() {
    Gate.reset();
    Gate.clock = now::get;
  }

  @AfterEach
  void real() {
    Gate.clock = System::nanoTime;
    Gate.reset();
  }

  void pass(Gate g) throws Exception {
    g.pass(d -> {
      slept.add(d);
      now.addAndGet(d.toNanos());
    });
  }

  @Test
  void aSecondOfCallsIsFiveAtMostAndTheNextOnesWait() throws Exception {
    Gate g = Gate.of("appA");
    long start = now.get();
    List<Long> at = new ArrayList<>();
    for (int i = 0; i < 12; i++) {
      pass(g);
      at.add(now.get() - start);
    }
    for (int i = 0; i + 5 < at.size(); i++) {
      assertThat(at.get(i + 5) - at.get(i)).as("calls " + i + " to " + (i + 5)).isGreaterThanOrEqualTo(1_000_000_000L);
    }
    assertThat(at.get(0)).isZero(); // an idle base is not made to wait
  }

  @Test
  void basesAreIndependentAndAnIdleBaseHasNoDebt() throws Exception {
    Gate a = Gate.of("appA");
    Gate b = Gate.of("appB");
    for (int i = 0; i < 4; i++) {
      pass(a);
    }
    slept.clear();
    pass(b);
    assertThat(slept).isEmpty();
    now.addAndGet(Duration.ofMinutes(1).toNanos());
    pass(a);
    assertThat(slept).isEmpty();
    assertThat(Gate.of("appA")).isSameAs(a);
  }

  @Test
  void aBaseOnHoldAfterA429WaitsForTheWholeHold() throws Exception {
    Gate g = Gate.of("appA");
    pass(g);
    slept.clear();
    g.hold(Gate.PENALTY);
    pass(g);
    assertThat(slept).hasSize(1);
    assertThat(slept.getFirst()).isBetween(Duration.ofSeconds(29), Duration.ofSeconds(30));
  }
}
