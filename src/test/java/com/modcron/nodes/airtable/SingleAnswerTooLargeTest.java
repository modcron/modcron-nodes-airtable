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
  void anAnswerOverTheStopIsRefusedInWords() throws Exception {
    HttpServer server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
    server.createContext("/", x -> overTheStop(x, "{\"records\":[{\"id\":\"recAAAAAAAAAAAAAA\",\"createdTime\":\"2026-01-01T00:00:00.000Z\",\"fields\":{\"Modified\":\"2026-01-01T00:00:00.000Z\",\"Name\":\"", "\"}}]}"));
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
            .contains("A single record cannot be read. The answer from Airtable is larger than " + (AirtableApi.ANSWER_STOP_BYTES >> 20) + " MB")
            .contains("Ask for fewer fields (a record's long texts and attachments make it large)");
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
    server.createContext("/", x -> overTheStop(x, "{\"records\":[{\"id\":\"recAAAAAAAAAAAAAA\",\"createdTime\":\"2026-01-01T00:00:00.000Z\",\"fields\":{\"Modified\":\"2026-01-01T00:00:00.000Z\",\"Name\":\"", "\"}}]}"));
    server.start();
    try {
      var account = new AirtableAccount(FakeAirtable.TOKEN, "http://127.0.0.1:" + server.getAddress().getPort());
      try (NodeHarness h = Rounds.started(NodeHarness.of(AirtableIn.class).config(Map.of("account", "acct", "base", FakeAirtable.BASE, "table", "Tasks", "lastModifiedField", "Modified")).service("acct", account))) {
        assertThat(h.awaitAlarm().text()).contains("needs a change by an operator").contains("A single record cannot be read");
      }
    } finally {
      server.stop(0);
    }
  }

  /** A well-formed answer one MB over the stop, whose length is not said, so only counting it can refuse it. */
  private static void overTheStop(com.sun.net.httpserver.HttpExchange x, String head, String tail) throws java.io.IOException {
    x.getResponseHeaders().add("Content-Type", "application/json");
    x.sendResponseHeaders(200, 0);
    try (var out = x.getResponseBody()) {
      out.write(head.getBytes(java.nio.charset.StandardCharsets.UTF_8));
      byte[] text = new byte[1 << 20];
      java.util.Arrays.fill(text, (byte) 'x');
      for (int i = 0; i <= AirtableApi.ANSWER_STOP_BYTES >> 20; i++) {
        out.write(text);
      }
      out.write(tail.getBytes(java.nio.charset.StandardCharsets.UTF_8));
    } catch (java.io.IOException gone) {
      // the client stopped reading
    }
  }
}
