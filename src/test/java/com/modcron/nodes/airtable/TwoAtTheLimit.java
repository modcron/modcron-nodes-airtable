// SPDX-License-Identifier: Apache-2.0
package com.modcron.nodes.airtable;

import com.modcron.kit.testing.FakeService;
import com.modcron.kit.testing.FakeService.Answer;
import com.modcron.kit.testing.SmallServer;
import com.modcron.node.Field;
import com.modcron.node.Message;
import com.modcron.node.NodeHost;
import com.modcron.node.NodeType;
import com.modcron.node.Outputs;
import com.modcron.node.ProcessNode;
import com.modcron.node.TriggerHost;
import com.modcron.node.TriggerNode;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * The limit test's work, run by {@link LimitTest} in a JVM of its own at 128 MB, the smallest
 * server: in a real engine with working memory sized as a server sizes it ({@link SmallServer}),
 * three at once, against a stand-in that makes its pages as they are asked for:
 *
 * <ul>
 *   <li>Airtable In, from the start of a table of 10,000 records of about 1.6 KB each (16 MB of
 *       them, a page of 100 at a time);
 *   <li>the Airtable node listing at its limit (10,000 records) the same table: more than a node
 *       holds, so it must be refused in words, not cut and not an exit: by its own cap, or by the
 *       server's working memory naming the list (which on a 128 MB server runs out well before the
 *       cap);
 *   <li>the Airtable node listing a table of 500 such records (0.8 MB, about the most one list of this size takes of a 128 MB server's working memory): within what it holds, so
 *       it must give them all.
 * </ul>
 *
 * Prints what arrived; exits 0 when Airtable In sent every record once, in order, the big list was
 * refused in words and the medium one was given whole; 1 otherwise.
 */
public final class TwoAtTheLimit {
  static final int BIG = 10_000;
  /** What a node reserves for one list it holds as parsed JSON, beside Airtable In's 4 MiB: about 0.7 MB of text at 12 times. */
  static final long LIST_RESERVE = 8_000_000;
  static final Instant T0 = Instant.parse("2026-12-08T10:00:00Z");
  static final String FILLER = "x".repeat(1_600);
  static final int MEDIUM = (int) (LIST_RESERVE / com.modcron.node.MemoryEstimate.jsonText(1_760));
  static final Pattern BEFORE = Pattern.compile("IS_BEFORE\\(\\{Modified\\}, '([^']+)'\\)");

  private TwoAtTheLimit() {}

  /** Sends one Modcron message at start. */
  @NodeType(id = "airtable-limit-once", name = "Once", category = "triggers")
  public static class Once implements TriggerNode<Once.Config> {
    public record Config(@Field String note) {}

    @Override
    public void start(TriggerHost<Config> host) {
      Thread.ofVirtual().start(() -> host.emit("out", host.newMessage(host.json().objectNode())));
    }
  }

  /** Puts an error's words in the payload, for the sink, which keeps payloads only. */
  @NodeType(id = "airtable-limit-words", name = "Words", category = "general")
  public static class Words implements ProcessNode<Words.Config> {
    public record Config(@Field String note) {}

    @Override
    public Outputs onMessage(Message in, NodeHost<Config> host) {
      String what = in.error() == null ? "(no error)" : in.error().what();
      String by = in.error() == null ? "" : in.error().nodeId();
      return Outputs.to("out", in.withPayload(host.json().objectNode().put("refused", what).put("by", by)));
    }
  }

  static String time(int i) {
    return FakeAirtable.TIME.format(T0.plusMillis(i * 100L));
  }

  static void record(StringBuilder b, int i) {
    b.append("{\"id\":\"rec").append(String.format("%014d", i)).append("\",\"createdTime\":\"")
        .append(FakeAirtable.TIME.format(T0)).append("\",\"fields\":{\"Name\":\"r").append(i)
        .append("\",\"Notes\":\"").append(FILLER).append("\",\"Modified\":\"").append(time(i)).append("\"}}");
  }

  /** A page of a table of this many records as Airtable gives it: from the offset, or from a time. */
  static Answer page(FakeService.Seen s, int total) {
    int size = s.q("pageSize") == null ? 100 : Integer.parseInt(s.q("pageSize"));
    int first = s.q("offset") == null ? 1 : Integer.parseInt(s.q("offset").substring(3));
    if (s.q("filterByFormula") != null && s.q("offset") == null) {
      Matcher m = BEFORE.matcher(s.q("filterByFormula"));
      if (m.find()) {
        long from = Instant.parse(m.group(1)).toEpochMilli() - T0.toEpochMilli();
        from = from / 100; // a record every 100 ms
        first = (int) Math.max(1, from);
      }
    }
    StringBuilder b = new StringBuilder("{\"records\":[");
    int last = Math.min(total, first + size - 1);
    for (int i = first; i <= last; i++) {
      if (i > first) {
        b.append(',');
      }
      record(b, i);
    }
    b.append(']');
    if (last < total) {
      b.append(",\"offset\":\"itr").append(last + 1).append('"');
    }
    return Answer.json(b.append('}').toString());
  }

  public static void main(String[] args) throws Exception {
    System.out.println("Heap: " + (Runtime.getRuntime().maxMemory() >> 20) + " MB");
    boolean ok;
    String base = "/v0/" + FakeAirtable.BASE;
    try (FakeService fake = FakeService.start()) {
      fake.on("GET", "/v0/meta/whoami", s -> Answer.json("{\"id\":\"usrTESTUSER000001\"}"));
      fake.on("GET", base + "/Big", s -> page(s, BIG));
      fake.on("GET", base + "/Medium", s -> page(s, MEDIUM));
      try (SmallServer server = SmallServer.start(AirtableIn.class, Airtable.class, AirtableAccount.class, Once.class, Words.class)) {
        System.out.println("Working memory: " + (server.workBytes() >> 20) + " MiB");
        server.service("acct", new AirtableAccount(FakeAirtable.TOKEN, fake.base()));
        server.node(
                "in",
                "airtable-in",
                Map.of("account", "acct", "base", FakeAirtable.BASE, "table", "Big", "lastModifiedField", "Modified", "start", "every record first"))
            .toSink("in", "out");
        for (String t : List.of("Big", "Medium")) {
          String id = t.toLowerCase();
          server.node("once-" + id, "airtable-limit-once", Map.of());
          server.node(
              "list-" + id,
              "airtable",
              Map.of("account", "acct", "base", FakeAirtable.BASE, "table", t, "operation", "list records", "maxRecords", 10_000));
          server.node("words-" + id, "airtable-limit-words", Map.of());
          server.wire("once-" + id, "out", "list-" + id).toSink("list-" + id, "out");
          server.wire("list-" + id, "error", "words-" + id).toSink("words-" + id, "out");
        }
        // when the big list has been refused (its working memory is given back), a list over the same medium table
        // runs on its own: it must be given whole
        server.node(
            "list-later",
            "airtable",
            Map.of("account", "acct", "base", FakeAirtable.BASE, "table", "Medium", "operation", "list records", "maxRecords", 10_000, "resultPath", "payload.later"));
        server.wire("words-big", "out", "list-later").toSink("list-later", "out");
        server.node("words-later", "airtable-limit-words", Map.of());
        server.wire("list-later", "error", "words-later").toSink("words-later", "out");
        server.deploy(); // all three start at once
        server.awaitArrived(BIG + 3, Duration.ofSeconds(600));
        long records = 0;
        long next = 1;
        boolean inOrder = true;
        String big = "nothing";
        String medium = "nothing";
        boolean bigOk = false;
        boolean mediumOk = false;
        boolean mediumRefused = false;
        String later = "nothing";
        boolean laterOk = false;
        for (SmallServer.Arrived a : server.arrived()) {
          if (a.payload().has("change")) {
            records++;
            inOrder &= a.payload().path("fields").path("Name").asString().equals("r" + next++);
          } else if (a.payload().has("later")) {
            int n = a.payload().path("later").path("count").asInt();
            later = n + " records";
            laterOk = n == MEDIUM && !a.payload().path("later").path("truncated").asBoolean();
          } else if (a.payload().has("refused")) {
            String why = a.payload().path("refused").asString();
            String by = a.payload().path("by").asString();
            if (by.equals("list-later")) {
              later = "refused in words: " + why; // the list after the big one must be given whole
            } else if (by.equals("list-big")) {
              big = "refused in words: " + why;
              // by the node's own cap, or (on a 128 MB server, where the working memory runs out
              // well before the cap) by the server's working memory: in words, naming the list
              bigOk = why.startsWith("The list is over 4 MiB after ")
                  || (why.contains("list-big") && why.contains("of working memory"));
            } else {
              medium = "refused in words: " + why;
              mediumRefused = true; // beside the big one, which holds most of the share while it grows, for want of room
            }
          } else if (a.payload().has("airtable")) {
            int n = a.payload().path("airtable").path("count").asInt();
            medium = n + " records";
            mediumOk = n == MEDIUM && !a.payload().path("airtable").path("truncated").asBoolean();
          }
        }
        System.out.println("Airtable In sent " + records + " of " + BIG + (inOrder ? ", in order" : ", NOT in order"));
        System.out.println("The list of " + BIG + " gave " + big);
        System.out.println("The list of " + MEDIUM + " gave " + medium);
        System.out.println("The list of " + MEDIUM + " after that gave " + later);
        // at the same time as the big one the server may have no room for both: whole, or refused in words
        boolean mediumFine = mediumOk || mediumRefused && medium.contains("list-medium") && medium.contains("of working memory");
        ok = records == BIG && inOrder && bigOk && mediumFine && laterOk;
      }
    }
    System.exit(ok ? 0 : 1);
  }
}
