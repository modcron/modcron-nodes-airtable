// SPDX-License-Identifier: Apache-2.0
package com.modcron.nodes.airtable;

import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.JsonNodeFactory;
import tools.jackson.databind.node.ObjectNode;

/**
 * Where Airtable In has read to: the saved place. Airtable gives a record's last change as a time,
 * and many records can share one time, and a change can become visible a little after the time it
 * carries. So the place is a window, not a single time: {@code from} is the start of the window
 * (nothing older is ever sent), and {@code seen} lists the records already sent whose change is
 * inside the window, with the time of the change sent. A record is sent when its change is in the
 * window and is not in {@code seen} with that very time. The window reaches {@link #SLACK} back from
 * the newest change sent, so a change that became visible late (up to that long after its time) is
 * still sent; and it never reaches back further than {@link #MOST_SEEN} records, so the place stays
 * small however big a burst was.
 *
 * <p>Saved as {@code {"scope": "...", "from": "2026-12-08T10:00:00.000Z" or null, "seen": [[id, time], ...]}}.
 * The scope says which base, table and field it belongs to: a place of another is not used.
 */
record Place(String scope, Instant from, Map<String, Instant> seen) {
  /** How far before the newest change sent a change may still turn up late. */
  static final Duration SLACK = Duration.ofSeconds(5);

  /** The most records the place remembers. */
  static final int MOST_SEEN = 1000;

  private static final DateTimeFormatter TIME =
      DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'").withZone(ZoneOffset.UTC);

  Place {
    seen = Map.copyOf(seen);
  }

  /** A place at the start of time: every change is in the window. */
  static Place empty(String scope) {
    return new Place(scope, null, Map.of());
  }

  /** A time as Airtable writes it, to the millisecond. */
  static String format(Instant t) {
    return TIME.format(t);
  }

  /** A time Airtable wrote, or null if it is not one. */
  static Instant parse(JsonNode t) {
    if (t == null || !t.isString()) {
      return null;
    }
    try {
      return Instant.parse(t.asString());
    } catch (RuntimeException notATime) {
      return null;
    }
  }

  /** Whether a record's change is to be sent: in the window, and not sent already. */
  boolean emits(String id, Instant changed) {
    if (from != null && changed.isBefore(from)) {
      return false;
    }
    return !changed.equals(seen.get(id));
  }

  /** The place after these changes (record id, time) were sent. */
  Place after(List<Map.Entry<String, Instant>> sent) {
    if (sent.isEmpty()) {
      return this;
    }
    Map<String, Instant> all = new HashMap<>(seen);
    for (Map.Entry<String, Instant> e : sent) {
      all.merge(e.getKey(), e.getValue(), (a, b) -> a.isAfter(b) ? a : b);
    }
    Instant newest = all.values().stream().max(Instant::compareTo).orElseThrow();
    Instant start = newest.minus(SLACK);
    if (from != null && from.isAfter(start)) {
      start = from; // the window never moves back
    }
    final Instant windowStart = start;
    all.values().removeIf(t -> t.isBefore(windowStart));
    if (all.size() > MOST_SEEN) {
      List<Instant> times = new ArrayList<>(all.values());
      times.sort(Instant::compareTo);
      Instant oldestKept = times.get(times.size() - MOST_SEEN);
      Instant cut = oldestKept.plusMillis(1); // what is left out may share the oldest kept time
      if (!cut.isAfter(newest)) { // never past the newest change: a mass of changes in one millisecond stays whole
        start = cut.isAfter(start) ? cut : start;
        final Instant narrowed = start;
        all.values().removeIf(t -> t.isBefore(narrowed));
      }
    }
    return new Place(scope, start, all);
  }

  JsonNode toJson() {
    ObjectNode o = JsonNodeFactory.instance.objectNode();
    o.put("scope", scope);
    if (from == null) {
      o.putNull("from");
    } else {
      o.put("from", format(from));
    }
    ArrayNode a = o.putArray("seen");
    seen.entrySet().stream()
        .sorted(Map.Entry.<String, Instant>comparingByValue().thenComparing(Map.Entry.comparingByKey()))
        .forEach(e -> a.addArray().add(e.getKey()).add(format(e.getValue())));
    return o;
  }

  /** The place saved as JSON, or null if it is not one of this version's. */
  static Place read(JsonNode j) {
    if (j == null || !j.isObject() || !j.path("scope").isString() || !j.path("seen").isArray()) {
      return null;
    }
    Map<String, Instant> seen = new HashMap<>();
    for (JsonNode e : j.path("seen")) {
      Instant t = parse(e.path(1));
      if (!e.path(0).isString() || t == null) {
        return null;
      }
      seen.put(e.path(0).asString(), t);
    }
    Instant from = parse(j.path("from"));
    if (!j.path("from").isNull() && from == null) {
      return null;
    }
    return new Place(j.path("scope").asString(), from, seen);
  }
}
