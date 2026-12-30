// SPDX-License-Identifier: Apache-2.0
package com.modcron.nodes.airtable;

import static org.assertj.core.api.Assertions.assertThat;

import com.modcron.node.Message;
import com.modcron.testing.NodeHarness;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

/** The Airtable node on the stand-in Airtable. */
class AirtableTest {
  FakeAirtable air;
  FakeAirtable.Table tasks;

  /** The gates' clock: moved with the node's waits, which the harness lets go as it is told. */
  final java.util.concurrent.atomic.AtomicLong gateNow = new java.util.concurrent.atomic.AtomicLong();

  @BeforeEach
  void up() throws Exception {
    Gate.reset();
    Gate.clock = gateNow::get;
    air = FakeAirtable.start();
    air.enforceRate = false; // the tests of the rate limit turn it on
    tasks = air.table("Tasks", "Name", "singleLineText", "Status", "singleSelect", "Hours", "number");
    air.field(tasks, "Status", "singleSelect", "Open", "Done");
  }

  @AfterEach
  void down() {
    Gate.clock = System::nanoTime;
    air.close();
  }

  static ObjectNode fields(String json) {
    return (ObjectNode) FakeAirtable.JSON.readTree(json);
  }

  void fill(int n) {
    for (int i = 0; i < n; i++) {
      air.add(tasks, fields("{\"Name\":\"task " + i + "\",\"Status\":\"" + (i % 2 == 0 ? "Open" : "Done") + "\",\"Hours\":" + i + "}"));
    }
  }

  static Message ask(NodeHarness h, String payload) {
    h.send(payload);
    return h.next("out");
  }

  static JsonNode result(Message m) {
    return m.payload().path("airtable");
  }

  // ---------------------------------------------------------------- list

  @Test
  void aListFollowsAirtablesPagesUpToTheLimit() {
    fill(250);
    try (NodeHarness h = Rig.node(air, Map.of("table", "Tasks", "maxRecords", 230)).start()) {
      JsonNode r = result(ask(h, "{}"));
      assertThat(r.path("count").asInt()).isEqualTo(230);
      assertThat(r.path("records")).hasSize(230);
      assertThat(r.path("truncated").asBoolean()).isTrue();
      assertThat(r.path("records").get(0).path("fields").path("Name").asString()).isEqualTo("task 0");
      assertThat(r.path("records").get(229).path("fields").path("Name").asString()).isEqualTo("task 229");
      List<FakeAirtable.Seen> gets = lists();
      assertThat(gets).hasSize(3);
      assertThat(gets.get(0).q("offset")).isNull();
      assertThat(gets.get(1).q("offset")).isEqualTo("itr100");
      assertThat(gets.get(2).q("offset")).isEqualTo("itr200");
    }
  }

  List<FakeAirtable.Seen> lists() {
    return air.requests("GET").stream().filter(s -> s.path().equals("/v0/" + FakeAirtable.BASE + "/Tasks")).toList();
  }

  @Test
  void aWholeTableIsNotSaidToBeCut() {
    fill(150);
    try (NodeHarness h = Rig.node(air, Map.of("table", "Tasks", "maxRecords", 1000)).start()) {
      JsonNode r = result(ask(h, "{}"));
      assertThat(r.path("count").asInt()).isEqualTo(150);
      assertThat(r.path("truncated").asBoolean()).isFalse();
      assertThat(lists()).hasSize(2);
    }
  }

  @Test
  void theDefaultIs100RecordsAndSaysThereAreMore() {
    fill(150);
    try (NodeHarness h = Rig.node(air, Map.of("table", "Tasks")).start()) {
      JsonNode r = result(ask(h, "{}"));
      assertThat(r.path("count").asInt()).isEqualTo(100);
      assertThat(r.path("truncated").asBoolean()).isTrue();
    }
  }

  @Test
  void aListAsksForAViewAFormulaFieldsAndASort() {
    fill(10);
    Map<String, Object> c =
        Map.of(
            "table", "{{payload.t}}",
            "view", "Grid view",
            "filterFormula", "{Status} = '{{payload.status}}'",
            "fields", List.of("Name", "Hours"),
            "sort",
                List.of(
                    Map.of("field", "Hours", "direction", "descending"),
                    Map.of("field", "Name", "direction", "ascending")));
    try (NodeHarness h = Rig.node(air, c).start()) {
      JsonNode r = result(ask(h, "{\"t\":\"Tasks\",\"status\":\"Open\"}"));
      assertThat(r.path("count").asInt()).isEqualTo(5);
      assertThat(r.path("records").get(0).path("fields").path("Hours").asInt()).isEqualTo(8);
      assertThat(r.path("records").get(0).path("fields").has("Status")).isFalse(); // not asked for
      FakeAirtable.Seen s = lists().getFirst();
      assertThat(s.q("view")).isEqualTo("Grid view");
      assertThat(s.q("filterByFormula")).isEqualTo("{Status} = 'Open'");
      assertThat(s.all("fields[]")).containsExactly("Name", "Hours");
      assertThat(s.q("sort[0][field]")).isEqualTo("Hours");
      assertThat(s.q("sort[0][direction]")).isEqualTo("desc");
      assertThat(s.q("sort[1][direction]")).isEqualTo("asc");
    }
  }

  @Test
  void aViewOrAFormulaAirtableRefusesIsSaidInWords() {
    fill(2);
    try (NodeHarness h = Rig.node(air, Map.of("table", "Tasks", "view", "No such view")).start()) {
      h.send("{}");
      assertThat(h.nextError().error().what())
          .startsWith("Airtable answered 422 (VIEW_NAME_NOT_FOUND): the table has no view with that name or id.")
          .contains("View \"No such view\" not found");
    }
    try (NodeHarness h = Rig.node(air, Map.of("table", "Tasks", "filterFormula", "{Nope} = 1")).start()) {
      h.send("{}");
      assertThat(h.nextError().error().what())
          .contains("Airtable answered 422 (INVALID_FILTER_BY_FORMULA): the filter formula was refused")
          .contains("Unknown field names: nope");
    }
  }

  @Test
  void aListOverWhatTheNodeHoldsIsRefusedInWordsNotCut() {
    String fat = "x".repeat(60_000);
    for (int i = 0; i < 90; i++) {
      air.add(tasks, fields("{\"Name\":\"" + fat + "\"}"));
    }
    try (NodeHarness h = Rig.node(air, Map.of("table", "Tasks", "maxRecords", 1000)).start()) {
      h.send("{}");
      assertThat(h.nextError().error().what())
          .startsWith("The list is over 4 MB after ")
          .contains("ask for fewer records (Most records), fewer fields (Fields)");
    }
  }

  // ---------------------------------------------------------------- get

  @Test
  void aRecordIsGotByItsId() {
    var r = air.add(tasks, fields("{\"Name\":\"write\",\"Hours\":3}"));
    try (NodeHarness h = Rig.node(air, Map.of("operation", "get record", "table", "Tasks")).start()) {
      JsonNode got = result(ask(h, "{\"id\":\"" + r.id + "\"}"));
      assertThat(got.path("id").asString()).isEqualTo(r.id);
      assertThat(got.path("fields").path("Hours").asInt()).isEqualTo(3);
      assertThat(got.path("createdTime").asString()).isEqualTo("2026-12-08T10:00:00.000Z");
    }
    try (NodeHarness h =
        Rig.node(air, Map.of("operation", "get record", "table", "Tasks", "fields", List.of("Name"))).start()) {
      JsonNode got = result(ask(h, "{\"id\":\"" + r.id + "\"}"));
      assertThat(got.path("fields").propertyNames()).containsExactly("Name");
    }
  }

  @Test
  void aRecordThatIsNotThereIsSaidInWords() {
    try (NodeHarness h = Rig.node(air, Map.of("operation", "get record", "table", "Tasks")).start()) {
      h.send("{\"id\":\"recNOSUCHRECORD01\"}");
      assertThat(h.nextError().error().what())
          .startsWith("Airtable answered 404 (NOT_FOUND): there is nothing at that address");
      h.send("{\"id\":\"not an id\"}");
      assertThat(h.nextError().error().what())
          .isEqualTo("'not an id' is not a record id (an Airtable record id is rec followed by letters and digits)");
    }
  }

  // ---------------------------------------------------------------- create

  @Test
  void manyRecordsAreCreatedTenToARequest() {
    ArrayNode many = FakeAirtable.F.arrayNode();
    for (int i = 0; i < 25; i++) {
      many.add(fields("{\"Name\":\"n" + i + "\",\"Hours\":" + i + "}"));
    }
    try (NodeHarness h = Rig.node(air, Map.of("operation", "create records", "table", "Tasks", "data", "payload.rows")).start()) {
      ObjectNode p = FakeAirtable.F.objectNode();
      p.set("rows", many);
      h.send(p.toString());
      JsonNode r = result(h.next("out"));
      assertThat(r.path("count").asInt()).isEqualTo(25);
      assertThat(r.path("records").get(24).path("fields").path("Name").asString()).isEqualTo("n24");
      List<FakeAirtable.Seen> posts = air.requests("POST");
      assertThat(posts).extracting(s -> s.json().path("records").size()).containsExactly(10, 10, 5);
      assertThat(tasks.records).hasSize(25);
    }
  }

  @Test
  void oneRecordIsCreatedFromPayloadFieldsByDefault() {
    try (NodeHarness h = Rig.node(air, Map.of("operation", "create records", "table", "Tasks")).start()) {
      JsonNode r = result(ask(h, "{\"fields\":{\"Name\":\"solo\",\"Status\":\"Open\"}}"));
      assertThat(r.path("count").asInt()).isEqualTo(1);
      assertThat(r.path("records").get(0).path("id").asString()).startsWith("rec");
      assertThat(air.requests("POST").getFirst().json().path("typecast").isMissingNode()).isTrue();
    }
  }

  @Test
  void aBatchThatFailsSaysWhatWasMadeAndWhatWasNot() {
    ArrayNode many = FakeAirtable.F.arrayNode();
    for (int i = 0; i < 25; i++) {
      many.add(fields(i == 13 ? "{\"Name\":\"bad\",\"Colour\":\"red\"}" : "{\"Name\":\"n" + i + "\"}"));
    }
    try (NodeHarness h = Rig.node(air, Map.of("operation", "create records", "table", "Tasks", "data", "payload.rows")).start()) {
      ObjectNode p = FakeAirtable.F.objectNode();
      p.set("rows", many);
      h.send(p.toString());
      String what = h.nextError().error().what();
      assertThat(what)
          .startsWith("10 of 25 records were created; the request for records 11 to 20 failed: Airtable answered 422"
              + " (UNKNOWN_FIELD_NAME): a field named in the request is not in the table.")
          .contains("Unknown field name: \"Colour\"")
          .contains("so none of records 11 to 20 was created.")
          .endsWith("Records 21 to 25 were not tried.");
      assertThat(tasks.records).hasSize(10); // the first request was made, the second refused as a whole
    }
  }

  @Test
  void aChoiceThatIsNotAnOptionIsRefusedUnlessValuesAreConverted() {
    try (NodeHarness h = Rig.node(air, Map.of("operation", "create records", "table", "Tasks")).start()) {
      h.send("{\"fields\":{\"Name\":\"x\",\"Status\":\"Blocked\"}}");
      assertThat(h.nextError().error().what())
          .contains("INVALID_MULTIPLE_CHOICE_OPTIONS")
          .contains("Convert values (typecast)");
    }
    try (NodeHarness h = Rig.node(air, Map.of("operation", "create records", "table", "Tasks", "typecast", true)).start()) {
      JsonNode r = result(ask(h, "{\"fields\":{\"Name\":\"x\",\"Status\":\"Blocked\",\"Hours\":\"12.5\"}}"));
      assertThat(r.path("records").get(0).path("fields").path("Status").asString()).isEqualTo("Blocked");
      assertThat(r.path("records").get(0).path("fields").path("Hours").decimalValue()).isEqualByComparingTo("12.5");
      assertThat(air.requests("POST").getLast().json().path("typecast").asBoolean()).isTrue();
    }
  }

  @Test
  void whatIsNotToBeCreatedFromIsSaidInWords() {
    try (NodeHarness h = Rig.node(air, Map.of("operation", "create records", "table", "Tasks")).start()) {
      h.send("{}");
      assertThat(h.nextError().error().what()).isEqualTo("There is nothing at payload.fields in the Modcron message");
      h.send("{\"fields\":[1,2]}");
      assertThat(h.nextError().error().what()).isEqualTo("Item 0 of payload.fields must be an object of fields, not a number");
      h.send("{\"fields\":[]}");
      assertThat(h.nextError().error().what()).isEqualTo("payload.fields is an empty list: there is no record to create");
      assertThat(air.requests("POST")).isEmpty();
    }
  }

  // ---------------------------------------------------------------- update

  @Test
  void anUpdateChangesOnlyTheFieldsGiven() {
    var r = air.add(tasks, fields("{\"Name\":\"write\",\"Status\":\"Open\",\"Hours\":3}"));
    try (NodeHarness h = Rig.node(air, Map.of("operation", "update records", "table", "Tasks")).start()) {
      JsonNode got = result(ask(h, "{\"id\":\"" + r.id + "\",\"fields\":{\"Status\":\"Done\"}}"));
      assertThat(got.path("records").get(0).path("fields").path("Status").asString()).isEqualTo("Done");
      assertThat(got.path("records").get(0).path("fields").path("Name").asString()).isEqualTo("write");
      assertThat(r.fields.path("Hours").asInt()).isEqualTo(3);
      assertThat(air.requests("PATCH")).hasSize(1);
      assertThat(air.requests("POST")).isEmpty();
    }
  }

  @Test
  void aFieldGivenEmptyIsClearedAndTwelveRecordsAreTwoRequests() {
    List<String> ids = new ArrayList<>();
    for (int i = 0; i < 12; i++) {
      ids.add(air.add(tasks, fields("{\"Name\":\"t" + i + "\",\"Hours\":" + i + "}")).id);
    }
    ArrayNode batch = FakeAirtable.F.arrayNode();
    ids.forEach(id -> batch.addObject().put("id", id).putObject("fields").put("Name", "").put("Hours", 100));
    try (NodeHarness h = Rig.node(air, Map.of("operation", "update records", "table", "Tasks", "data", "payload.rows")).start()) {
      ObjectNode p = FakeAirtable.F.objectNode();
      p.set("rows", batch);
      h.send(p.toString());
      assertThat(result(h.next("out")).path("count").asInt()).isEqualTo(12);
      assertThat(air.requests("PATCH")).extracting(s -> s.json().path("records").size()).containsExactly(10, 2);
      assertThat(tasks.records.get(ids.get(0)).fields.has("Name")).isFalse(); // an empty value clears it
      assertThat(tasks.records.get(ids.get(0)).fields.path("Hours").asInt()).isEqualTo(100);
    }
  }

  @Test
  void anUpdateWithNothingToChangeIsRefusedInWords() {
    var r = air.add(tasks, fields("{\"Name\":\"write\"}"));
    try (NodeHarness h = Rig.node(air, Map.of("operation", "update records", "table", "Tasks")).start()) {
      h.send("{\"id\":\"" + r.id + "\",\"fields\":{}}");
      assertThat(h.nextError().error().what()).isEqualTo("There are no fields to change in payload.fields");
      assertThat(air.requests("PATCH")).isEmpty();
    }
  }

  @Test
  void aRecordThatIsGoneIsSaidInWordsAndNothingOfTheBatchIsChanged() {
    var r = air.add(tasks, fields("{\"Name\":\"write\"}"));
    ArrayNode batch = FakeAirtable.F.arrayNode();
    batch.addObject().put("id", r.id).putObject("fields").put("Name", "changed");
    batch.addObject().put("id", "recGONEGONEGONE1").putObject("fields").put("Name", "x");
    try (NodeHarness h = Rig.node(air, Map.of("operation", "update records", "table", "Tasks", "data", "payload.rows")).start()) {
      ObjectNode p = FakeAirtable.F.objectNode();
      p.set("rows", batch);
      h.send(p.toString());
      assertThat(h.nextError().error().what())
          .startsWith("Airtable answered 422 (ROW_DOES_NOT_EXIST): there is no record with that id");
      assertThat(r.fields.path("Name").asString()).isEqualTo("write");
    }
  }

  // ---------------------------------------------------------------- delete

  @Test
  void recordsAreDeletedOneOrManyTenToARequest() {
    List<String> ids = new ArrayList<>();
    for (int i = 0; i < 13; i++) {
      ids.add(air.add(tasks, fields("{\"Name\":\"t" + i + "\"}")).id);
    }
    try (NodeHarness h = Rig.node(air, Map.of("operation", "delete records", "table", "Tasks")).start()) {
      JsonNode r = result(ask(h, "{\"id\":\"" + ids.get(0) + "\"}"));
      assertThat(r.path("records").get(0).path("deleted").asBoolean()).isTrue();
      assertThat(tasks.records).hasSize(12);
    }
    try (NodeHarness h = Rig.node(air, Map.of("operation", "delete records", "table", "Tasks", "data", "payload.ids")).start()) {
      ObjectNode p = FakeAirtable.F.objectNode();
      ArrayNode a = p.putArray("ids");
      ids.subList(1, 13).forEach(a::add);
      h.send(p.toString());
      assertThat(result(h.next("out")).path("count").asInt()).isEqualTo(12);
      assertThat(tasks.records).isEmpty();
      List<FakeAirtable.Seen> dels = air.requests("DELETE");
      assertThat(dels).hasSize(3);
      assertThat(dels.get(1).all("records[]")).hasSize(10);
      assertThat(dels.get(2).all("records[]")).hasSize(2);
    }
  }

  // ---------------------------------------------------------------- field types

  @Test
  void everyKindOfFieldComesBackAsItWentIn() {
    FakeAirtable.Table t =
        air.table(
            "Everything",
            "Text", "singleLineText",
            "Notes", "multilineText",
            "Count", "number",
            "Price", "currency",
            "Share", "percent",
            "Stars", "rating",
            "Done", "checkbox",
            "Kind", "singleSelect",
            "Tags", "multipleSelects",
            "Due", "date",
            "At", "dateTime",
            "Link", "url",
            "Mail", "email",
            "Owner", "singleCollaborator",
            "Related", "multipleRecordLinks",
            "Files", "multipleAttachments",
            "Length", "duration");
    air.field(t, "Kind", "singleSelect", "A", "B");
    air.field(t, "Tags", "multipleSelects", "x", "y", "z");
    air.field(t, "Modified", "lastModifiedTime");
    String in =
        "{\"Text\":\"héllo wörld ✓ \\\"quoted\\\"\",\"Notes\":\"line one\\nline two\",\"Count\":1234567.891,"
            + "\"Price\":12.50,\"Share\":0.255,\"Stars\":4,\"Done\":true,\"Kind\":\"B\",\"Tags\":[\"x\",\"z\"],"
            + "\"Due\":\"2026-12-24\",\"At\":\"2026-12-08T10:15:30.000Z\",\"Link\":\"https://example.com/a?b=c\","
            + "\"Mail\":\"ada@example.com\",\"Owner\":{\"id\":\"usrTESTUSER000001\",\"email\":\"ada@example.com\",\"name\":\"Ada\"},"
            + "\"Related\":[\"recAAAAAAAAAAAAA1\",\"recAAAAAAAAAAAAA2\"],"
            + "\"Files\":[{\"url\":\"https://example.com/f.pdf\",\"filename\":\"f.pdf\"}],\"Length\":3600}";
    try (NodeHarness c = Rig.node(air, Map.of("operation", "create records", "table", "Everything")).start();
        NodeHarness g = Rig.node(air, Map.of("operation", "get record", "table", "Everything")).start();
        NodeHarness u = Rig.node(air, Map.of("operation", "update records", "table", "Everything")).start()) {
      JsonNode made = result(ask(c, "{\"fields\":" + in + "}")).path("records").get(0);
      String id = made.path("id").asString();
      JsonNode got = result(ask(g, "{\"id\":\"" + id + "\"}"));
      JsonNode back = got.path("fields");
      // every value comes back as it went in (Airtable adds the last modified time and the attachment's id)
      ObjectNode sent = (ObjectNode) FakeAirtable.JSON.readTree(in);
      for (var e : sent.properties()) {
        if (e.getKey().equals("Files")) {
          assertThat(back.path("Files").get(0).path("url").asString()).isEqualTo("https://example.com/f.pdf");
          assertThat(back.path("Files").get(0).path("filename").asString()).isEqualTo("f.pdf");
          assertThat(back.path("Files").get(0).has("id")).isTrue();
        } else {
          assertThat(back.path(e.getKey())).as(e.getKey()).isEqualTo(e.getValue());
        }
      }
      assertThat(back.path("Count").decimalValue()).isEqualByComparingTo("1234567.891");
      assertThat(back.has("Modified")).isTrue();
      // and what came back, written back as it is (minus the computed field), is accepted and changes nothing
      ObjectNode again = (ObjectNode) back.deepCopy();
      again.remove("Modified");
      ObjectNode msg = FakeAirtable.F.objectNode().put("id", id);
      msg.set("fields", again);
      JsonNode after = result(ask(u, msg.toString())).path("records").get(0).path("fields");
      again.properties().forEach(e -> assertThat(after.path(e.getKey())).as(e.getKey()).isEqualTo(e.getValue()));
      // an empty value is not kept by Airtable: it is left out, not given back as ""
      JsonNode cleared = result(ask(u, "{\"id\":\"" + id + "\",\"fields\":{\"Text\":\"\",\"Done\":false,\"Tags\":[]}}"))
          .path("records").get(0).path("fields");
      assertThat(cleared.has("Text")).isFalse();
      assertThat(cleared.has("Done")).isFalse();
      assertThat(cleared.has("Tags")).isFalse();
      assertThat(cleared.path("Count").decimalValue()).isEqualByComparingTo("1234567.891");
    }
  }

  @Test
  void aValueOfTheWrongTypeOrForAComputedFieldIsSaidInWords() {
    air.field(tasks, "Modified", "lastModifiedTime");
    try (NodeHarness h = Rig.node(air, Map.of("operation", "create records", "table", "Tasks")).start()) {
      h.send("{\"fields\":{\"Hours\":\"lots\"}}");
      assertThat(h.nextError().error().what())
          .contains("INVALID_VALUE_FOR_COLUMN")
          .contains("does not suit its field's type")
          .contains("Field \"Hours\" cannot accept the provided value");
      h.send("{\"fields\":{\"Modified\":\"2026-01-01T00:00:00.000Z\"}}");
      assertThat(h.nextError().error().what()).contains("because the field is computed");
    }
  }

  // ---------------------------------------------------------------- the account

  @Test
  void aTokenAirtableRefusesRaisesTheAlarmAndIsNeverInAnError() {
    air.close();
    try {
      air = FakeAirtable.start();
      air.table("Tasks", "Name", "singleLineText");
    } catch (Exception e) {
      throw new AssertionError(e);
    }
    String wrong = "pat" + "WRONGWRONG000" + "." + "f".repeat(64);
    try (NodeHarness h =
        NodeHarness.of(Airtable.class)
            .config(Map.of("account", "acct", "base", FakeAirtable.BASE, "table", "Tasks"))
            .service("acct", new AirtableAccount(wrong, air.base()))
            .start()) {
      assertThat(h.awaitAlarm()).isNotNull();
      h.send("{}");
      String what = h.nextError().error().what();
      assertThat(what)
          .startsWith("Airtable answered 401 (AUTHENTICATION_REQUIRED): the personal access token was not accepted");
      assertThat(what).doesNotContain(wrong).doesNotContain("ffffffffffff");
      assertThat(String.join("\n", h.log())).doesNotContain(wrong).doesNotContain("ffffffffffff");
      assertThat(h.alarm().text()).doesNotContain(wrong).doesNotContain("ffffffffffff");
    }
  }

  @Test
  void anOldApiKeyOrAMissingServiceIsSaidInWords() {
    try (NodeHarness h =
        NodeHarness.of(Airtable.class)
            .config(Map.of("account", "acct", "base", FakeAirtable.BASE, "table", "Tasks"))
            .service("acct", new AirtableAccount("keyOLDOLDOLD12345", air.base()))
            .start()) {
      h.send("{}");
      assertThat(h.nextError().error().what()).contains("holds an old API key (key...), which Airtable no longer accepts");
    }
  }

  @Test
  void aBaseByNameIsLookedUpOnceAndAWrongNameListsWhatTheTokenSees() {
    air.bases.put("appTESTBASE00003", "Second");
    air.bases.put("appTESTBASE00004", "Third");
    fill(2);
    try (NodeHarness h = Rig.node(air, Map.of("base", "Second", "table", "Tasks")).start()) {
      assertThat(result(ask(h, "{}")).path("count").asInt()).isEqualTo(2);
      // the name was looked up in Airtable's list of bases (two a page), and the id used
      assertThat(air.seen.stream().filter(s -> s.path().equals("/v0/meta/bases")).count()).isEqualTo(2);
      assertThat(air.requests("GET").stream().anyMatch(s -> s.path().equals("/v0/appTESTBASE00003/Tasks"))).isTrue();
      assertThat(result(ask(h, "{}")).path("count").asInt()).isEqualTo(2);
      assertThat(air.seen.stream().filter(s -> s.path().equals("/v0/meta/bases")).count()).isEqualTo(2); // once
    }
    try (NodeHarness h = Rig.node(air, Map.of("base", "Nonesuch", "table", "Tasks")).start()) {
      h.send("{}");
      assertThat(h.nextError().error().what())
          .startsWith("Check the base's name, or give its id (app...): the token sees no base named 'Nonesuch' (it sees 3 bases: 'Test base', 'Second', 'Third').");
    }
    try (NodeHarness h = Rig.node(air, Map.of("base", FakeAirtable.BASE_NAME, "table", "Tasks")).start()) {
      assertThat(result(ask(h, "{}")).path("count").asInt()).isEqualTo(2);
    }
  }

  // ---------------------------------------------------------------- trouble

  @Test
  void aThrottleIsWaitedOutThirtySecondsAndTriedAgain() throws Exception {
    fill(3);
    air.failNext(FakeAirtable.Reply.rateLimit());
    try (NodeHarness h = Rig.node(air, Map.of("table", "Tasks")).start()) {
      h.send("{}");
      Rounds.until(() -> h.log().stream().anyMatch(l -> l.contains("429") && l.contains("waiting 30 s")));
      assertThat(lists()).hasSize(1); // it is waiting
      gateNow.addAndGet(Duration.ofSeconds(31).toNanos());
      h.advance(Duration.ofSeconds(30));
      assertThat(result(h.next("out")).path("count").asInt()).isEqualTo(3);
      assertThat(lists()).hasSize(2);
    }
  }

  @Test
  void aCallTriedAgainTakesTheBasesTurnForEachTry() throws Exception {
    fill(3);
    air.failNext(FakeAirtable.Reply.rateLimit());
    try (NodeHarness h = Rig.node(air, Map.of("table", "Tasks")).start()) {
      h.send("{}");
      Rounds.until(() -> h.log().stream().anyMatch(l -> l.contains("429") && l.contains("waiting 30 s")));
      assertThat(Gate.of(FakeAirtable.BASE).passes()).isEqualTo(1); // the first try took its turn
      gateNow.addAndGet(Duration.ofSeconds(31).toNanos());
      h.advance(Duration.ofSeconds(30));
      assertThat(result(h.next("out")).path("count").asInt()).isEqualTo(3);
      // a 429 then a 200: two tries, two turns (the second try used to go past the gate)
      assertThat(lists()).hasSize(2);
      assertThat(Gate.of(FakeAirtable.BASE).passes()).isEqualTo(2);
    }
  }

  @Test
  void aCreateWhoseAnswerCannotBeReadSaysItMayHaveBeenCarriedOutAndIsNotSentAgain() {
    air.failNext(new FakeAirtable.Reply(200, "<html>not what was asked</html>", false, Map.of()));
    int before = air.requests("POST").size();
    try (NodeHarness h = Rig.node(air, Map.of("operation", "create records", "table", "Tasks")).start()) {
      h.send("{\"fields\":{\"Name\":\"once\"}}");
      String what = h.nextError().error().what();
      assertThat(what).contains("may have been carried out").contains("check before sending it again");
      assertThat(air.requests("POST").size() - before).isEqualTo(1);
    }
  }

  @Test
  void aCreateIsNeverSentAgainOnceItMayHaveReachedAirtable() {
    for (FakeAirtable.Reply lost :
        List.of(FakeAirtable.Reply.dropped(), FakeAirtable.Reply.error(502, "BAD_GATEWAY", "Bad gateway"))) {
      air.failNext(lost);
      int before = air.requests("POST").size();
      try (NodeHarness h = Rig.node(air, Map.of("operation", "create records", "table", "Tasks")).start()) {
        h.send("{\"fields\":{\"Name\":\"only once\"}}");
        String what = h.nextError().error().what();
        assertThat(what).contains("may or may not have been carried out");
        assertThat(air.requests("POST").size() - before).as(what).isEqualTo(1);
        assertThat(tasks.records).isEmpty();
      }
    }
  }

  @Test
  void aBatchLostOnTheWayNeitherRepeatedNorCalledFailed() {
    ArrayNode many = FakeAirtable.F.arrayNode();
    for (int i = 0; i < 15; i++) {
      many.add(fields("{\"Name\":\"n" + i + "\"}"));
    }
    // 15 records: the first request is made, the second one's connection is lost
    try (NodeHarness h = Rig.node(air, Map.of("operation", "create records", "table", "Tasks", "data", "payload.rows")).start()) {
      ObjectNode p = FakeAirtable.F.objectNode();
      p.set("rows", many);
      // let the first request through, then drop
      air.failNext(
          FakeAirtable.Reply.json(
              200,
              FakeAirtable.F.objectNode().<ObjectNode>set("records", tenRecords())),
          FakeAirtable.Reply.dropped());
      h.send(p.toString());
      String what = h.nextError().error().what();
      assertThat(what)
          .startsWith("10 of 15 records were created; the request for records 11 to 15 failed:")
          .contains("may or may not have been carried out")
          .contains("Records 11 to 15 may or may not have been created")
          .doesNotContain("were not tried");
      assertThat(air.requests("POST")).hasSize(2); // never sent again
    }
  }

  static ArrayNode tenRecords() {
    ArrayNode a = FakeAirtable.F.arrayNode();
    for (int i = 0; i < 10; i++) {
      a.addObject().put("id", "recSTAND" + String.format("%08d", i)).put("createdTime", "2026-12-08T10:00:00.000Z").putObject("fields");
    }
    return a;
  }

  @Test
  void aDeleteWhoseAnswerIsLostIsNotSentAgainAndSaysItMayHaveBeenCarriedOut() {
    String id = air.add(tasks, fields("{\"Name\":\"x\"}")).id;
    air.failNext(FakeAirtable.Reply.dropped());
    int before = air.requests("DELETE").size();
    try (NodeHarness h = Rig.node(air, Map.of("operation", "delete records", "table", "Tasks")).start()) {
      h.send("{\"id\":\"" + id + "\"}");
      assertThat(h.nextError().error().what()).contains("may or may not have been carried out");
      assertThat(air.requests("DELETE").size() - before).isEqualTo(1);
    }
  }

  @Test
  void aCreateWhoseAnswerIsTooLargeToReadSaysItMayHaveBeenCarriedOutAndIsNotSentAgain() throws Exception {
    // an answer that says it is 3 GB long: more than a client reads, so it cannot be read, after the request was sent
    java.util.concurrent.atomic.AtomicInteger posts = new java.util.concurrent.atomic.AtomicInteger();
    com.sun.net.httpserver.HttpServer server =
        com.sun.net.httpserver.HttpServer.create(new java.net.InetSocketAddress(java.net.InetAddress.getLoopbackAddress(), 0), 0);
    server.createContext("/", x -> {
      if (x.getRequestMethod().equals("POST")) {
        posts.incrementAndGet();
      }
      x.getRequestBody().readAllBytes();
      x.getResponseHeaders().add("Content-Type", "application/json");
      x.sendResponseHeaders(200, 3_000_000_000L);
      try {
        x.getResponseBody().write('{');
        x.getResponseBody().flush();
        Thread.sleep(50);
      } catch (Exception e) {
        // the client gave up
      }
      x.close();
    });
    server.start();
    try {
      var account = new AirtableAccount(FakeAirtable.TOKEN, "http://127.0.0.1:" + server.getAddress().getPort());
      try (NodeHarness h =
          NodeHarness.of(Airtable.class)
              .config(Map.of("account", "acct", "base", FakeAirtable.BASE, "operation", "create records", "table", "Tasks"))
              .service("acct", account)
              .start()) {
        h.send("{\"fields\":{\"Name\":\"once\"}}");
        assertThat(h.nextError().error().what()).contains("may have been carried out").contains("check before sending it again");
        assertThat(posts.get()).isEqualTo(1);
      }
    } finally {
      server.stop(0);
    }
  }

  @Test
  void aReadWhoseConnectionIsLostIsAskedAgain() {
    fill(2);
    air.failNext(FakeAirtable.Reply.dropped());
    try (NodeHarness h = Rig.node(air, Map.of("table", "Tasks")).start()) {
      assertThat(result(ask(h, "{}")).path("count").asInt()).isEqualTo(2);
      assertThat(lists()).hasSize(2);
    }
  }

  @Test
  void anOutageIsSaidInWords() {
    air.failNext(
        FakeAirtable.Reply.error(503, "SERVICE_UNAVAILABLE", "Service unavailable"),
        FakeAirtable.Reply.error(503, "SERVICE_UNAVAILABLE", "Service unavailable"),
        FakeAirtable.Reply.error(503, "SERVICE_UNAVAILABLE", "Service unavailable"),
        FakeAirtable.Reply.error(503, "SERVICE_UNAVAILABLE", "Service unavailable"),
        FakeAirtable.Reply.error(503, "SERVICE_UNAVAILABLE", "Service unavailable"));
    try (NodeHarness h = Rig.node(air, Map.of("operation", "get record", "table", "Tasks")).start()) {
      h.send("{\"id\":\"recANYTHING000001\"}");
      for (int i = 0; i < 40 && h.received("error").isEmpty(); i++) {
        Rounds.sleep(50);
        h.advance(Duration.ofSeconds(10)); // each wait of the kit's tries is let go as it begins
      }
      assertThat(air.requests("GET").stream().filter(s -> s.path().endsWith("/Tasks/recANYTHING000001")).count()).isEqualTo(5);
      assertThat(h.nextError().error().what())
          .contains("Airtable answered 503 (SERVICE_UNAVAILABLE): Airtable is having trouble; this is not a problem with the request.");
    }
  }

  @Test
  void theRateLimitIsKeptToFiveRequestsASecondToABase() {
    air.enforceRate = true;
    fill(3);
    try (NodeHarness h = Rig.node(air, Map.of("table", "Tasks")).start()) {
      for (int i = 0; i < 12; i++) {
        h.send("{}");
      }
      for (int i = 0; i < 12; i++) {
        assertThat(result(h.next("out", Duration.ofSeconds(20))).path("count").asInt()).isEqualTo(3);
      }
      assertThat(lists()).hasSize(12);
      assertThat(air.mostInASecond()).isLessThanOrEqualTo(5);
      assertThat(air.seen.stream().anyMatch(s -> false)).isFalse();
    }
  }

  @Test
  void aRateLimitAnotherProgramUsedUpHoldsEveryNodeOfTheBaseForThirtySeconds() throws Exception {
    fill(1);
    air.failNext(FakeAirtable.Reply.rateLimit());
    try (NodeHarness a = Rig.node(air, Map.of("table", "Tasks")).start();
        NodeHarness b = Rig.node(air, Map.of("table", "Tasks")).start()) {
      a.send("{}");
      Rounds.until(() -> a.log().stream().anyMatch(l -> l.contains("waiting 30 s")));
      int asked = lists().size();
      b.send("{}"); // the base is on hold: b does not walk into the limit too
      Thread.sleep(500);
      assertThat(lists()).hasSize(asked);
      gateNow.addAndGet(Duration.ofSeconds(31).toNanos());
      a.advance(Duration.ofSeconds(30));
      b.advance(Duration.ofSeconds(30));
      assertThat(result(a.next("out")).path("count").asInt()).isEqualTo(1);
      assertThat(result(b.next("out")).path("count").asInt()).isEqualTo(1);
    }
  }

  // ---------------------------------------------------------------- simulate

  @Test
  void simulatedNothingIsChangedAndAReadIsMade() {
    var r = air.add(tasks, fields("{\"Name\":\"keep\"}"));
    try (NodeHarness h = Rig.node(air, Map.of("operation", "delete records", "table", "Tasks")).simulating(true).start()) {
      JsonNode p = result(ask(h, "{\"id\":\"" + r.id + "\"}"));
      assertThat(p.path("simulated").asBoolean()).isTrue();
      assertThat(p.path("records").asInt()).isEqualTo(1);
      assertThat(air.requests("DELETE")).isEmpty();
      assertThat(tasks.records).hasSize(1);
    }
    try (NodeHarness h = Rig.node(air, Map.of("operation", "create records", "table", "Tasks", "typecast", true)).simulating(true).start()) {
      JsonNode p = result(ask(h, "{\"fields\":{\"Name\":\"x\"}}"));
      assertThat(p.path("simulated").asBoolean()).isTrue();
      assertThat(p.path("typecast").asBoolean()).isTrue();
      assertThat(p.path("first").get(0).path("Name").asString()).isEqualTo("x");
      assertThat(air.requests("POST")).isEmpty();
    }
    try (NodeHarness h = Rig.node(air, Map.of("table", "Tasks")).simulating(true).start()) {
      assertThat(result(ask(h, "{}")).path("count").asInt()).isEqualTo(1); // a read changes nothing
    }
  }
}
