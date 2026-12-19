// SPDX-License-Identifier: Apache-2.0
package com.modcron.nodes.airtable;

import static org.assertj.core.api.Assertions.assertThat;

import com.modcron.engine.Engine;
import com.modcron.engine.NodeTypeInfo;
import com.modcron.node.Configs;
import com.modcron.node.Problem;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;
import org.junit.jupiter.api.Test;

/** What the configuration window and bots see of this plugin's types, and their draft checks. */
class CatalogueTest {

  /** A bare "message": not "Modcron message", and not part of a name. */
  static final Pattern BARE_MESSAGE =
      Pattern.compile("(?i)(?<!modcron )(?<![-._])\\bmessages?\\b(?![-._:]|Id)");

  static List<NodeTypeInfo> load() {
    Engine engine =
        Engine.builder()
            .classPathNodeTypes(false)
            .nodeTypes(AirtableIn.class, Airtable.class, AirtableAccount.class)
            .build();
    engine.start();
    try {
      return engine.monitor().nodeTypes();
    } finally {
      engine.shutdown(java.time.Duration.ZERO);
    }
  }

  @Test
  void everyTypeIsDescribedAndEveryFieldHasHelp() {
    List<NodeTypeInfo> types = load();
    assertThat(types).extracting(NodeTypeInfo::id).containsExactlyInAnyOrder("airtable-in", "airtable");
    for (NodeTypeInfo t : types) {
      assertThat(t.category()).as(t.id()).isEqualTo("airtable");
      assertThat(t.icon()).as(t.id()).isEqualTo("brand-airtable");
      assertThat(t.description()).as(t.id()).contains("Not yet tried against the real Airtable");
      var account = t.fields().stream().filter(f -> f.name().equals("account")).findFirst().orElseThrow();
      assertThat(account.kind()).isEqualTo("service");
      assertThat(account.serviceType()).isEqualTo("airtable-account");
      assertThat(account.required()).isTrue();
      for (var f : t.fields()) {
        assertThat(f.label()).as(t.id() + "." + f.name()).isNotBlank();
        assertThat(f.help()).as(t.id() + "." + f.name()).isNotBlank();
        if (f.templates()) {
          assertThat(f.help()).as(t.id() + "." + f.name() + " says {{path}}").contains("{{path}}");
        }
      }
    }
  }

  @Test
  void airtableInTakesOutsideInputAndIsATrigger() {
    NodeTypeInfo in = load().stream().filter(t -> t.id().equals("airtable-in")).findFirst().get();
    assertThat(in.kind()).isEqualTo("trigger");
    assertThat(in.triggerable()).isTrue();
    var send = in.fields().stream().filter(f -> f.name().equals("send")).findFirst().get();
    assertThat(send.options()).containsExactly("new and changed", "new", "changed");
  }

  @Test
  void theServiceHoldsTheTokenAsASecret() {
    Engine engine = Engine.builder().classPathNodeTypes(false).nodeTypes(AirtableAccount.class).build();
    engine.start();
    try {
      var s = engine.monitor().serviceTypes().stream().filter(x -> x.id().equals("airtable-account")).findFirst().orElseThrow();
      assertThat(s.fields()).extracting("name").containsExactly("token", "apiServer");
      assertThat(s.fields().get(0).kind()).isEqualTo("secret");
      assertThat(s.fields().get(0).required()).isTrue();
      assertThat(s.fields().get(1).defaultValue().asString()).isEqualTo(AirtableAccount.AIRTABLE);
    } finally {
      engine.shutdown(java.time.Duration.ZERO);
    }
    assertThat(new AirtableAccount(FakeAirtable.TOKEN, null).toString())
        .doesNotContain(FakeAirtable.KEY)
        .contains("https://api.airtable.com");
  }

  @Test
  void textsSayWhichMessageTheyMean() {
    for (NodeTypeInfo t : load()) {
      check(t.id(), t.description());
      for (var f : t.fields()) {
        check(t.id() + "." + f.name(), f.label() + " / " + f.help());
        if (f.fields() != null) {
          for (var g : f.fields()) {
            check(t.id() + "." + f.name() + "." + g.name(), g.label() + " / " + g.help());
          }
        }
      }
    }
  }

  private static void check(String where, String text) {
    var m = BARE_MESSAGE.matcher(text);
    if (m.find()) {
      int at = m.start();
      throw new AssertionError(
          where + ": a bare 'message' (say Modcron message) in ..."
              + text.substring(Math.max(0, at - 40), Math.min(text.length(), at + 30)) + "...");
    }
  }

  // ---------------------------------------------------------------- draft checks

  static List<Problem> problems(Map<String, ?> config) {
    return new Airtable().validate(Configs.build(Airtable.Config.class, config), null);
  }

  @Test
  void theDraftCheckRefusesWhatCannotWork() {
    assertThat(problems(Map.of("account", "a", "base", "b", "table", "t"))).isEmpty();
    assertThat(problems(Map.of("account", "a", "base", "b", "table", "t", "maxRecords", 0))).extracting(Problem::field).contains("maxRecords");
    assertThat(problems(Map.of("account", "a", "base", "b", "table", "t", "maxRecords", 10001))).extracting(Problem::field).contains("maxRecords");
    assertThat(problems(Map.of("account", "a", "base", "b", "table", "{{bad", "resultPath", "flow.x")))
        .extracting(Problem::field).contains("table", "resultPath");
    assertThat(problems(Map.of("account", "a", "base", "b", "table", "t", "data", "not a path!"))).extracting(Problem::field).contains("data");
    assertThat(problems(Map.of("account", "a", "base", "b", "table", "t", "sort", List.of(Map.of("field", ""))))).extracting(Problem::field).contains("sort");
  }

  @Test
  void sizesAreSaidInMbAndKbNeverMibOrKib() {
    for (NodeTypeInfo t : load()) {
      org.assertj.core.api.Assertions.assertThat(String.valueOf(t.description()))
          .as(t.id())
          .doesNotContainPattern("[KMG]iB");
      unitsOf(t.id(), t.fields());
    }
  }

  private static void unitsOf(String where, java.util.List<com.modcron.engine.FieldInfo> fields) {
    if (fields == null) {
      return;
    }
    for (var f : fields) {
      org.assertj.core.api.Assertions.assertThat(f.label() + " / " + f.help())
          .as(where + "." + f.name())
          .doesNotContainPattern("[KMG]iB");
      unitsOf(where + "." + f.name(), f.fields());
    }
  }
}
