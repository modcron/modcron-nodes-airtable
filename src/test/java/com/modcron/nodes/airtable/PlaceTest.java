// SPDX-License-Identifier: Apache-2.0
package com.modcron.nodes.airtable;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/** The saved place: its window, its size, its form on disk. */
class PlaceTest {
  static Instant t(String s) {
    return Instant.parse("2026-12-08T10:00:" + s + "Z");
  }

  static Map.Entry<String, Instant> sent(String id, String time) {
    return Map.entry(id, t(time));
  }

  @Test
  void aChangeIsSentOnceAtItsTimeAndAgainWhenItChangesAgain() {
    Place p = Place.empty("s");
    assertThat(p.emits("recA", t("01.000"))).isTrue();
    p = p.after(List.of(sent("recA", "01.000")));
    assertThat(p.emits("recA", t("01.000"))).isFalse();
    assertThat(p.emits("recB", t("01.000"))).isTrue(); // another record at the same time
    assertThat(p.emits("recA", t("01.001"))).isTrue(); // the same record, changed again
  }

  @Test
  void theWindowReachesBackFiveSecondsAndNeverMovesBack() {
    Place p = Place.empty("s").after(List.of(sent("recA", "10.000"), sent("recB", "20.000")));
    assertThat(p.from()).isEqualTo(t("15.000"));
    assertThat(p.seen()).containsOnlyKeys("recB"); // recA is older than the window
    assertThat(p.emits("recC", t("16.000"))).isTrue(); // late, but inside the window
    assertThat(p.emits("recC", t("14.999"))).isFalse(); // before it: never
    Place q = p.after(List.of(sent("recD", "17.000"))); // older than the newest: the window stays
    assertThat(q.from()).isEqualTo(t("15.000"));
    assertThat(q.seen()).containsOnlyKeys("recB", "recD");
  }

  @Test
  void aBurstKeepsThePlaceSmallWithoutRepeatingAnything() {
    List<Map.Entry<String, Instant>> burst = new ArrayList<>();
    for (int i = 0; i < 5000; i++) {
      burst.add(Map.entry("rec" + i, Instant.parse("2026-12-08T10:00:00Z").plusMillis(i))); // 5 s of changes
    }
    Place p = Place.empty("s").after(burst);
    assertThat(p.seen().size()).isLessThanOrEqualTo(Place.MOST_SEEN);
    // everything sent is still known as sent, or lies before the window: nothing is sent twice
    for (var e : burst) {
      assertThat(p.emits(e.getKey(), e.getValue())).as(e.getKey()).isFalse();
    }
    assertThat(p.emits("recNew", Instant.parse("2026-12-08T10:00:05Z"))).isTrue();
  }

  @Test
  void aMassOfChangesInOneMillisecondIsKeptWhole() {
    List<Map.Entry<String, Instant>> burst = new ArrayList<>();
    for (int i = 0; i < 1500; i++) {
      burst.add(Map.entry("rec" + i, t("05.000")));
    }
    Place p = Place.empty("s").after(burst);
    assertThat(p.seen()).hasSize(1500); // a cut here would make records of that very millisecond unreachable
    assertThat(p.emits("recOther", t("05.000"))).isTrue();
  }

  @Test
  void itIsSavedAndReadBackAsItWas() {
    Place p = Place.empty("appX/Tasks/Modified").after(List.of(sent("recA", "10.250"), sent("recB", "10.500")));
    var json = p.toJson();
    assertThat(json.toString())
        .isEqualTo("{\"scope\":\"appX/Tasks/Modified\",\"from\":\"2026-12-08T10:00:05.500Z\","
            + "\"seen\":[[\"recA\",\"2026-12-08T10:00:10.250Z\"],[\"recB\",\"2026-12-08T10:00:10.500Z\"]]}");
    assertThat(Place.read(json)).isEqualTo(p);
    assertThat(Place.read(Place.empty("s").toJson()).from()).isNull();
  }

  @Test
  void whatIsNotAPlaceIsNotRead() {
    assertThat(Place.read(null)).isNull();
    assertThat(Place.read(Support.F.numberNode(5))).isNull();
    assertThat(Place.read(FakeAirtable.JSON.readTree("{\"scope\":\"s\",\"from\":\"not a time\",\"seen\":[]}"))).isNull();
    assertThat(Place.read(FakeAirtable.JSON.readTree("{\"scope\":\"s\",\"from\":null,\"seen\":[[\"r\",\"nope\"]]}"))).isNull();
  }
}
