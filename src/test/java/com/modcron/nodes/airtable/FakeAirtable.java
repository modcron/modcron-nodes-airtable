// SPDX-License-Identifier: Apache-2.0
package com.modcron.nodes.airtable;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.Deque;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicLong;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.JsonNodeFactory;
import tools.jackson.databind.node.ObjectNode;

/**
 * A stand-in for the Airtable web API: a local server that answers as Airtable documents it, with
 * the same shapes. It keeps tables of records with typed fields and answers:
 *
 * <ul>
 *   <li>{@code GET /v0/meta/whoami}, {@code GET /v0/meta/bases} (paged);
 *   <li>{@code GET /v0/{base}/{table}}: {@code pageSize}, {@code maxRecords}, {@code offset}, {@code
 *       view}, {@code filterByFormula} (a small subset of the formula language, and an error for the
 *       rest), {@code fields[]}, {@code sort[n][field|direction]}; the answer is {@code {records,
 *       offset?}}; a field with no value is left out, a checkbox that is off too;
 *   <li>{@code GET /v0/{base}/{table}/{record}}, {@code POST} (create, up to 10, {@code typecast}),
 *       {@code PATCH} (update, up to 10), {@code DELETE ?records[]=...} (up to 10), each request made
 *       or refused as a whole;
 *   <li>Airtable's errors: 401 AUTHENTICATION_REQUIRED, 403 INVALID_PERMISSIONS_OR_MODEL_NOT_FOUND,
 *       404 NOT_FOUND, 422 with the type for the reason, 429 RATE_LIMIT_REACHED when a base is asked
 *       more than 5 times in a second (and for 30 s after, as Airtable does), 413, 5xx.
 * </ul>
 *
 * A table may have a Last modified time field: set by the stand-in, to the millisecond, from its
 * own clock, which a test moves with {@link #at}. The real Airtable is never called.
 */
final class FakeAirtable implements AutoCloseable {
  /** A token of the shape Airtable gives; not a real one (built here, so no scanner takes it for one). */
  static final String TOKEN = "pat" + "TESTNOTREAL000" + "." + "0123456789abcdef".repeat(4);

  /** What of the token is secret: the part after the dot. */
  static final String KEY = TOKEN.substring(TOKEN.indexOf('.') + 1);

  static final String BASE = "appTESTBASE00001";
  static final String BASE_NAME = "Test base";
  static final String OTHER_BASE = "appTESTBASE00002";
  static final JsonNodeFactory F = JsonNodeFactory.instance;
  static final JsonMapper JSON = JsonMapper.builder().build();

  /** One request as the stand-in saw it. */
  record Seen(String method, String path, String query, String body, long nanos) {
    /** The decoded values of a query parameter, in order. */
    List<String> all(String name) {
      return params(query).stream().filter(p -> p[0].equals(name)).map(p -> p[1]).toList();
    }

    String q(String name) {
      List<String> a = all(name);
      return a.isEmpty() ? null : a.getFirst();
    }

    JsonNode json() {
      return JSON.readTree(body);
    }
  }

  /** What the stand-in answers: a status and a body, or a dropped connection. */
  record Reply(int status, String body, boolean drop, Map<String, String> headers) {
    static Reply json(int status, JsonNode body) {
      return new Reply(status, body.toString(), false, Map.of());
    }

    static Reply dropped() {
      return new Reply(0, "", true, Map.of());
    }

    static Reply error(int status, String type, String message) {
      ObjectNode e = F.objectNode();
      e.putObject("error").put("type", type).put("message", message);
      return json(status, e);
    }

    static Reply rateLimit() {
      return error(429, "RATE_LIMIT_REACHED", "Rate limit reached. Slow down.");
    }
  }

  // ---------------------------------------------------------------- the data

  /** A field of a table. */
  record FieldDef(String name, String type, List<String> options) {
    boolean computed() {
      return Set.of("formula", "createdTime", "lastModifiedTime", "autoNumber", "count", "rollup", "lookup")
          .contains(type);
    }
  }

  static final class Rec {
    final String id;
    final Instant created;
    final ObjectNode fields = F.objectNode();
    volatile boolean hidden;

    Rec(String id, Instant created) {
      this.id = id;
      this.created = created;
    }
  }

  static final class Table {
    final String id;
    final String name;
    final Map<String, FieldDef> fields = new LinkedHashMap<>();
    final Map<String, Rec> records = new LinkedHashMap<>();
    String modifiedField;

    Table(String id, String name) {
      this.id = id;
      this.name = name;
    }
  }

  final Map<String, Table> tables = new LinkedHashMap<>(); // by id and by name
  final List<Seen> seen = new java.util.concurrent.CopyOnWriteArrayList<>();
  private final Deque<Reply> faults = new ArrayDeque<>();
  private final Map<String, Deque<Long>> recent = new HashMap<>();
  private final Map<String, Long> blockedUntil = new HashMap<>();
  private final AtomicLong ids = new AtomicLong(1000);
  private volatile Instant clock = Instant.parse("2026-12-08T10:00:00.000Z");
  private final HttpServer server;

  /** How long a base is blocked after its rate limit was passed (30 s as Airtable says). */
  volatile long penaltyMillis = 30_000;

  /** The clock that stamps each request: a test that moves the gate's clock by hand moves this one too. */
  volatile java.util.function.LongSupplier arrival = System::nanoTime;

  /** Whether the stand-in enforces the rate limit (a test of the limit counts instead). */
  volatile boolean enforceRate = true;

  /** The token this Airtable accepts: a test that changes the service's token changes it too. */
  volatile String accepted = TOKEN;

  /** The Authorization header of every request, in order. */
  final java.util.List<String> auths = new java.util.concurrent.CopyOnWriteArrayList<>();

  /** Whether the formula compares times to the second, as a coarse Airtable might. */
  volatile boolean timesToTheSecond = true;

  /** The bases the token sees, for the meta API: id to name. */
  final Map<String, String> bases = new LinkedHashMap<>(Map.of(BASE, BASE_NAME));

  private FakeAirtable() throws IOException {
    server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 100);
    server.setExecutor(Executors.newVirtualThreadPerTaskExecutor());
    server.createContext("/", this::serve);
    server.start();
  }

  static FakeAirtable start() throws IOException {
    return new FakeAirtable();
  }

  /** The API server's address: the stand-in's. */
  String base() {
    return "http://127.0.0.1:" + server.getAddress().getPort();
  }

  AirtableAccount account() {
    return new AirtableAccount(TOKEN, base());
  }

  // ---------------------------------------------------------------- building the data

  /** A table with these fields: name/type pairs ("Name", "singleLineText", ...). */
  Table table(String name, String... fieldsAndTypes) {
    Table t = new Table("tbl" + String.format("%014d", ids.incrementAndGet()), name);
    for (int i = 0; i < fieldsAndTypes.length; i += 2) {
      field(t, fieldsAndTypes[i], fieldsAndTypes[i + 1]);
    }
    tables.put(t.id, t);
    tables.put(t.name, t);
    return t;
  }

  FieldDef field(Table t, String name, String type, String... options) {
    FieldDef f = new FieldDef(name, type, List.of(options));
    t.fields.put(name, f);
    if (type.equals("lastModifiedTime")) {
      t.modifiedField = name;
    }
    return f;
  }

  /** The stand-in's clock: what a record made or changed now is stamped with. */
  synchronized void at(String instant) {
    clock = Instant.parse(instant);
  }

  synchronized Instant now() {
    return clock;
  }

  synchronized void tick(long millis) {
    clock = clock.plusMillis(millis);
  }

  /** Adds a record now, as a person does in Airtable. */
  synchronized Rec add(Table t, JsonNode fields) {
    Rec r = new Rec("rec" + String.format("%014d", ids.incrementAndGet()), clock);
    store(t, r, fields, true);
    t.records.put(r.id, r);
    stamp(t, r);
    return r;
  }

  /** Changes a record now. */
  synchronized void change(Table t, String id, JsonNode fields) {
    Rec r = t.records.get(id);
    store(t, r, fields, true);
    stamp(t, r);
  }

  private void stamp(Table t, Rec r) {
    if (t.modifiedField != null) {
      r.fields.put(t.modifiedField, TIME.format(clock));
    }
  }

  static final java.time.format.DateTimeFormatter TIME =
      java.time.format.DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'")
          .withZone(java.time.ZoneOffset.UTC);

  /** Called after each list of records is answered (a test changes records while a poll pages on). */
  volatile java.util.function.Consumer<Seen> afterList = x -> {};

  /** The next requests are answered with these, in order, before anything else. */
  synchronized void failNext(Reply... replies) {
    faults.addAll(List.of(replies));
  }

  List<Seen> requests(String method) {
    return seen.stream().filter(s -> s.method().equals(method)).toList();
  }

  /** The most requests to any base in any one second, by the times they arrived. */
  int mostInASecond() {
    List<Long> times = seen.stream().filter(s -> s.path().startsWith("/v0/app")).map(Seen::nanos).sorted().toList();
    int most = 0;
    for (int i = 0; i < times.size(); i++) {
      int n = 0;
      for (int j = i; j < times.size() && times.get(j) - times.get(i) < 1_000_000_000L; j++) {
        n++;
      }
      most = Math.max(most, n);
    }
    return most;
  }

  // ---------------------------------------------------------------- the server

  private void serve(HttpExchange x) throws IOException {
    byte[] body = x.getRequestBody().readAllBytes();
    Seen s =
        new Seen(
            x.getRequestMethod(),
            x.getRequestURI().getRawPath(),
            x.getRequestURI().getRawQuery() == null ? "" : x.getRequestURI().getRawQuery(),
            new String(body, StandardCharsets.UTF_8),
            arrival.getAsLong());
    seen.add(s);
    String auth = x.getRequestHeaders().getFirst("Authorization");
    auths.add(auth);
    Reply r;
    try {
      r = handle(s, auth);
    } catch (RuntimeException e) {
      r = Reply.error(500, "SERVER_ERROR", "The stand-in failed: " + e);
    }
    if (r.drop()) {
      x.close();
      return;
    }
    x.getResponseHeaders().add("Content-Type", "application/json; charset=utf-8");
    r.headers().forEach((k, v) -> x.getResponseHeaders().add(k, v));
    byte[] out = r.body().getBytes(StandardCharsets.UTF_8);
    x.sendResponseHeaders(r.status(), out.length == 0 ? -1 : out.length);
    try (var o = x.getResponseBody()) {
      o.write(out);
    } catch (IOException gone) {
      // the caller stopped reading
    }
  }

  /** The stand-in's answer to one request (also used by tests that run it on another server). */
  synchronized Reply handle(Seen s, String auth) {
    if (!faults.isEmpty() && !s.path().startsWith("/v0/meta/")) {
      return faults.poll();
    }
    if (!("Bearer " + accepted).equals(auth)) {
      return Reply.error(401, "AUTHENTICATION_REQUIRED", "Authentication required");
    }
    String[] p = s.path().substring(1).split("/");
    if (p.length < 2 || !p[0].equals("v0")) {
      return Reply.json(404, F.objectNode().put("error", "NOT_FOUND"));
    }
    if (p[1].equals("meta")) {
      return meta(p, s);
    }
    String base = p[1];
    if (!bases.containsKey(base) && !base.equals(OTHER_BASE)) {
      return Reply.error(
          403,
          "INVALID_PERMISSIONS_OR_MODEL_NOT_FOUND",
          "Invalid permissions, or the requested model was not found. Check that both your user and your"
              + " token have the required permissions, and that the model names and/or ids are correct.");
    }
    long nowNanos = s.nanos();
    if (enforceRate) {
      Long until = blockedUntil.get(base);
      if (until != null && nowNanos < until) {
        return Reply.rateLimit();
      }
      Deque<Long> q = recent.computeIfAbsent(base, b -> new ArrayDeque<>());
      while (!q.isEmpty() && nowNanos - q.peekFirst() >= 1_000_000_000L) {
        q.pollFirst();
      }
      if (q.size() >= 5) {
        blockedUntil.put(base, nowNanos + penaltyMillis * 1_000_000L);
        return Reply.rateLimit();
      }
      q.addLast(nowNanos);
    }
    if (p.length < 3) {
      return Reply.json(404, F.objectNode().put("error", "NOT_FOUND"));
    }
    String name = URLDecoder.decode(p[2], StandardCharsets.UTF_8);
    Table t = tables.get(name);
    if (t == null || base.equals(OTHER_BASE)) {
      return Reply.error(404, "TABLE_NOT_FOUND", "Could not find table " + name + " in application " + base);
    }
    String m = s.method();
    if (p.length == 3) {
      return switch (m) {
        case "GET" -> {
          Reply r = list(t, s);
          afterList.accept(s);
          yield r;
        }
        case "POST" -> create(t, s);
        case "PATCH" -> update(t, s);
        case "DELETE" -> delete(t, s);
        default -> Reply.json(404, F.objectNode().put("error", "NOT_FOUND"));
      };
    }
    if (p.length == 4 && m.equals("GET")) {
      Rec r = t.records.get(p[3]);
      return r == null || r.hidden
          ? Reply.json(404, F.objectNode().put("error", "NOT_FOUND"))
          : Reply.json(200, view(t, r, null));
    }
    return Reply.json(404, F.objectNode().put("error", "NOT_FOUND"));
  }

  private Reply meta(String[] p, Seen s) {
    if (p.length == 3 && p[2].equals("whoami")) {
      ObjectNode o = F.objectNode().put("id", "usrTESTUSER000001");
      o.putArray("scopes").add("data.records:read").add("data.records:write").add("schema.bases:read");
      return Reply.json(200, o);
    }
    if (p.length == 3 && p[2].equals("bases")) {
      int from = s.q("offset") == null ? 0 : Integer.parseInt(s.q("offset"));
      List<Map.Entry<String, String>> all = new ArrayList<>(bases.entrySet());
      ObjectNode o = F.objectNode();
      ArrayNode a = o.putArray("bases");
      int end = Math.min(all.size(), from + 2); // two a page: the paging is seen
      for (int i = from; i < end; i++) {
        a.addObject().put("id", all.get(i).getKey()).put("name", all.get(i).getValue()).put("permissionLevel", "create");
      }
      if (end < all.size()) {
        o.put("offset", Integer.toString(end));
      }
      return Reply.json(200, o);
    }
    return Reply.json(404, F.objectNode().put("error", "NOT_FOUND"));
  }

  // ---------------------------------------------------------------- records

  private ObjectNode view(Table t, Rec r, List<String> only) {
    ObjectNode o = F.objectNode();
    o.put("id", r.id);
    o.put("createdTime", TIME.format(r.created));
    ObjectNode f = o.putObject("fields");
    r.fields.properties().forEach(e -> {
      if (only == null || only.contains(e.getKey())) {
        f.set(e.getKey(), e.getValue());
      }
    });
    return o;
  }

  private Reply list(Table t, Seen s) {
    int pageSize = s.q("pageSize") == null ? 100 : Integer.parseInt(s.q("pageSize"));
    if (pageSize < 1 || pageSize > 100) {
      return Reply.error(422, "INVALID_REQUEST_UNKNOWN", "Invalid request: parameter validation failed. pageSize must be 1 to 100.");
    }
    int max = s.q("maxRecords") == null ? Integer.MAX_VALUE : Integer.parseInt(s.q("maxRecords"));
    if (s.q("view") != null && !s.q("view").equals("Grid view") && !s.q("view").startsWith("viw")) {
      return Reply.error(422, "VIEW_NAME_NOT_FOUND", "View \"" + s.q("view") + "\" not found");
    }
    List<Rec> rows = new ArrayList<>();
    for (Rec r : t.records.values()) {
      if (r.hidden) {
        continue;
      }
      if (s.q("filterByFormula") != null) {
        try {
          if (!new Formula(t, r, s.q("filterByFormula"), timesToTheSecond).truth()) {
            continue;
          }
        } catch (IllegalArgumentException e) {
          return Reply.error(422, "INVALID_FILTER_BY_FORMULA", "The formula for filtering records is invalid: " + e.getMessage());
        }
      }
      rows.add(r);
    }
    List<String> sortFields = s.all("sort[0][field]");
    List<Comparator<Rec>> sorts = new ArrayList<>();
    for (int i = 0; ; i++) {
      String f = s.q("sort[" + i + "][field]");
      if (f == null) {
        break;
      }
      if (!t.fields.containsKey(f)) {
        return Reply.error(422, "UNKNOWN_FIELD_NAME", "Unknown field name: \"" + f + "\"");
      }
      boolean desc = "desc".equals(s.q("sort[" + i + "][direction]"));
      Comparator<Rec> c = Comparator.comparing(r -> sortKey(r, f), Comparator.nullsLast(Comparator.naturalOrder()));
      sorts.add(desc ? Comparator.comparing((Rec r) -> sortKey(r, f), Comparator.nullsLast(Comparator.<String>reverseOrder())) : c);
    }
    if (sortFields.isEmpty() == false) {
      Comparator<Rec> all = sorts.getFirst();
      for (int i = 1; i < sorts.size(); i++) {
        all = all.thenComparing(sorts.get(i));
      }
      rows.sort(all);
    }
    int from = s.q("offset") == null ? 0 : Integer.parseInt(s.q("offset").replaceFirst("^itr", ""));
    List<String> only = s.all("fields[]").isEmpty() ? null : s.all("fields[]");
    ObjectNode o = F.objectNode();
    ArrayNode a = o.putArray("records");
    int end = Math.min(rows.size(), Math.min(from + pageSize, max));
    for (int i = from; i < end; i++) {
      a.add(view(t, rows.get(i), only));
    }
    if (end < rows.size() && end < max) {
      o.put("offset", "itr" + end);
    }
    return Reply.json(200, o);
  }

  private static String sortKey(Rec r, String field) {
    JsonNode v = r.fields.get(field);
    if (v == null || v.isNull()) {
      return null;
    }
    return v.isNumber() ? String.format("%020.4f", v.asDouble()) : v.asString();
  }

  private Reply create(Table t, Seen s) {
    JsonNode b = s.json();
    List<JsonNode> specs = new ArrayList<>();
    if (b.has("records")) {
      b.path("records").forEach(specs::add);
    } else if (b.has("fields")) {
      specs.add(b);
    }
    if (specs.isEmpty() || specs.size() > 10) {
      return Reply.error(422, "INVALID_REQUEST_BODY", "Invalid request: can contain at most 10 records, and at least one.");
    }
    boolean typecast = b.path("typecast").asBoolean(false);
    List<Rec> made = new ArrayList<>();
    for (JsonNode spec : specs) {
      Rec r = new Rec("rec" + String.format("%014d", ids.incrementAndGet()), clock);
      Reply bad = tryStore(t, r, spec.path("fields"), typecast, false);
      if (bad != null) {
        return bad; // nothing of this request is made
      }
      made.add(r);
    }
    ArrayNode out = F.arrayNode();
    for (Rec r : made) {
      t.records.put(r.id, r);
      stamp(t, r);
      out.add(view(t, r, null));
    }
    return Reply.json(200, b.has("records") ? F.objectNode().<ObjectNode>set("records", out) : (ObjectNode) out.get(0));
  }

  private Reply update(Table t, Seen s) {
    JsonNode b = s.json();
    List<JsonNode> specs = new ArrayList<>();
    if (b.has("records")) {
      b.path("records").forEach(specs::add);
    }
    if (specs.isEmpty() || specs.size() > 10) {
      return Reply.error(422, "INVALID_REQUEST_BODY", "Invalid request: can contain at most 10 records, and at least one.");
    }
    boolean typecast = b.path("typecast").asBoolean(false);
    List<Rec> done = new ArrayList<>();
    Map<Rec, ObjectNode> staged = new LinkedHashMap<>();
    for (JsonNode spec : specs) {
      Rec r = t.records.get(spec.path("id").asString(""));
      if (r == null) {
        return Reply.error(422, "ROW_DOES_NOT_EXIST", "Rec ID " + spec.path("id").asString("") + " does not exist");
      }
      ObjectNode copy = (ObjectNode) JSON.readTree(r.fields.toString());
      Rec probe = new Rec(r.id, r.created);
      probe.fields.setAll(copy);
      Reply bad = tryStore(t, probe, spec.path("fields"), typecast, true);
      if (bad != null) {
        return bad;
      }
      staged.put(r, probe.fields);
    }
    ArrayNode out = F.arrayNode();
    for (var e : staged.entrySet()) {
      e.getKey().fields.removeAll();
      e.getKey().fields.setAll(e.getValue());
      stamp(t, e.getKey());
      done.add(e.getKey());
      out.add(view(t, e.getKey(), null));
    }
    return Reply.json(200, F.objectNode().<ObjectNode>set("records", out));
  }

  private Reply delete(Table t, Seen s) {
    List<String> idsToGo = s.all("records[]");
    if (idsToGo.isEmpty() || idsToGo.size() > 10) {
      return Reply.error(422, "INVALID_REQUEST_UNKNOWN", "Invalid request: parameter validation failed. Check your request data.");
    }
    for (String id : idsToGo) {
      if (!t.records.containsKey(id)) {
        return Reply.error(404, "NOT_FOUND", "Rec ID " + id + " does not exist");
      }
    }
    ArrayNode out = F.arrayNode();
    for (String id : idsToGo) {
      t.records.remove(id);
      out.addObject().put("id", id).put("deleted", true);
    }
    return Reply.json(200, F.objectNode().<ObjectNode>set("records", out));
  }

  /** Stores the fields in the record; a refusal as Airtable words it, or null. */
  private Reply tryStore(Table t, Rec r, JsonNode fields, boolean typecast, boolean patch) {
    List<String> newChoices = new ArrayList<>();
    for (var e : fields.properties()) {
      FieldDef d = t.fields.get(e.getKey());
      if (d == null) {
        return Reply.error(422, "UNKNOWN_FIELD_NAME", "Unknown field name: \"" + e.getKey() + "\"");
      }
      if (d.computed()) {
        return Reply.error(422, "INVALID_VALUE_FOR_COLUMN", "Field \"" + d.name() + "\" cannot accept a value because the field is computed");
      }
      JsonNode v;
      try {
        v = coerce(d, e.getValue(), typecast);
      } catch (IllegalArgumentException bad) {
        String type = bad.getMessage().startsWith("choice:") ? "INVALID_MULTIPLE_CHOICE_OPTIONS" : "INVALID_VALUE_FOR_COLUMN";
        return Reply.error(
            422,
            type,
            type.equals("INVALID_MULTIPLE_CHOICE_OPTIONS")
                ? "Insufficient permissions to create new select option \"" + bad.getMessage().substring(7) + "\""
                : "Field \"" + d.name() + "\" cannot accept the provided value");
      }
      if (v == null) {
        r.fields.remove(d.name());
      } else {
        r.fields.set(d.name(), v);
      }
      if (typecast && d.type().endsWith("Select") || typecast && d.type().equals("multipleSelects")) {
        newChoices.add(d.name());
      }
    }
    return null;
  }

  private void store(Table t, Rec r, JsonNode fields, boolean typecast) {
    Reply bad = tryStore(t, r, fields, typecast, false);
    if (bad != null) {
      throw new IllegalArgumentException(bad.body());
    }
  }

  /** The value as the field keeps it, or null for an empty value; refuses what the type cannot hold. */
  private static JsonNode coerce(FieldDef d, JsonNode v, boolean typecast) {
    if (v == null || v.isNull() || (v.isString() && v.asString().isEmpty()) || (v.isArray() && v.isEmpty())
        || (v.isBoolean() && !v.asBoolean() && d.type().equals("checkbox"))) {
      return null;
    }
    switch (d.type()) {
      case "singleLineText", "multilineText", "richText", "url", "email", "phoneNumber" -> {
        if (v.isString()) {
          return v;
        }
        if (typecast && (v.isNumber() || v.isBoolean())) {
          return F.stringNode(v.asString());
        }
      }
      case "number", "currency", "percent", "rating", "duration" -> {
        if (v.isNumber()) {
          return v;
        }
        if (typecast && v.isString()) {
          try {
            return F.numberNode(new java.math.BigDecimal(v.asString().replace(",", "").strip()));
          } catch (NumberFormatException no) {
            // refused below
          }
        }
      }
      case "checkbox" -> {
        if (v.isBoolean()) {
          return v;
        }
      }
      case "date" -> {
        if (v.isString() && v.asString().matches("\\d{4}-\\d{2}-\\d{2}")) {
          return v;
        }
      }
      case "dateTime" -> {
        if (v.isString()) {
          try {
            Instant.parse(v.asString());
            return v;
          } catch (RuntimeException no) {
            // refused below
          }
        }
      }
      case "singleSelect" -> {
        if (v.isString()) {
          if (d.options().contains(v.asString()) || typecast) {
            return v;
          }
          throw new IllegalArgumentException("choice:" + v.asString());
        }
      }
      case "multipleSelects" -> {
        if (v.isArray() && v.valueStream().allMatch(JsonNode::isString)) {
          for (JsonNode c : v) {
            if (!d.options().contains(c.asString()) && !typecast) {
              throw new IllegalArgumentException("choice:" + c.asString());
            }
          }
          return v;
        }
      }
      case "multipleRecordLinks" -> {
        if (v.isArray() && v.valueStream().allMatch(x -> x.isString() && x.asString().startsWith("rec"))) {
          return v;
        }
      }
      case "multipleAttachments" -> {
        if (v.isArray() && v.valueStream().allMatch(x -> x.isObject() && (x.has("url") || x.has("id")))) {
          ArrayNode out = F.arrayNode();
          for (JsonNode x : v) {
            ObjectNode a = (ObjectNode) x.deepCopy();
            if (!a.has("id")) {
              a.put("id", "att" + a.path("url").asString("").hashCode());
            }
            out.add(a);
          }
          return out;
        }
      }
      case "singleCollaborator" -> {
        if (v.isObject() && (v.has("id") || v.has("email"))) {
          ObjectNode u = F.objectNode();
          u.put("id", v.path("id").asString("usrTESTUSER000001"));
          u.put("email", v.path("email").asString("ada@example.com"));
          u.put("name", v.path("name").asString("Ada"));
          return u;
        }
      }
      default -> {
        return v;
      }
    }
    throw new IllegalArgumentException("value");
  }

  // ---------------------------------------------------------------- filterByFormula

  /** A small subset of Airtable's formula language: enough for what the nodes and the tests send. */
  private static final class Formula {
    final Table t;
    final Rec r;
    final String s;
    final boolean seconds;
    int i;

    Formula(Table t, Rec r, String s, boolean seconds) {
      this.t = t;
      this.r = r;
      this.s = s;
      this.seconds = seconds;
    }

    boolean truth() {
      i = 0;
      Object v = expr();
      ws();
      if (i != s.length()) {
        throw new IllegalArgumentException("Invalid formula. Please check your formula text.");
      }
      return v instanceof Boolean b ? b : v != null && !v.equals("") && !Integer.valueOf(0).equals(v);
    }

    void ws() {
      while (i < s.length() && Character.isWhitespace(s.charAt(i))) {
        i++;
      }
    }

    Object expr() {
      ws();
      Object left = atom();
      ws();
      for (String op : new String[] {"!=", "=", ">=", "<=", ">", "<"}) {
        if (s.startsWith(op, i)) {
          i += op.length();
          Object right = atom();
          return compare(op, left, right);
        }
      }
      return left;
    }

    Object atom() {
      ws();
      if (i >= s.length()) {
        throw new IllegalArgumentException("Invalid formula. Please check your formula text.");
      }
      char c = s.charAt(i);
      if (c == '(') {
        i++;
        Object v = expr();
        ws();
        expect(')');
        return v;
      }
      if (c == '{') {
        StringBuilder name = new StringBuilder();
        i++;
        while (i < s.length() && s.charAt(i) != '}') {
          if (s.charAt(i) == '\\' && i + 1 < s.length()) {
            i++;
          }
          name.append(s.charAt(i++));
        }
        expect('}');
        if (!t.fields.containsKey(name.toString())) {
          throw new IllegalArgumentException("Unknown field names: " + name.toString().toLowerCase());
        }
        JsonNode v = r.fields.get(name.toString());
        return v == null ? null : v.isNumber() ? (Object) v.decimalValue() : v.isBoolean() ? (Object) v.asBoolean() : v.asString();
      }
      if (c == '\'' || c == '"') {
        int end = s.indexOf(c, i + 1);
        if (end < 0) {
          throw new IllegalArgumentException("Invalid formula. Please check your formula text.");
        }
        String lit = s.substring(i + 1, end);
        i = end + 1;
        return lit;
      }
      if (Character.isDigit(c) || c == '-') {
        int start = i++;
        while (i < s.length() && (Character.isDigit(s.charAt(i)) || s.charAt(i) == '.')) {
          i++;
        }
        return new java.math.BigDecimal(s.substring(start, i));
      }
      int start = i;
      while (i < s.length() && (Character.isLetter(s.charAt(i)) || s.charAt(i) == '_')) {
        i++;
      }
      String fn = s.substring(start, i).toUpperCase();
      ws();
      if (fn.isEmpty() || i >= s.length() || s.charAt(i) != '(') {
        throw new IllegalArgumentException("Invalid formula. Please check your formula text.");
      }
      i++;
      List<Object> args = new ArrayList<>();
      ws();
      if (s.charAt(i) == ')') {
        i++;
      } else {
        while (true) {
          args.add(expr());
          ws();
          if (i < s.length() && s.charAt(i) == ',') {
            i++;
            continue;
          }
          expect(')');
          break;
        }
      }
      return call(fn, args);
    }

    void expect(char c) {
      if (i >= s.length() || s.charAt(i) != c) {
        throw new IllegalArgumentException("Invalid formula. Please check your formula text.");
      }
      i++;
    }

    Object call(String fn, List<Object> a) {
      switch (fn) {
        case "NOT" -> {
          return !bool(a.getFirst());
        }
        case "AND" -> {
          return a.stream().allMatch(Formula::bool);
        }
        case "OR" -> {
          return a.stream().anyMatch(Formula::bool);
        }
        case "IS_BEFORE", "IS_AFTER" -> {
          Instant x = time(a.get(0));
          Instant y = time(a.get(1));
          if (x == null || y == null) {
            return false;
          }
          if (seconds) {
            x = x.truncatedTo(ChronoUnit.SECONDS);
            y = y.truncatedTo(ChronoUnit.SECONDS);
          }
          return fn.equals("IS_BEFORE") ? x.isBefore(y) : x.isAfter(y);
        }
        default -> throw new IllegalArgumentException("Invalid formula. Unknown function " + fn + ".");
      }
    }

    static boolean bool(Object o) {
      return o instanceof Boolean b ? b : o != null && !o.equals("");
    }

    static Instant time(Object o) {
      try {
        return o == null ? null : Instant.parse(o.toString());
      } catch (RuntimeException e) {
        return null;
      }
    }

    static Object compare(String op, Object l, Object r) {
      if (l instanceof java.math.BigDecimal x && r instanceof java.math.BigDecimal y) {
        int c = x.compareTo(y);
        return cmp(op, c);
      }
      String x = l == null ? "" : l.toString();
      String y = r == null ? "" : r.toString();
      return cmp(op, x.compareTo(y));
    }

    static boolean cmp(String op, int c) {
      return switch (op) {
        case "=" -> c == 0;
        case "!=" -> c != 0;
        case ">" -> c > 0;
        case "<" -> c < 0;
        case ">=" -> c >= 0;
        default -> c <= 0;
      };
    }
  }

  // ---------------------------------------------------------------- query parsing

  static List<String[]> params(String raw) {
    List<String[]> out = new ArrayList<>();
    if (raw == null || raw.isEmpty()) {
      return out;
    }
    for (String part : raw.split("&")) {
      int eq = part.indexOf('=');
      String n = eq < 0 ? part : part.substring(0, eq);
      String v = eq < 0 ? "" : part.substring(eq + 1);
      out.add(new String[] {URLDecoder.decode(n, StandardCharsets.UTF_8), URLDecoder.decode(v, StandardCharsets.UTF_8)});
    }
    return out;
  }

  @Override
  public void close() {
    server.stop(0);
  }
}
