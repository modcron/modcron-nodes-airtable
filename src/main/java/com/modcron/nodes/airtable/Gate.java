// SPDX-License-Identifier: Apache-2.0
package com.modcron.nodes.airtable;

import com.modcron.kit.Sleeper;
import java.time.Duration;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.LongSupplier;

/**
 * Airtable's rate limit, kept before it is hit: a base allows 5 requests a second, whoever asks, so
 * every call to one base goes through that base's gate, which hands out a turn every 225 ms. The
 * nodes of one server share the gates (they are the same server's calls to the same base), whatever
 * their accounts. Past the limit Airtable blocks the base for 30 s and answers 429; a 429 seen by
 * any node puts the base's gate on hold for that long too, so the others do not walk into it.
 */
final class Gate {
  /** Airtable's limit: requests a second to one base. */
  static final int PER_SECOND = 5;

  /**
   * The time between two turns: a little over a fifth of a second, so that the 5 calls of a second
   * never land inside one second whatever the delays of the network (Airtable counts when a call
   * arrives, not when it was sent).
   */
  static final long SPACING_NANOS = 225_000_000L;

  /** How long Airtable blocks a base after its limit was passed. */
  static final Duration PENALTY = Duration.ofSeconds(30);

  private static final Map<String, Gate> GATES = new ConcurrentHashMap<>();

  /** The most gates kept; idle ones are dropped past this. */
  private static final int MOST_GATES = 1000;

  static volatile LongSupplier clock = System::nanoTime;

  private long nextTurn; // guarded by this
  private long lastUsed; // guarded by this
  private boolean fresh = true;
  private int passed; // guarded by this

  /** The gate of a base (by its id). */
  static Gate of(String base) {
    if (GATES.size() > MOST_GATES) {
      long now = clock.getAsLong();
      GATES.values().removeIf(g -> g.idle(now));
    }
    return GATES.computeIfAbsent(base, b -> new Gate());
  }

  private synchronized boolean idle(long now) {
    return !fresh && now - lastUsed > Duration.ofMinutes(5).toNanos() && nextTurn - now < 0;
  }

  /** Waits for this base's turn: at most 5 turns a second, no matter how many ask at once. */
  void pass(Sleeper waits) throws InterruptedException {
    long wait;
    synchronized (this) {
      long now = clock.getAsLong();
      if (fresh || nextTurn - now < 0) {
        nextTurn = now; // idle: this turn is now
        fresh = false;
      }
      wait = nextTurn - now;
      nextTurn += SPACING_NANOS;
      lastUsed = now;
      passed++;
    }
    if (wait > 0) {
      waits.sleep(Duration.ofNanos(wait));
    }
  }

  /** How many turns this gate has handed out: for tests. */
  synchronized int passes() {
    return passed;
  }

  /** Airtable said 429: no turn for this long (its 30 s), for every node using the base. */
  synchronized void hold(Duration time) {
    long now = clock.getAsLong();
    nextTurn = Math.max(nextTurn, now + time.toNanos());
    fresh = false;
  }

  /** Forgets every gate: for tests. */
  static void reset() {
    GATES.clear();
  }
}
