// SPDX-License-Identifier: Apache-2.0
package com.modcron.nodes.airtable;

import static org.assertj.core.api.Assertions.assertThat;

import com.modcron.kit.PollingTrigger;
import com.modcron.node.Context;
import com.modcron.node.Message;
import com.modcron.node.NodeType;
import com.modcron.node.TriggerHost;
import com.modcron.testing.NodeHarness;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;

/** Airtable In on the stand-in Airtable. */
class AirtableInTest {
  static final Duration EVERY = Duration.ofSeconds(60);

  FakeAirtable air;
  FakeAirtable.Table tasks;

  @BeforeEach
  void up() throws Exception {
    Gate.reset();
    Rig.WAITS.clear();
    air = FakeAirtable.start();
    air.enforceRate = false;
    tasks = air.table("Tasks", "Name", "singleLineText", "Status", "singleLineText");
    air.field(tasks, "Modified", "lastModifiedTime");
  }

  @AfterEach
  void down() {
    air.close();
  }

  static JsonNode fields(String json) {
    return FakeAirtable.JSON.readTree(json);
  }

  FakeAirtable.Rec add(String name) {
    return air.add(tasks, fields("{\"Name\":\"" + name + "\",\"Status\":\"Open\"}"));
  }

  NodeHarness.Builder in(Map<String, ?> config) {
    var c = new java.util.HashMap<String, Object>();
    c.put("table", "Tasks");
    c.putAll(config);
    return Rig.in(air, c);
  }

  static List<String> names(NodeHarness h) {
    return h.received("out").stream().map(m -> m.payload().path("fields").path("Name").asString()).toList();
  }

  static List<String> changes(NodeHarness h) {
    return h.received("out").stream().map(m -> m.payload().path("change").asString()).toList();
  }

  static void poll(NodeHarness h) {
    Rounds.advance(h, EVERY);
  }

  List<FakeAirtable.Seen> lists() {
    return air.requests("GET").stream().filter(s -> s.path().equals("/v0/" + FakeAirtable.BASE + "/Tasks")).toList();
  }

  // ---------------------------------------------------------------- what it sends

  @Test
  void itSendsNothingThatIsAlreadyThereThenWhatIsNewAndWhatChanged() {
    var a = add("old a");
    add("old b");
    air.tick(1000);
    try (NodeHarness h = Rounds.started(in(Map.of()))) {
      assertThat(h.received("out")).isEmpty();
      poll(h);
      assertThat(h.received("out")).isEmpty(); // nothing happened: nothing sent
      air.tick(1000);
      add("new c");
      air.tick(1000);
      air.change(tasks, a.id, fields("{\"Status\":\"Done\"}"));
      poll(h);
      assertThat(names(h)).containsExactly("new c", "old a");
      assertThat(changes(h)).containsExactly("created", "updated");
      JsonNode m = h.received("out").get(1).payload();
      assertThat(m.path("id").asString()).isEqualTo(a.id);
      assertThat(m.path("fields").path("Status").asString()).isEqualTo("Done");
      assertThat(m.path("modifiedTime").asString()).isEqualTo("2026-12-08T10:00:03.000Z");
      assertThat(m.path("createdTime").asString()).isEqualTo("2026-12-08T10:00:00.000Z");
      assertThat(m.path("base").asString()).isEqualTo(FakeAirtable.BASE);
      assertThat(m.path("table").asString()).isEqualTo("Tasks");
      poll(h);
      assertThat(h.received("out")).hasSize(2); // no change since: nothing again
    }
  }

  @Test
  void aRecordChangedSeveralTimesBetweenPollsIsSentOnceAsItIsThen() {
    var a = add("a");
    air.tick(1000);
    try (NodeHarness h = Rounds.started(in(Map.of()))) {
      for (int i = 1; i <= 3; i++) {
        air.tick(1000);
        air.change(tasks, a.id, fields("{\"Status\":\"step " + i + "\"}"));
      }
      poll(h);
      assertThat(h.received("out")).hasSize(1);
      assertThat(h.received("out").get(0).payload().path("fields").path("Status").asString()).isEqualTo("step 3");
    }
  }

  @Test
  void aRecordMadeAndChangedBetweenPollsIsNew() {
    try (NodeHarness h = Rounds.started(in(Map.of()))) {
      air.tick(1000);
      var a = add("a");
      air.tick(1000);
      air.change(tasks, a.id, fields("{\"Status\":\"Done\"}"));
      poll(h);
      assertThat(changes(h)).containsExactly("created");
    }
  }

  @Test
  void newOnlyAndChangedOnlyKeepTheirOwnAndStillMoveOn() {
    var a = add("a");
    air.tick(1000);
    try (NodeHarness h = Rounds.started(in(Map.of("send", "new")));
        NodeHarness c = Rounds.started(in(Map.of("send", "changed")))) {
      air.tick(1000);
      add("b");
      air.tick(1000);
      air.change(tasks, a.id, fields("{\"Status\":\"Done\"}"));
      poll(h);
      poll(c);
      assertThat(names(h)).containsExactly("b");
      assertThat(names(c)).containsExactly("a");
      poll(h);
      poll(c);
      assertThat(h.received("out")).hasSize(1);
      assertThat(c.received("out")).hasSize(1);
    }
  }

  @Test
  void everyRecordFirstSendsWhatThereIsOldestChangeFirstThenGoesOn() {
    for (int i = 0; i < 250; i++) {
      air.tick(10);
      add("r" + i);
    }
    try (NodeHarness h = Rounds.started(in(Map.of("start", "every record first")))) {
      List<String> got = names(h);
      assertThat(got).hasSize(250);
      for (int i = 0; i < 250; i++) {
        assertThat(got.get(i)).isEqualTo("r" + i);
      }
      assertThat(changes(h)).allMatch(c -> c.equals("created"));
      // a page at a time, the next page of the same query where it can be
      assertThat(lists().get(0).q("offset")).isNull();
      assertThat(lists().get(0).q("pageSize")).isEqualTo("100");
      assertThat(lists().get(1).q("offset")).isNull(); // the next poll asks again from the saved place
      assertThat(lists().get(1).q("filterByFormula")).contains("IS_BEFORE");
      poll(h);
      assertThat(h.received("out")).hasSize(250);
    }
  }

  @Test
  void aFilterFormulaOfTheUsersIsAskedWithTheWindow() {
    add("x");
    air.tick(1000);
    try (NodeHarness h = Rounds.started(in(Map.of("filterFormula", "{Status} = 'Open'")))) {
      air.tick(1000);
      add("open one");
      air.tick(1000);
      air.add(tasks, fields("{\"Name\":\"done one\",\"Status\":\"Done\"}"));
      poll(h);
      assertThat(names(h)).containsExactly("open one");
      String f = lists().getLast().q("filterByFormula");
      assertThat(f).startsWith("AND(NOT(IS_BEFORE({Modified}, '2026-12-08T09:59:55.000Z')), ").endsWith("), ({Status} = 'Open'))");
    }
  }

  // ---------------------------------------------------------------- no repeat, no loss

  @Test
  void aRestartLosesAndRepeatsNothing() {
    add("a");
    air.tick(1000);
    try (NodeHarness h = Rounds.started(in(Map.of()))) {
      air.tick(1000);
      add("b");
      add("c"); // the same millisecond as b
      poll(h);
      assertThat(names(h)).containsExactlyInAnyOrder("b", "c");
      h.restart(); // as a server restart or an upgrade does: node context stays
      Rounds.quiet();
      assertThat(h.received("out")).hasSize(2); // nothing again
      add("d"); // the same millisecond as b and c, after the restart
      air.tick(500);
      add("e");
      poll(h);
      assertThat(names(h)).containsExactlyInAnyOrder("b", "c", "d", "e");
      assertThat(new HashSet<>(names(h))).hasSize(4);
      poll(h);
      assertThat(h.received("out")).hasSize(4);
    }
  }

  @Test
  void changesWhileItWasStoppedAreSentWhenItStartsAgain() {
    add("a");
    air.tick(1000);
    try (NodeHarness h = Rounds.started(in(Map.of()))) {
      air.tick(1000);
      add("while stopped");
      air.tick(1000);
      add("also while stopped");
      h.restart();
      Rounds.quiet();
      poll(h);
      assertThat(names(h)).containsExactly("while stopped", "also while stopped");
    }
  }

  @Test
  void manyChangesInOneMillisecondAreAllSentOnceAcrossPages() {
    for (int i = 0; i < 230; i++) {
      add("same " + i); // the clock stands still: one time for all
    }
    air.tick(1000);
    try (NodeHarness h = Rounds.started(in(Map.of("start", "every record first")))) {
      assertThat(names(h)).hasSize(230);
      assertThat(new HashSet<>(names(h))).hasSize(230);
      poll(h);
      assertThat(h.received("out")).hasSize(230);
      add("one more at that very time"); // not later than the others: the clock was not moved
      air.tick(1);
      poll(h);
      assertThat(h.received("out")).hasSize(231);
    }
  }

  @Test
  void aChangeThatBecomesVisibleLateIsStillSent() {
    add("a");
    air.tick(1000);
    try (NodeHarness h = Rounds.started(in(Map.of()))) {
      air.tick(1000);
      var late = add("late"); // made first, but Airtable shows it only after the next one
      late.hidden = true;
      air.tick(300);
      add("visible");
      poll(h);
      assertThat(names(h)).containsExactly("visible");
      late.hidden = false;
      poll(h);
      assertThat(names(h)).containsExactly("visible", "late");
      poll(h);
      assertThat(h.received("out")).hasSize(2);
    }
  }

  @Test
  void aBurstTheRestOfWhichIsAskedForAfterAnInterruptedPollIsNotRepeated() {
    for (int i = 0; i < 130; i++) {
      air.tick(10);
      add("r" + i);
    }
    // the poll is stopped part-way (its "more" token is lost with the restart): it reads again from the saved place
    try (NodeHarness h = Rounds.started(in(Map.of("start", "every record first")))) {
      h.restart();
      Rounds.quiet();
      poll(h);
      assertThat(names(h)).hasSize(130);
      assertThat(new HashSet<>(names(h))).hasSize(130);
    }
  }

  /** A saved place as 0.1.0 wrote it, put in the node's context before it starts. */
  @NodeType(id = "airtable-in-placed", name = "Airtable In", category = "airtable")
  public static class Placed extends Rig.TestIn {
    static volatile String place;

    @Override
    protected void started(TriggerHost<Config> host) throws Exception {
      if (place != null) {
        host.context(Context.Level.NODE).set(PollingTrigger.PLACE_KEY, FakeAirtable.JSON.readTree(place));
      }
      super.started(host);
    }
  }

  @Test
  void aPlaceSavedByAnEarlierVersionIsReadByThisOne() {
    air.at("2026-12-08T10:00:01.000Z");
    add("before the window"); // 10:00:01
    air.at("2026-12-08T10:00:07.000Z");
    var sent = add("already sent"); // 10:00:07
    air.at("2026-12-08T10:00:07.000Z");
    add("same time, not sent yet"); // 10:00:07 too
    air.at("2026-12-08T10:00:09.500Z");
    add("new");
    Placed.place =
        "{\"scope\":\"" + FakeAirtable.BASE + "/Tasks/Modified\",\"from\":\"2026-12-08T10:00:05.000Z\","
            + "\"seen\":[[\"" + sent.id + "\",\"2026-12-08T10:00:07.000Z\"]]}";
    try (NodeHarness h =
        Rounds.started(
            NodeHarness.of(Placed.class)
                .config(Map.of("account", "acct", "base", FakeAirtable.BASE, "table", "Tasks", "lastModifiedField", "Modified"))
                .service("acct", air.account()))) {
      assertThat(names(h)).containsExactly("same time, not sent yet", "new");
      assertThat(h.log()).noneMatch(l -> l.contains("reading from the start again"));
    } finally {
      Placed.place = null;
    }
  }

  @Test
  void aPlaceOfAnotherTableOrFieldIsNotUsed() {
    add("a");
    air.tick(1000);
    Placed.place = "{\"scope\":\"appELSE/Other/Modified\",\"from\":\"2026-12-08T09:00:00.000Z\",\"seen\":[]}";
    try (NodeHarness h =
        Rounds.started(
            NodeHarness.of(Placed.class)
                .config(Map.of("account", "acct", "base", FakeAirtable.BASE, "table", "Tasks", "lastModifiedField", "Modified"))
                .service("acct", air.account()))) {
      assertThat(h.received("out")).isEmpty(); // read as a first run: from now on
      assertThat(h.log()).anyMatch(l -> l.contains("changed: reading from the start again, as on a first run"));
      Object saved = h.context(Context.Level.NODE).get(PollingTrigger.PLACE_KEY).path("scope").asString();
      assertThat(saved).isEqualTo(FakeAirtable.BASE + "/Tasks/Modified");
    } finally {
      Placed.place = null;
    }
  }

  // ---------------------------------------------------------------- trouble, in words

  @Test
  void aLastModifiedFieldThatIsNotThereIsAnAlarmFromTheFirstPollAndHealsOnceItIsThere() {
    add("a");
    try (NodeHarness h = Rounds.started(in(Map.of("lastModifiedField", "Nope", "start", "every record first")))) {
      assertThat(h.awaitAlarm().text()).contains("needs a change by an operator").contains("422 (UNKNOWN_FIELD_NAME)");
      for (int i = 0; i < 12; i++) {
        poll(h);
      }
      assertThat(String.join("\n", h.log()))
          .contains("Airtable answered 422 (UNKNOWN_FIELD_NAME): a field named in the request is not in the table.")
          .contains("Unknown field name: \"Nope\"")
          .doesNotContain("before the trigger stops polling");
      air.field(tasks, "Nope", "lastModifiedTime");
      air.tick(1000);
      add("b");
      for (int i = 0; i < 8 && h.alarm() != null; i++) {
        Rounds.advance(h, Duration.ofMinutes(20));
      }
      assertThat(h.alarm()).isNull();
      assertThat(names(h)).contains("b");
    }
  }

  @Test
  void aForbiddenAnswerKeepsItTryingUntilItIsAllowedAgain() {
    add("a");
    air.tick(1000);
    try (NodeHarness h = Rounds.started(in(Map.of()))) {
      air.tick(1000);
      add("b");
      for (int i = 0; i < 7; i++) { // more than the five that end a refused sign-in
        air.failNext(FakeAirtable.Reply.error(403, "INVALID_PERMISSIONS_OR_MODEL_NOT_FOUND", "Invalid permissions"));
      }
      poll(h);
      assertThat(h.awaitAlarm().text()).contains("needs a change by an operator").contains("403");
      for (int i = 0; i < 20 && h.alarm() != null; i++) {
        Rounds.advance(h, Duration.ofMinutes(20));
      }
      assertThat(h.alarm()).isNull();
      assertThat(names(h)).containsExactly("b");
      assertThat(String.join("\n", h.log())).doesNotContain("before the trigger stops polling");
    }
  }

  @Test
  void aRefusedTokenIsTriedFiveTimesOverTheSpanAndNoMoreUntilItIsPutRight() {
    add("a");
    String wrong = "pat" + "WRONGWRONG000" + "." + "f".repeat(64);
    NodeHarness.Builder account = NodeHarness.of(Rig.TestIn.class).config(Map.of("account", "acct", "base", FakeAirtable.BASE, "table", "Tasks", "lastModifiedField", "Modified", "start", "every record first")).service("acct", new AirtableAccount(wrong, air.base()));
    try (NodeHarness h = Rounds.started(account)) {
      for (int i = 0; i < 16; i++) {
        poll(h);
      }
      assertThat(air.seen).hasSizeLessThan(PollingTrigger.GIVE_UP_AFTER); // the tries are spread
      for (int i = 0; i < 24; i++) {
        poll(h);
      }
      assertThat(air.seen).hasSize(PollingTrigger.GIVE_UP_AFTER);
      for (int i = 0; i < 30; i++) {
        poll(h);
      }
      assertThat(air.seen).hasSize(PollingTrigger.GIVE_UP_AFTER); // the same token is not sent again
      assertThat(h.alarm().text()).contains("refused the sign-in 5 times").contains("goes on by itself").contains("401");
      assertThat(h.alarm().text()).contains("Correct the personal access token in Settings");
      account.service("acct", new AirtableAccount(FakeAirtable.TOKEN, air.base())); // secrets are read live
      poll(h);
      assertThat(h.alarm()).isNull();
      assertThat(names(h)).containsExactly("a");
    }
  }

  @Test
  void aTokenPutRightBetweenTwoTriesIsUsedAtTheNextTick() {
    add("a");
    NodeHarness.Builder account = NodeHarness.of(Rig.TestIn.class).config(Map.of("account", "acct", "base", FakeAirtable.BASE, "table", "Tasks", "lastModifiedField", "Modified", "start", "every record first")).service("acct", new AirtableAccount("pat" + "WRONGWRONG000" + "." + "f".repeat(64), air.base()));
    try (NodeHarness h = Rounds.started(account)) {
      for (int i = 0; i < 4; i++) {
        poll(h);
      }
      assertThat(air.seen).hasSize(2);
      account.service("acct", new AirtableAccount(FakeAirtable.TOKEN, air.base()));
      poll(h);
      assertThat(h.alarm()).isNull();
      assertThat(names(h)).containsExactly("a");
    }
  }

  /**
   * The node's own errors that only a change of settings ends: unsorted, they would be taken for a
   * service that answers "not now", and the alarm would not say that somebody has to act.
   */
  @Test
  void whatCannotBeUsedAsItIsSetAsksForAnOperatorsChange() {
    var soft = new org.assertj.core.api.SoftAssertions();
    air.bases.put("appTWICE00000000001", "Twice");
    air.bases.put("appTWICE00000000002", "Twice");
    asksForAChange(soft, "has no personal access token", in(Map.of()).service("acct", new AirtableAccount("", air.base())));
    asksForAChange(soft, "Make a personal access token at airtable.com/create/tokens: the service 'acct' holds an old API key", in(Map.of()).service("acct", new AirtableAccount("keyOLDOLDOLD", air.base())));
    asksForAChange(soft, "Paste the token alone: the token of the service 'acct' has a space or a control character", in(Map.of()).service("acct", new AirtableAccount("pat two words", air.base())));
    asksForAChange(soft, "The API server of the Airtable account service", in(Map.of()).service("acct", new AirtableAccount(FakeAirtable.TOKEN, "ftp://example.org")));
    asksForAChange(soft, "Use the table's id (tbl..., in the base's API documentation): the table name 'a/b' has a / or a", in(Map.of("table", "a/b")));
    asksForAChange(soft, "Shorten the filter formula", in(Map.of("filterFormula", "x".repeat(40_000))));
    asksForAChange(soft, "the token sees no base named", in(Map.of("base", "No such base")));
    asksForAChange(soft, "More than one base is named", in(Map.of("base", "Twice")));
    soft.assertAll();
  }

  private static void asksForAChange(
      org.assertj.core.api.SoftAssertions soft, String said, NodeHarness.Builder node) {
    try (NodeHarness h = Rounds.started(node)) {
      soft.assertThat(h.awaitAlarm().text()).as(said).contains("needs a change by an operator").contains(said);
    }
  }

  @Test
  void anOutageRaisesTheAlarmAndTheNextPollThatWorksClearsIt() {
    add("a");
    air.tick(1000);
    try (NodeHarness h = Rounds.started(in(Map.of()))) {
      air.tick(1000);
      add("b");
      for (int i = 0; i < 5; i++) { // all the tries of one poll
        air.failNext(FakeAirtable.Reply.error(503, "SERVICE_UNAVAILABLE", "Service unavailable"));
      }
      poll(h);
      assertThat(h.awaitAlarm().text()).contains("Airtable");
      for (int i = 0; i < 8 && h.alarm() != null; i++) {
        Rounds.advance(h, Duration.ofMinutes(20));
      }
      assertThat(h.alarm()).isNull();
      assertThat(names(h)).containsExactly("b");
    }
  }

  @Test
  void aThrottleIsWaitedOutAndSaidAndNothingIsLost() {
    add("a");
    air.tick(1000);
    try (NodeHarness h = Rounds.started(in(Map.of()))) {
      air.tick(1000);
      add("b");
      air.failNext(FakeAirtable.Reply.rateLimit());
      poll(h);
      assertThat(Rig.WAITS).contains(Duration.ofSeconds(30)); // the kit's wait for a 429, as Airtable says
      assertThat(h.log()).anyMatch(l -> l.contains("429") && l.contains("waiting 30 s"));
      assertThat(names(h)).containsExactly("b");
    }
  }

  @Test
  void theTokenIsNeverInTheLogOrTheAlarm() {
    add("a");
    String wrong = "pat" + "WRONGWRONG000" + "." + "f".repeat(64);
    try (NodeHarness h =
        Rounds.started(
            NodeHarness.of(Rig.TestIn.class)
                .config(Map.of("account", "acct", "base", FakeAirtable.BASE, "table", "Tasks", "lastModifiedField", "Modified"))
                .service("acct", new AirtableAccount(wrong, air.base())))) {
      String alarm = h.awaitAlarm().text();
      assertThat(alarm).contains("401").doesNotContain(wrong).doesNotContain("ffffffffffff");
      assertThat(String.join("\n", h.log())).doesNotContain(wrong).doesNotContain("ffffffffffff");
    }
  }

  @Test
  void theDraftCheckRefusesWhatCannotWork() {
    var bad = com.modcron.node.Configs.build(AirtableIn.Config.class, Map.of("account", "a", "base", "b", "table", "t", "lastModifiedField", "", "pollSeconds", 1));
    assertThat(new AirtableIn().validate(bad, null)).extracting(com.modcron.node.Problem::field).containsExactlyInAnyOrder("pollSeconds", "lastModifiedField");
  }

  @Test
  void theMessagesCarryTheRecordsAsAirtableGaveThem() {
    air.field(tasks, "Hours", "number");
    air.tick(1000);
    try (NodeHarness h = Rounds.started(in(Map.of()))) {
      air.tick(1000);
      air.add(tasks, fields("{\"Name\":\"x\",\"Hours\":2.5}"));
      poll(h);
      Message m = h.received("out").get(0);
      assertThat(m.payload().path("fields").path("Hours").decimalValue()).isEqualByComparingTo("2.5");
      assertThat(m.payload().path("fields").has("Modified")).isTrue();
      List<String> keys = new ArrayList<>();
      m.payload().propertyNames().forEach(keys::add);
      assertThat(keys).containsExactly("id", "createdTime", "fields", "change", "modifiedTime", "base", "table");
    }
  }

  @Test
  void recordsChangedWhileAPollPagesOnAreNotSkipped() {
    List<String> ids = new ArrayList<>();
    for (int i = 0; i < 300; i++) {
      air.tick(100); // a page spans more than the 5 s window
      ids.add(add("r" + i).id);
    }
    int[] lists = {0};
    air.afterList =
        s -> {
          if (s.q("offset") == null && ++lists[0] <= 2) { // after each of the first polls' pages
            for (int k = 0; k < 15; k++) {
              air.tick(1);
              air.change(tasks, ids.get(10 + k + lists[0] * 20), fields("{\"Status\":\"moved " + lists[0] + "\"}"));
            }
          }
        };
    try (NodeHarness h = Rounds.started(in(Map.of("start", "every record first")))) {
      for (int i = 0; i < 4; i++) {
        poll(h);
      }
      // the last change of every record was sent
      var last = new java.util.HashMap<String, String>();
      for (Message m : h.received("out")) {
        last.put(m.payload().path("id").asString(), m.payload().path("modifiedTime").asString());
      }
      assertThat(last).hasSize(300);
      for (String id : ids) {
        assertThat(last.get(id)).as(id).isEqualTo(tasks.records.get(id).fields.path("Modified").asString());
      }
    }
  }
}
