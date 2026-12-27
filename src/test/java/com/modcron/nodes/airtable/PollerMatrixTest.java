// SPDX-License-Identifier: Apache-2.0
package com.modcron.nodes.airtable;

import static org.assertj.core.api.Assertions.assertThat;

import com.modcron.kit.Sleeper;
import com.modcron.kit.testing.FakeService;
import com.modcron.kit.testing.FakeService.Answer;
import com.modcron.kit.testing.PollerMatrix;
import com.modcron.node.NodeType;
import com.modcron.testing.NodeHarness;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

/** The kit's poller matrix against Airtable In: outage, refused sign-in, stuck, disabled, upgrade. */
class PollerMatrixTest {

  /** Airtable In whose calls do not wait: the matrix's clock stands still while a call waits. */
  @NodeType(id = "airtable-in-matrix", name = "Airtable In", category = "airtable")
  public static class MatrixIn extends AirtableIn {
    @Override
    public Sleeper waits() {
      return d -> {};
    }
  }

  /** The stand-in's logic behind the kit's fake service: the same answers, on the matrix's server. */
  static Answer through(FakeAirtable air, FakeService.Seen s) {
    String query =
        s.query().entrySet().stream()
            .map(e -> URLEncoder.encode(e.getKey(), StandardCharsets.UTF_8) + "=" + URLEncoder.encode(e.getValue(), StandardCharsets.UTF_8))
            .collect(Collectors.joining("&"));
    FakeAirtable.Reply r =
        air.handle(new FakeAirtable.Seen(s.method(), s.path(), query, s.text(), System.nanoTime()), s.header("Authorization"));
    if (r.drop()) {
      return Answer.dropped();
    }
    return Answer.status(r.status(), r.body()).header("Content-Type", "application/json");
  }

  @AfterEach
  void noTurnsLeftAhead() {
    // the matrix's waits never wait, yet each call still moves the shared gate's next turn on: left
    // as it is, a later class's node in this JVM would really wait out those turns
    Gate.reset();
  }

  @Test
  void airtableInPassesEveryRow() throws Exception {
    FakeAirtable[] air = new FakeAirtable[1];
    String tasks = "/v0/" + FakeAirtable.BASE + "/Tasks";
    int[] n = {0};
    List<PollerMatrix.Row> rows =
        PollerMatrix.of(AirtableIn.class)
            .harness(
                fake ->
                    NodeHarness.of(MatrixIn.class)
                        .config(Map.of("account", "acct", "base", FakeAirtable.BASE, "table", "Tasks", "lastModifiedField", "Modified"))
                        .service("acct", new AirtableAccount(FakeAirtable.TOKEN, fake.base())))
            .script(
                fake -> {
                  try {
                    air[0] = FakeAirtable.start();
                  } catch (java.io.IOException e) {
                    throw new AssertionError(e);
                  }
                  air[0].enforceRate = false;
                  var t = air[0].table("Tasks", "Name", "singleLineText");
                  air[0].field(t, "Modified", "lastModifiedTime");
                  air[0].add(t, FakeAirtable.JSON.readTree("{\"Name\":\"already there\"}"));
                  fake.on("GET", "/v0/meta/whoami", s -> through(air[0], s));
                  fake.on("GET", tasks, s -> through(air[0], s));
                })
            .pollCall("GET", tasks)
            .newItem(
                fake -> {
                  air[0].tick(1000);
                  var t = air[0].tables.get("Tasks");
                  return air[0].add(t, FakeAirtable.JSON.readTree("{\"Name\":\"item " + (n[0]++) + "\"}")).id;
                })
            .itemId(m -> m.payload().path("id").asString())
            .run();
    Files.createDirectories(Path.of("target"));
    Files.writeString(Path.of("target", "poller-matrix-airtable-in.txt"), PollerMatrix.table(rows));
    assertThat(rows).isNotEmpty();
  }
}
