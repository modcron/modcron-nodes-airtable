// SPDX-License-Identifier: Apache-2.0
package com.modcron.nodes.airtable;

import static org.assertj.core.api.Assertions.assertThat;

import com.modcron.engine.Engine;
import com.modcron.engine.LogQuery;
import com.modcron.engine.ShutdownMode;
import com.modcron.engine.configuration.Connection;
import com.modcron.engine.configuration.EngineSettings;
import com.modcron.engine.configuration.Flow;
import com.modcron.engine.configuration.Node;
import com.modcron.engine.spi.InMemoryConfigurationRepository;
import com.modcron.engine.spi.InMemoryContextRepository;
import com.modcron.engine.spi.InMemoryInboxRepository;
import com.modcron.node.Context;
import com.modcron.node.Message;
import com.modcron.node.NodeHost;
import com.modcron.node.NodeType;
import com.modcron.node.Outputs;
import com.modcron.node.ProcessNode;
import com.modcron.node.TriggerHost;
import com.modcron.node.TriggerNode;
import com.modcron.node.WaitCancelled;
import com.modcron.node.Triggerable;
import com.modcron.testing.NodeHarness;
import com.modcron.testing.TestServices;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.Collectors;
import java.util.stream.IntStream;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

/**
 * Guards against records created in Airtable twice: a stop or a deploy that falls in the node's wait
 * between two requests puts the message back into the inbox, and the node, handling it again from
 * the start, once created the first records a second time.
 */
class StoppedBetweenRequestsTest {
  private static final Map<String, BlockingQueue<Message>> SEEN = new ConcurrentHashMap<>();

  /** The host of the node's latest handler. */
  private static volatile NodeHost<?> latestHost;

  /** The threads the node's handlers run on. */
  private static final Set<Thread> HANDLERS = ConcurrentHashMap.newKeySet();

  private static BlockingQueue<Message> seen(String node) {
    return SEEN.computeIfAbsent(node, k -> new LinkedBlockingQueue<>());
  }

  /** The node as it is; says which thread handles a message. */
  @NodeType(id = "airtable-cut", name = "Airtable", category = "airtable")
  public static class Cut extends Airtable {
    @Override
    public Outputs onMessage(Message in, NodeHost<Config> host) throws Exception {
      HANDLERS.add(Thread.currentThread());
      latestHost = host;
      return super.onMessage(in, host);
    }
  }

  @NodeType(id = "t-manual", name = "Manual")
  public static class Manual implements TriggerNode<Manual.Config>, Triggerable<Manual.Config> {
    public record Config(String note) {}

    @Override
    public void start(TriggerHost<Config> host) {}

    @Override
    public void trigger(TriggerHost<Config> host, JsonNode payload) {
      host.emit("out", host.newMessage(payload));
    }
  }

  @NodeType(id = "t-collect", name = "Collect", outputs = {})
  public static class Collect implements ProcessNode<Collect.Config> {
    public record Config(String note) {}

    @Override
    public Outputs onMessage(Message in, NodeHost<Config> host) {
      seen(host.node().id()).add(in);
      return Outputs.none();
    }
  }

  /** A clock a test moves by hand. */
  private static final class HandClock extends Clock {
    private volatile Instant now = Instant.parse("2026-01-05T10:00:00Z");

    void pass(Duration d) {
      now = now.plus(d);
    }

    @Override
    public Instant instant() {
      return now;
    }

    @Override
    public ZoneId getZone() {
      return ZoneOffset.UTC;
    }

    @Override
    public Clock withZone(ZoneId zone) {
      return this;
    }
  }

  private final InMemoryConfigurationRepository configurations = new InMemoryConfigurationRepository();
  private final InMemoryInboxRepository inboxes = new InMemoryInboxRepository();
  private final InMemoryContextRepository contexts = new InMemoryContextRepository();
  private final HandClock clock = new HandClock();
  private FakeAirtable air;
  private TestServices services;
  private Engine engine;

  @BeforeEach
  void up() throws Exception {
    SEEN.clear();
    HANDLERS.clear();
    Gate.reset();
    air = FakeAirtable.start();
    services = new TestServices().service("acct", air.account());
    engine = server();
    services.putInto(engine);
  }

  @AfterEach
  void down() {
    // not close(): it would drain, and a message a test leaves waiting holds that up for a minute
    engine.shutdown(ShutdownMode.SOFT, Duration.ZERO);
    air.close();
  }

  private Engine server() {
    Engine e =
        Engine.builder()
            .classPathNodeTypes(false)
            .nodeTypes(Cut.class, Manual.class, Collect.class, AirtableAccount.class)
            .configurationRepository(configurations)
            .inboxRepository(inboxes)
            .contextRepository(contexts)
            .serviceCredentials(services.credentials())
            .clock(clock)
            .build();
    e.start();
    return e;
  }

  private static Node node(String id, String type, String config) {
    return new Node(id, null, id, type, FakeAirtable.JSON.readTree(config.replace('\'', '"')), null, null);
  }

  private static Connection wire(String from, String output, String to) {
    return new Connection(from + "-" + output, new Connection.From(from, output), new Connection.To(to));
  }

  private void deploy(String config) {
    deploy(config, 1, "err");
  }

  /** @param errorsTo the node the error output goes to: "err", or "p" for a loop that tries again */
  private void deploy(String config, int workers, String errorsTo) {
    EngineSettings settings =
        new EngineSettings(null, 1, null, null, null, workers, null, null, null, null);
    String namespace = engine.configure().draft().configuration().namespaces().getFirst().id();
    engine
        .configure()
        .putFlow(
            new Flow(
                "f", namespace, "f", "",
                List.of(
                    node("m", "t-manual", "{}"),
                    new Node("p", null, "p", "airtable-cut", node("p", "airtable-cut", config).config(), settings, null),
                    node("got", "t-collect", "{}"),
                    node("err", "t-collect", "{}")),
                List.of(wire("m", "out", "p"), wire("p", "out", "got"), wire("p", "error", errorsTo)),
                List.of()));
    engine.configure().deploy("test");
  }

  private void send() {
    send(PAYLOAD);
  }

  private void send(String payload) {
    String namespace = engine.configure().draft().configuration().namespaces().getFirst().id();
    engine.operate().trigger(namespace, "m", FakeAirtable.JSON.readTree(payload), null, null);
  }

  /** Until a handler is in the engine's wait after a 429: a cut before it is another case. */
  private void awaitTheWait() throws InterruptedException {
    long end = System.nanoTime() + TimeUnit.SECONDS.toNanos(30);
    while (System.nanoTime() < end) {
      boolean told =
          engine.operate().log(new LogQuery(null, null, null, "p", null, 100, null)).stream()
              .anyMatch(l -> l.text().contains("then trying again"));
      if (told
          && HANDLERS.stream()
              .map(Thread::getState)
              .anyMatch(t -> t == Thread.State.WAITING || t == Thread.State.TIMED_WAITING)) {
        return;
      }
      Thread.sleep(5);
    }
    throw new AssertionError("The node never waited; error output: " + seen("err"));
  }

  private void stopAndStart() {
    engine.shutdown(ShutdownMode.SOFT, Duration.ZERO);
    engine = server();
  }

  private Map<String, JsonNode> kept() {
    return engine.operate().context(Context.Level.NODE, "p");
  }

  /** 25 records: three requests. */
  private static final String PAYLOAD =
      "{\"fields\":"
          + IntStream.range(0, 25).mapToObj(i -> "{\"Name\":\"r" + i + "\"}").collect(Collectors.joining(",", "[", "]"))
          + ",\"ids\":"
          + IntStream.range(0, 25).mapToObj(StoppedBetweenRequestsTest::id).collect(Collectors.joining("\",\"", "[\"", "\"]"))
          + ",\"changes\":"
          + IntStream.range(0, 25)
              .mapToObj(i -> "{\"id\":\"" + id(i) + "\",\"fields\":{\"Name\":\"n\"}}")
              .collect(Collectors.joining(",", "[", "]"))
          + "}";

  private static String id(int i) {
    return "recTESTRECORD%04d".formatted(i);
  }

  private static String config(String operation, String data) {
    return "{'account':'acct','base':'" + FakeAirtable.BASE + "','table':'Tasks','operation':'" + operation
        + "','data':'payload." + data + "'}";
  }

  private static final String CREATE = config("create records", "fields");
  private static final String DELETE = config("delete records", "ids");
  private static final String UPDATE = config("update records", "changes");

  private static FakeAirtable.Reply done(int records) {
    ObjectNode o = FakeAirtable.F.objectNode();
    var list = o.putArray("records");
    for (int i = 0; i < records; i++) {
      list.addObject().put("id", id(i)).put("deleted", true).putObject("fields");
    }
    return FakeAirtable.Reply.json(200, o);
  }

  /** The first two requests are done, the third is told to wait. */
  private void thirdRequestWaits() {
    air.failNext(done(10), done(10), FakeAirtable.Reply.rateLimit());
  }

  /** What a message handled again, or another one, gets for its three requests. */
  private void threeMoreAreDone() {
    Gate.reset(); // the 429 holds the whole base for its time: not what these tests are about
    air.failNext(done(10), done(10), done(5));
  }

  /** The requests that change something, as they arrived. */
  private int changes() {
    return air.requests("POST").size() + air.requests("PATCH").size() + air.requests("DELETE").size();
  }

  @ParameterizedTest(name = "{0}, cut by a {1}")
  @CsvSource({"created,deploy", "created,stop", "deleted,deploy", "deleted,stop"})
  void recordsSentInPartAreNotSentAgainAndTheErrorSaysWhichWere(String past, String cut) throws Exception {
    String config = past.equals("created") ? CREATE : DELETE;
    deploy(config);
    thirdRequestWaits();
    send();
    awaitTheWait();
    assertThat(changes()).isEqualTo(3);
    threeMoreAreDone();
    if (cut.equals("deploy")) {
      deploy(config.replace("}", ",'resultPath':'payload.other'}"));
    } else {
      stopAndStart();
    }
    Message err = seen("err").poll(30, TimeUnit.SECONDS);
    assertThat(err).as("the message leaves by the error output; sent on: " + seen("got")).isNotNull();
    assertThat(err.error().what())
        .isEqualTo(
            "The node was stopped or changed, or it crashed, while it sent the records: 20 of 25 "
                  + "records were " + past
                + ". Records 21 to 25 were not sent, and nothing was sent again. If the server was "
                  + "killed or the node crashed, more may have been sent than counted: look at the table "
                  + "first. To complete it, send only those records.");
    assertThat(changes()).as("nothing was sent again").isEqualTo(3);
    assertThat(seen("got")).isEmpty();
    assertThat(kept()).isEmpty();
  }

  @Test
  void oneRecordLeftIsSaidAsOne() throws Exception {
    deploy(CREATE);
    air.failNext(done(10), FakeAirtable.Reply.rateLimit());
    send(
        IntStream.range(0, 11).mapToObj(i -> "{\"Name\":\"r" + i + "\"}")
            .collect(Collectors.joining(",", "{\"fields\":[", "]}")));
    awaitTheWait();
    stopAndStart();
    Message err = seen("err").poll(30, TimeUnit.SECONDS);
    assertThat(err).isNotNull();
    assertThat(err.error().what())
        .endsWith(
            "10 of 11 records were created. Record 11 was not sent, and nothing was sent again. "
                  + "If the server was killed or the node crashed, more may have been sent than counted: "
                  + "look at the table first. To complete it, send only that record.");
  }

  @Test
  void anUpdateCutInTheMiddleIsMadeAgainFromTheStartAndCompleted() throws Exception {
    deploy(UPDATE);
    thirdRequestWaits();
    send();
    awaitTheWait();
    threeMoreAreDone();
    stopAndStart();
    assertThat(seen("got").poll(30, TimeUnit.SECONDS)).as("error output: " + seen("err")).isNotNull();
    assertThat(air.requests("PATCH")).hasSize(6);
  }

  @Test
  void aCrashBetweenTwoRequestsThatTheEngineRetriesSendsNothingAgain() throws Exception {
    java.util.function.LongSupplier clock = Gate.clock;
    AtomicInteger crashes = new AtomicInteger();
    // the gate is asked for its turn before each request: the third one's crashes the node, once
    Gate.clock =
        () -> {
          if (changes() == 2 && crashes.getAndIncrement() == 0) {
            throw new IllegalStateException("a crash between two requests");
          }
          return clock.getAsLong();
        };
    try {
      deploy(CREATE);
      threeMoreAreDone();
      send();
      Message err = seen("err").poll(30, TimeUnit.SECONDS);
      assertThat(err).as("sent on: " + seen("got")).isNotNull();
      assertThat(crashes.get()).as("the crash, and nothing asked for a turn after it").isEqualTo(1);
      assertThat(err.error().what()).contains("or it crashed").contains("20 of 25 records were created").contains("look at the table first");
      assertThat(changes()).as("nothing was sent again").isEqualTo(2);
      assertThat(kept()).isEmpty();
    } finally {
      Gate.clock = clock;
    }
  }

  /** Asks the engine, on the handler's own thread, until it refuses as the node is being stopped. */
  private static void untilTheStopHasBegun() {
    long end = System.nanoTime() + TimeUnit.SECONDS.toNanos(30);
    while (System.nanoTime() < end) {
      try {
        latestHost.take("no such message");
        Thread.sleep(5);
      } catch (WaitCancelled stopping) {
        return;
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
        return;
      }
    }
  }

  @Test
  void aStopThatCameBeforeTheWaitSendsNothingAgainAndTheNodeLogSaysHowMuchWasSent() throws Exception {
    java.util.function.LongSupplier clock = Gate.clock;
    AtomicInteger stops = new AtomicInteger();
    AtomicReference<Thread> stop = new AtomicReference<>();
    // as if the stop had come during the second request: it has begun when the third asks for its turn
    Gate.clock =
        () -> {
          if (changes() != 2 || stops.getAndIncrement() > 0) {
            return clock.getAsLong();
          }
          stop.set(Thread.ofVirtual().start(() -> deploy(CREATE.replace("}", ",'resultPath':'payload.other'}"))));
          untilTheStopHasBegun();
          return clock.getAsLong() - TimeUnit.SECONDS.toNanos(20); // the turn is yet to come: the node waits
        };
    try {
      deploy(CREATE);
      threeMoreAreDone();
      send();
      Message err = seen("err").poll(30, TimeUnit.SECONDS);
      assertThat(err).as("sent on: " + seen("got")).isNotNull();
      stop.get().join();
      assertThat(changes()).as("nothing was sent again").isEqualTo(2);
      assertThat(engine.operate().log(new LogQuery(null, null, null, "p", null, 100, null)))
          .anyMatch(l -> l.text().contains("20 of 25 records were created") && l.text().endsWith(" so far"));
    } finally {
      Gate.clock = clock;
    }
  }

  @Test
  void aFirstRequestThatWaitsIsMadeAfterAStopAsNothingWasSent() throws Exception {
    deploy(CREATE);
    air.failNext(FakeAirtable.Reply.rateLimit());
    send();
    awaitTheWait();
    threeMoreAreDone();
    stopAndStart();
    assertThat(seen("got").poll(30, TimeUnit.SECONDS)).as("error output: " + seen("err")).isNotNull();
    assertThat(changes()).as("the refused one and the three").isEqualTo(4);
  }

  @Test
  void aMessageALoopSendsBackAfterAResetIsSentAgainFromTheStart() throws Exception {
    // a reset leaves what was sent kept; the loop's delivery has a new id, so it is not taken for the cut one
    deploy(CREATE, 1, "p");
    thirdRequestWaits();
    send();
    awaitTheWait();
    threeMoreAreDone();
    engine.operate().perform("test", "p", "reset", null);
    assertThat(seen("got").poll(30, TimeUnit.SECONDS)).isNotNull();
    assertThat(changes()).as("three more, as the loop asked").isEqualTo(6);
  }

  @Test
  void theEndOfOneMessageLeavesWhatIsKeptOfAnother() throws Exception {
    deploy(CREATE, 2, "err");
    thirdRequestWaits();
    send();
    awaitTheWait();
    threeMoreAreDone();
    send();
    assertThat(seen("got").poll(30, TimeUnit.SECONDS)).as("the second message").isNotNull();
    assertThat(kept()).as("the first still waits").hasSize(1);
  }

  @Test
  void whatWasSentIsStillKnownAfterAStopOfMoreThanTheTimeItIsKept() throws Exception {
    deploy(CREATE);
    thirdRequestWaits();
    send();
    awaitTheWait();
    threeMoreAreDone();
    clock.pass(SentSoFar.KEPT.plusDays(1));
    stopAndStart();
    assertThat(seen("err").poll(30, TimeUnit.SECONDS)).isNotNull();
    assertThat(changes()).isEqualTo(3);
  }

  @Test
  void whatIsKeptOfAMessageThatNeverCameBackIsLetGoAfterTheTimeItIsKept() throws Exception {
    deploy(CREATE);
    thirdRequestWaits();
    send();
    awaitTheWait();
    engine.operate().perform("test", "p", "reset", null); // the message leaves by the error output
    assertThat(seen("err").poll(30, TimeUnit.SECONDS)).isNotNull();
    assertThat(kept()).hasSize(1);
    clock.pass(SentSoFar.KEPT.plusDays(1));
    threeMoreAreDone();
    send();
    assertThat(seen("got").poll(30, TimeUnit.SECONDS)).isNotNull();
    assertThat(kept()).isEmpty();
  }

  @Test
  void aRequestThatFailsLeavesNothingKept() {
    try (NodeHarness h =
        Rig.node(air, Map.of("operation", "create records", "table", "Tasks")).start()) {
      air.failNext(done(10), FakeAirtable.Reply.error(422, "INVALID_VALUE_FOR_COLUMN", "Bad value."));
      h.send(PAYLOAD);
      assertThat(h.nextError().error().what()).startsWith("10 of 25 records were created");
      assertThat(h.context(Context.Level.NODE)).isEmpty();
    }
  }

  @Test
  void aFullContextIsSaidAndAllRecordsAreSentAllTheSame() {
    try (NodeHarness h =
        Rig.node(air, Map.of("operation", "create records", "table", "Tasks")).contextBytes(1).start()) {
      threeMoreAreDone();
      h.send(PAYLOAD);
      assertThat(h.next("out").payload().path("airtable").path("count").asInt()).isEqualTo(25);
      assertThat(h.log()).anyMatch(l -> l.contains("could not be remembered"));
      assertThat(changes()).isEqualTo(3);
    }
  }
}
