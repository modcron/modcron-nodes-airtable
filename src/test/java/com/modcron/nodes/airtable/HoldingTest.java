// SPDX-License-Identifier: Apache-2.0
package com.modcron.nodes.airtable;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.modcron.node.MemoryLease;
import com.modcron.node.NodeHost;
import com.modcron.node.NodeMemory;
import com.modcron.node.Overloaded;
import com.sun.net.httpserver.HttpServer;
import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Proxy;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.http.HttpClient;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import java.util.List;

/**
 * A list that holds the records it has gathered reads its next page without waiting for working
 * memory; one that holds nothing waits for room as any read. Shown on the wait the read asks the
 * server for (a recording share, no timers): with the marking removed the first test fails.
 */
class HoldingTest {
  /** A server's working memory: a reservation that fits is given, a larger one only alone. */
  static final class Share implements NodeMemory {
    final long share;
    long held;
    Duration waitedFor;

    Share(long share) {
      this.share = share;
    }

    @Override
    public MemoryLease reserve(long bytes) {
      if (held + bytes > share && held != 0) {
        throw new Overloaded("No working memory for " + bytes + " bytes now");
      }
      held += bytes;
      long[] mine = {bytes};
      return new MemoryLease() {
        @Override
        public long bytes() {
          return mine[0];
        }

        @Override
        public void grow(long more) {
          if (held + more > share) {
            throw new Overloaded("No working memory for " + more + " bytes now");
          }
          held += more;
          mine[0] += more;
        }

        @Override
        public com.modcron.node.Attachment attachment(String name, String type, byte[] b) {
          throw new UnsupportedOperationException();
        }

        @Override
        public void close() {
          held -= mine[0];
          mine[0] = 0;
        }
      };
    }

    @Override
    public MemoryLease reserve(long bytes, Duration wait) {
      waitedFor = wait;
      return reserve(bytes);
    }
  }

  HttpServer server;
  byte[] answer;

  @BeforeEach
  void start() throws Exception {
    answer = ("{\"results\":[{\"text\":\"" + "x".repeat(3 * 1024 * 1024) + "\"}],\"has_more\":false}").getBytes(StandardCharsets.UTF_8);
    server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
    server.createContext(
        "/",
        x -> {
          x.getRequestBody().readAllBytes();
          x.getResponseHeaders().add("Content-Type", "application/json");
          x.sendResponseHeaders(200, answer.length);
          x.getResponseBody().write(answer);
          x.close();
        });
    server.start();
  }

  @AfterEach
  void stop() {
    server.stop(0);
  }

  @SuppressWarnings("unchecked")
  private NodeHost<Record> host(Share memory) {
    AirtableAccount account = new AirtableAccount("patTESTNOTREAL0123456789", "http://127.0.0.1:" + server.getAddress().getPort());
    InvocationHandler h =
        (proxy, m, args) ->
            switch (m.getName()) {
              case "memory" -> memory;
              case "service" -> account;
              case "httpClient" -> HttpClient.newBuilder();
              case "sleep" -> {
                Thread.sleep(((Duration) args[0]).toMillis());
                yield null;
              }
              case "simulating" -> false;
              case "now" -> Instant.now();
              case "log" -> null;
              case "hashCode" -> System.identityHashCode(proxy);
              case "equals" -> proxy == args[0];
              case "toString" -> "test host";
              default -> m.isDefault() ? InvocationHandler.invokeDefault(proxy, m, args) : (Object) null;
            };
    return (NodeHost<Record>)
        Proxy.newProxyInstance(HoldingTest.class.getClassLoader(), new Class<?>[] {NodeHost.class}, h);
  }

  @Test
  void aPageReadWhilePagesAreHeldNeverAsksTheServerToWaitForRoom() throws Exception {
    Share share = new Share(4L * 1024 * 1024);
    MemoryLease gathered = share.reserve(2L * 1024 * 1024); // the pages gathered so far
    try (AirtableApi a = AirtableApi.of(host(share), "acct", null, 1)) {
      assertThatThrownBy(() -> a.listPage("appTESTNOTREAL1234", "Table", List.of(), null, new int[] {100}, true))
          .isInstanceOf(Overloaded.class);
    }
    assertThat(share.waitedFor).isNull();
    gathered.close();
  }

  @Test
  void theSameReadWhenNothingIsHeldAsksTheServerToWaitForRoom() throws Exception {
    Share share = new Share(4L * 1024 * 1024);
    MemoryLease other = share.reserve(2L * 1024 * 1024); // another node's
    try (AirtableApi a = AirtableApi.of(host(share), "acct", null, 1)) {
      assertThatThrownBy(() -> a.listPage("appTESTNOTREAL1234", "Table", List.of(), null, new int[] {100}, false))
          .isInstanceOf(Overloaded.class);
    }
    assertThat(share.waitedFor).isNotNull();
    other.close();
  }
}
