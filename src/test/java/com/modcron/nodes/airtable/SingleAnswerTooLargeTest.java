// SPDX-License-Identifier: Apache-2.0
package com.modcron.nodes.airtable;

import static org.assertj.core.api.Assertions.assertThat;

import com.modcron.testing.NodeHarness;
import com.sun.net.httpserver.HttpServer;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.util.Map;
import org.junit.jupiter.api.Test;

/** A single record that cannot be read is said in words that quote no answer cap. */
class SingleAnswerTooLargeTest {

  @Test
  void aSingleRecordTooLargeToReadIsSaidWithoutAnAnswerCapFigure() throws Exception {
    HttpServer server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
    // an answer that says it is 3 GB long: more than a client reads, so the read is refused before any body
    server.createContext("/", x -> {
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
              .config(Map.of("account", "acct", "base", FakeAirtable.BASE, "operation", "list records", "table", "Tasks"))
              .service("acct", account)
              .start()) {
        h.send("{}");
        String what = h.nextError().error().what();
        assertThat(what)
            .contains("A single record cannot be read now: it needs more working memory than the server can give")
            .contains("Ask for fewer fields (a record's long texts and attachments make it large), or try again later")
            .doesNotContain("answer cap")
            .doesNotContainPattern("\\(\\d+(\\.\\d+)? ?[MK]i?B\\)");
      }
    } finally {
      server.stop(0);
    }
  }
}
