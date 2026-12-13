// SPDX-License-Identifier: Apache-2.0
package com.modcron.nodes.airtable;

import static org.assertj.core.api.Assertions.assertThat;

import com.modcron.engine.Engine;
import com.modcron.engine.configuration.Connection;
import com.modcron.engine.configuration.Flow;
import com.modcron.engine.configuration.Node;
import com.modcron.engine.spi.ServiceCredentials;
import com.modcron.node.Message;
import com.modcron.node.NoConfig;
import com.modcron.node.NodeHost;
import com.modcron.node.NodeType;
import com.modcron.node.Outputs;
import com.modcron.node.ProcessNode;
import com.modcron.node.TriggerHost;
import com.modcron.node.TriggerNode;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.json.JsonMapper;

/**
 * A token changed on the account service is used from the next message, with no reset and no
 * deploy: the node is not restarted, and the very next call carries the new token. A real engine,
 * whose server fills in the service's secret field at each call, against the stand-in Airtable
 * (which takes one token only).
 */
class ChangedTokenTest {
  static final JsonMapper JSON = JsonMapper.builder().build();

  /** Starts a flow when the test says. */
  @NodeType(id = "token-test-start", name = "Start", category = "triggers")
  public static class Start implements TriggerNode<NoConfig> {
    static final AtomicReference<TriggerHost<NoConfig>> HOST = new AtomicReference<>();

    @Override
    public void start(TriggerHost<NoConfig> host) {
      HOST.set(host);
    }
  }

  /** Keeps what reaches it. */
  @NodeType(id = "token-test-sink", name = "Sink")
  public static class Sink implements ProcessNode<NoConfig> {
    static final LinkedBlockingQueue<Message> OUT = new LinkedBlockingQueue<>();
    static final LinkedBlockingQueue<Message> ERRORS = new LinkedBlockingQueue<>();

    @Override
    public Outputs onMessage(Message in, NodeHost<NoConfig> host) {
      (in.error() == null ? OUT : ERRORS).add(in);
      return Outputs.none();
    }
  }

  /** The token the server holds for the account now: the test changes it. */
  final AtomicReference<String> token = new AtomicReference<>();

  FakeAirtable air;
  Engine engine;

  @BeforeEach
  void up() throws Exception {
    Gate.reset();
    Start.HOST.set(null);
    Sink.OUT.clear();
    Sink.ERRORS.clear();
    air = FakeAirtable.start();
    air.enforceRate = false;
    var tasks = air.table("Tasks", "Name", "singleLineText");
    air.add(tasks, (tools.jackson.databind.node.ObjectNode) JSON.readTree("{\"Name\":\"one\"}"));
    ServiceCredentials credentials =
        new ServiceCredentials() {
          @Override
          public String secret(String scope, String service, String field) {
            return "token".equals(field) ? token.get() : null;
          }

          @Override
          public String accessToken(String scope, String service) {
            return null;
          }
        };
    engine =
        Engine.builder()
            .classPathNodeTypes(false)
            .nodeTypes(Start.class, Sink.class, Airtable.class, AirtableAccount.class)
            .serviceCredentials(credentials)
            .build();
    engine.start();
    engine.configure().putService("server", "acct", "airtable-account", JSON.valueToTree(Map.of("apiServer", air.base())));
    var flow =
        new Flow(
            "f",
            "default",
            "f",
            "",
            List.of(
                node("start", "token-test-start", Map.of()),
                node("air", "airtable", Map.of("account", "acct", "base", FakeAirtable.BASE, "table", "Tasks")),
                node("out", "token-test-sink", Map.of()),
                node("error", "token-test-sink", Map.of())),
            List.of(wire("start", "out", "air"), wire("air", "out", "out"), wire("air", "error", "error")),
            List.of());
    engine.configure().putFlow(flow);
    engine.configure().deploy("test");
    Rounds.until(() -> Start.HOST.get() != null);
  }

  @AfterEach
  void down() {
    engine.close();
    air.close();
  }

  static Node node(String id, String type, Object config) {
    return new Node(id, null, id, type, JSON.valueToTree(config), null, null);
  }

  static Connection wire(String from, String output, String to) {
    return new Connection(from + "-" + output + "-" + to, new Connection.From(from, output), new Connection.To(to));
  }

  Message ask() throws Exception {
    var host = Start.HOST.get();
    int before = Sink.OUT.size() + Sink.ERRORS.size();
    host.emit("out", host.newMessage(JSON.readTree("{}")));
    long end = System.nanoTime() + Duration.ofSeconds(20).toNanos();
    while (Sink.OUT.size() + Sink.ERRORS.size() == before && System.nanoTime() < end) {
      Thread.sleep(10);
    }
    Message m = Sink.OUT.size() > 0 ? Sink.OUT.poll(1, TimeUnit.SECONDS) : Sink.ERRORS.poll(1, TimeUnit.SECONDS);
    assertThat(m).as("a message at out or error").isNotNull();
    return m;
  }

  @Test
  void aTokenChangedOnTheServiceIsUsedFromTheNextMessageWithNoReset() throws Exception {
    String wrong = "pat" + "WRONGWRONG000" + "." + "e".repeat(64);
    token.set(wrong);
    Message refused = ask();
    assertThat(refused.error().what()).contains("401").doesNotContain(wrong);
    int called = air.requests("GET").size();

    token.set(FakeAirtable.TOKEN); // changed on the service: no deploy, no reset
    Message answered = ask();
    assertThat(answered.error()).isNull();
    assertThat(answered.payload().path("airtable").path("count").asInt()).isEqualTo(1);
    assertThat(air.requests("GET").size()).isGreaterThan(called);

    token.set(wrong); // and changed back: the old token is not kept
    Message refusedAgain = ask();
    assertThat(refusedAgain.error().what()).contains("401").doesNotContain(wrong).doesNotContain(FakeAirtable.TOKEN);
  }
}
