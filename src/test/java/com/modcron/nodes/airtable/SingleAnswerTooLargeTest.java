// SPDX-License-Identifier: Apache-2.0
package com.modcron.nodes.airtable;

import static org.assertj.core.api.Assertions.assertThat;

import com.modcron.testing.NodeHarness;
import com.sun.net.httpserver.HttpServer;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/** A single record that cannot be read is said in words that quote no answer cap. */
class SingleAnswerTooLargeTest {

  @BeforeEach
  void freshGate() {
    // the gate is shared by every test class in this JVM: an earlier class's turns would make this
    // call wait longer than the test waits for its error
    Gate.reset();
  }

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

  @Test
  void aSingleRecordTooLargeToReadAsksForAChangeInTheTrigger() throws Exception {
    HttpServer server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
    server.createContext("/v0/meta/whoami", x -> {
      byte[] me = "{\"id\":\"u\"}".getBytes(java.nio.charset.StandardCharsets.UTF_8);
      x.getResponseHeaders().add("Content-Type", "application/json");
      x.sendResponseHeaders(200, me.length);
      x.getResponseBody().write(me);
      x.close();
    });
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
      try (NodeHarness h = Rounds.started(NodeHarness.of(AirtableIn.class).config(Map.of("account", "acct", "base", FakeAirtable.BASE, "table", "Tasks", "lastModifiedField", "Modified")).service("acct", account))) {
        assertThat(h.awaitAlarm().text()).contains("needs a change by an operator").contains("A single record cannot be read now");
      }
    } finally {
      server.stop(0);
    }
  }
}
