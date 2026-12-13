// SPDX-License-Identifier: Apache-2.0
package com.modcron.nodes.airtable;

import static org.assertj.core.api.Assertions.assertThat;

import com.modcron.testing.NodeHarness;
import java.time.Duration;
import java.util.Map;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.node.ObjectNode;

/**
 * A call the kit makes again (after a 429's wait, a 5xx) takes its turn at the base's gate on every
 * try, not only the first: each try is counted by the gate, and a burst of calls with retries among
 * them never puts more than 5 requests a second to the base.
 */
class GateRetriesTest {
  FakeAirtable air;
  FakeAirtable.Table tasks;

  @BeforeEach
  void up() throws Exception {
    Gate.reset();
    air = FakeAirtable.start();
    air.enforceRate = false;
    tasks = air.table("Tasks", "Name", "singleLineText");
    for (int i = 0; i < 3; i++) {
      air.add(tasks, (ObjectNode) FakeAirtable.JSON.readTree("{\"Name\":\"task " + i + "\"}"));
    }
  }

  @AfterEach
  void down() {
    Gate.clock = System::nanoTime;
    air.close();
  }

  long turns() {
    return Gate.of(FakeAirtable.BASE).passes();
  }

  @Test
  void eachTryAfterAServerErrorIsATurnToo() throws Exception {
    air.failNext(
        FakeAirtable.Reply.error(503, "SERVICE_UNAVAILABLE", "Service unavailable"),
        FakeAirtable.Reply.error(503, "SERVICE_UNAVAILABLE", "Service unavailable"));
    try (NodeHarness h = Rig.node(air, Map.of("table", "Tasks")).start()) {
      h.send("{}");
      for (int i = 0; i < 40 && h.received("out").isEmpty(); i++) {
        Rounds.sleep(50);
        h.advance(Duration.ofSeconds(10)); // each wait of the kit's tries is let go as it begins
      }
      assertThat(h.received("out")).hasSize(1);
      assertThat(air.requests("GET").stream().filter(s -> s.path().endsWith("/Tasks")).count()).isEqualTo(3);
      assertThat(turns()).isEqualTo(3);
    }
  }

  @Test
  void aWriteIsOneTurnAndNeverSentAgain() throws Exception {
    air.failNext(FakeAirtable.Reply.error(503, "SERVICE_UNAVAILABLE", "Service unavailable"));
    try (NodeHarness h =
        Rig.node(air, Map.of("operation", "create records", "table", "Tasks")).start()) {
      h.send("{\"fields\":{\"Name\":\"new\"}}");
      assertThat(h.nextError().error().what()).contains("503");
      assertThat(air.requests("POST")).hasSize(1);
      assertThat(turns()).isEqualTo(1);
    }
  }

  @Test
  void aBurstWithRetriesAmongItNeverPutsMoreThanFiveRequestsASecondToTheBase() throws Exception {
    air.enforceRate = true;
    java.util.concurrent.atomic.AtomicLong now = new java.util.concurrent.atomic.AtomicLong(1_000_000_000_000L);
    Gate.clock = now::get; // both the gate and the stand-in count in this time, moved by hand
    air.arrival = now::get;
    // the first calls are answered 503 and are made again after the kit's wait: those tries count
    // against the same five a second as everything else
    air.failNext(
        FakeAirtable.Reply.error(503, "SERVICE_UNAVAILABLE", "Service unavailable"),
        FakeAirtable.Reply.error(503, "SERVICE_UNAVAILABLE", "Service unavailable"),
        FakeAirtable.Reply.error(503, "SERVICE_UNAVAILABLE", "Service unavailable"),
        FakeAirtable.Reply.error(503, "SERVICE_UNAVAILABLE", "Service unavailable"));
    try (NodeHarness h = Rig.node(air, Map.of("table", "Tasks")).start()) {
      for (int i = 0; i < 12; i++) {
        h.send("{}");
      }
      for (int i = 0; i < 2000 && h.received("out").size() + h.received("error").size() < 12; i++) {
        Rounds.sleep(10);
        now.addAndGet(Duration.ofMillis(50).toNanos());
        h.advance(Duration.ofMillis(50));
      }
      assertThat(h.received("out")).hasSize(12);
      assertThat(air.mostInASecond()).isLessThanOrEqualTo(Gate.PER_SECOND);
      assertThat(turns()).isEqualTo(air.requests("GET").stream().filter(s -> s.path().startsWith("/v0/app")).count());
    }
  }
}
