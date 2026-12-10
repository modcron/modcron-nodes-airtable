// SPDX-License-Identifier: Apache-2.0
package com.modcron.nodes.airtable;

import com.modcron.kit.testing.FakeService;
import com.modcron.kit.testing.FakeService.Answer;
import com.modcron.kit.testing.SmallServer;
import com.modcron.node.MemoryEstimate;
import java.time.Duration;
import java.util.Map;
import tools.jackson.databind.JsonNode;

/**
 * The cap test's work, run by {@link LimitTest} in a JVM of its own at 128 MB, the smallest server:
 * two lists at once, in a real engine with working memory sized as a server sizes it ({@link
 * SmallServer}), against a stand-in that makes its pages as they are asked for. By default each is
 * a table of just under the node's cap ({@link Airtable#RESULT_CHARS} of text): more than the share
 * holds at 12 times ({@link MemoryEstimate#jsonText}). Neither can be given: each is refused in words. With the argument {@code share} each is what
 * the share holds alone but not both: one at least must be given.
 *
 * <p>Neither list may wait for the other's room while it holds records: each is given whole or
 * refused in words, at once, and neither ends in an exit. Exits 0 when so; 1 otherwise.
 */
public final class TwoListsAtTheCap {
  static final long RECORD = recordText().length() + 1L;
  static final int CAP_RECORDS = (int) (Airtable.RESULT_CHARS * 95 / 100 / RECORD);
  /** About 10 MB of the 16 MiB share, as {@link MemoryEstimate#jsonText} counts them. */
  static final int SHARE_RECORDS = (int) (10_000_000 / MemoryEstimate.jsonText(RECORD));

  private TwoListsAtTheCap() {}

  private static String recordText() {
    StringBuilder b = new StringBuilder();
    TwoAtTheLimit.record(b, 1);
    return b.toString();
  }

  public static void main(String[] args) throws Exception {
    boolean share = args.length > 0 && args[0].equals("share");
    int records = share ? SHARE_RECORDS : CAP_RECORDS;
    System.out.println("Heap: " + (Runtime.getRuntime().maxMemory() >> 20) + " MB, records per list: " + records);
    boolean ok;
    String base = "/v0/" + FakeAirtable.BASE;
    try (FakeService fake = FakeService.start()) {
      fake.on("GET", "/v0/meta/whoami", s -> Answer.json("{\"id\":\"usrTESTUSER000001\"}"));
      fake.on("GET", base + "/T0", s -> TwoAtTheLimit.page(s, records));
      fake.on("GET", base + "/T1", s -> TwoAtTheLimit.page(s, records));
      try (SmallServer server = SmallServer.start(Airtable.class, AirtableAccount.class, TwoAtTheLimit.Once.class, TwoAtTheLimit.Words.class)) {
        System.out.println("Working memory: " + (server.workBytes() >> 20) + " MiB");
        server.service("acct", new AirtableAccount(FakeAirtable.TOKEN, fake.base()));
        for (String t : new String[] {"T0", "T1"}) {
          server.node("once-" + t, "airtable-limit-once", Map.of());
          server.node(
              "list-" + t,
              "airtable",
              Map.of("account", "acct", "base", FakeAirtable.BASE, "table", t, "operation", "list records", "maxRecords", 10_000));
          server.node("words-" + t, "airtable-limit-words", Map.of());
          server.wire("once-" + t, "out", "list-" + t).toSink("list-" + t, "out");
          server.wire("list-" + t, "error", "words-" + t).toSink("words-" + t, "out");
        }
        server.deploy(); // both start at once
        server.awaitArrived(2, Duration.ofSeconds(200));
        int given = 0;
        int refused = 0;
        boolean fine = true;
        for (SmallServer.Arrived a : server.arrived()) {
          JsonNode p = a.payload();
          if (p.has("refused")) {
            String why = p.path("refused").asString();
            System.out.println("refused in words: " + why);
            refused++;
            fine &= why.contains("working memory") || why.startsWith("The list is over 4 MiB after ");
          } else if (p.has("airtable")) {
            int n = p.path("airtable").path("count").asInt();
            System.out.println("gave " + n + " records");
            given++;
            fine &= n == records && !p.path("airtable").path("truncated").asBoolean();
          }
        }
        System.out.println("given " + given + ", refused " + refused);
        // the share holds one such list, not two: at least one is given whole, the other whole or refused in words
        // (a list of the cap's size is 12 times that in working memory, more than the share: it is refused, never given)
        ok = fine && given + refused == 2 && (share ? given >= 1 : given == 0);
      }
    }
    System.exit(ok ? 0 : 1);
  }
}
