// SPDX-License-Identifier: Apache-2.0
package com.modcron.nodes.airtable;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.modcron.node.NodeHost;
import com.sun.net.httpserver.HttpServer;
import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Proxy;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.http.HttpClient;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.Arrays;
import com.modcron.kit.PollingTrigger;
import com.modcron.node.TriggerHost;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * Called directly: the settings that only the node's own code can refuse (the draft check keeps a
 * harness from starting with most of them), and an answer well under the stop, which is read.
 */
class SettingsAndStopTest {
  private HttpServer server;
  private byte[] head;
  private byte[] tail;
  private int megabytes;

  @BeforeEach
  void start() throws Exception {
    server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
    server.createContext(
        "/",
        x -> {
          x.getRequestBody().readAllBytes();
          x.getResponseHeaders().add("Content-Type", "application/json");
          x.sendResponseHeaders(200, 0);
          try (var out = x.getResponseBody()) {
            if (head == null) {
              out.write("{\"id\":\"u\"}".getBytes(StandardCharsets.UTF_8));
              return;
            }
            out.write(head);
            byte[] text = new byte[1 << 20];
            Arrays.fill(text, (byte) 'x');
            for (int i = 0; i < megabytes; i++) {
              out.write(text);
            }
            out.write(tail);
          }
        });
    server.start();
  }

  @AfterEach
  void stop() {
    server.stop(0);
  }

  private String url() {
    return "http://127.0.0.1:" + server.getAddress().getPort();
  }

  private static <T> T stub(Class<T> type, InvocationHandler h) {
    return type.cast(Proxy.newProxyInstance(type.getClassLoader(), new Class<?>[] {type}, h));
  }

  /** A host with the account given (or none) and working memory for whatever is asked. */
  private <T> T host(Class<T> type, Object account, Object config) {
    HoldingTest.Share memory = new HoldingTest.Share(Long.MAX_VALUE / 2);
    return stub(
        type,
        (proxy, m, args) ->
            switch (m.getName()) {
              case "memory" -> memory;
              case "service" -> account;
              case "config" -> config;
              case "httpClient" -> HttpClient.newBuilder();
              case "sleep" -> {
                Thread.sleep(((Duration) args[0]).toMillis());
                yield null;
              }
              case "simulating" -> false;
              case "now" -> Instant.now();
              case "log" -> stub(m.getReturnType(), (p, l, a) -> null);
              case "hashCode" -> System.identityHashCode(proxy);
              case "equals" -> proxy == args[0];
              case "toString" -> "test host";
              default -> m.isDefault() ? InvocationHandler.invokeDefault(proxy, m, args) : (Object) null;
            });
  }

  @Test
  void noServiceChosenIsASettingToChange() {
    assertThatThrownBy(() -> AirtableApi.settings(host(NodeHost.class, null, null), " ")).isInstanceOf(Unusable.class).hasMessageContaining("Choose an Airtable account service");
  }

  @Test
  void aServiceThatIsNotThereIsASettingToChange() {
    assertThatThrownBy(() -> AirtableApi.settings(host(NodeHost.class, null, null), "gone")).isInstanceOf(Unusable.class).hasMessageContaining("There is no Airtable account service named 'gone'");
  }

  @Test
  void noTableIsASettingToChange() {
    assertThatThrownBy(() -> AirtableApi.tablePath("appTESTBASE000001", " ")).isInstanceOf(Unusable.class).hasMessageContaining("There is no table");
  }

  private AirtableApi api() throws Exception {
    return AirtableApi.of(host(NodeHost.class, new AirtableAccount("patTESTNOTREAL0123456789", url()), null), "acct", null, 1);
  }

  @Test
  void noBaseIsASettingToChange() throws Exception {
    try (AirtableApi a = api()) {
      assertThatThrownBy(() -> a.baseId(" ")).isInstanceOf(Unusable.class).hasMessageContaining("There is no base");
    }
  }

  @Test
  void noLastModifiedFieldIsASettingToChange() throws Exception {
    AirtableIn.Config config = new AirtableIn.Config("acct", "appTESTBASE000001", "Tasks", " ", null, null, null, null);
    TriggerHost<?> host = host(TriggerHost.class, new AirtableAccount("patTESTNOTREAL0123456789", url()), config);
    // a poll is made by the kit alone, so it is made here by reflection
    var make = PollingTrigger.Poll.class.getDeclaredConstructors()[0];
    make.setAccessible(true);
    AirtableIn in = new AirtableIn();
    @SuppressWarnings("unchecked")
    PollingTrigger.Poll<AirtableIn.Config> poll = (PollingTrigger.Poll<AirtableIn.Config>) make.newInstance(in, host, null, false);
    assertThatThrownBy(() -> in.poll(poll)).isInstanceOf(Unusable.class).hasMessageContaining("Last modified time field");
  }

  @Test
  void anAnswerWellUnderTheStopIsRead() throws Exception {
    head = "{\"id\":\"recAAAAAAAAAAAAAA\",\"fields\":{\"Name\":\"".getBytes(StandardCharsets.UTF_8);
    tail = "\"}}".getBytes(StandardCharsets.UTF_8);
    megabytes = 11;
    try (AirtableApi a = api()) {
      assertThat(a.get("appTESTBASE000001", "Tasks", "recAAAAAAAAAAAAAA").path("fields").path("Name").asString()).hasSize(11 << 20);
    }
  }
}
