// SPDX-License-Identifier: Apache-2.0
package com.modcron.nodes.airtable;

import com.modcron.kit.KitAnswer;
import com.modcron.kit.KitHttp;
import com.modcron.kit.KitRequest;
import com.modcron.kit.Sleeper;
import com.modcron.node.NodeError;
import com.modcron.node.NodeHost;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Pattern;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

/**
 * The Airtable web API for one account, through the kit's {@link KitHttp}, so the house rules hold:
 * a create or an update (a POST or a PATCH) is never sent again once it may have reached Airtable, a
 * 429 is waited out (30 s, as Airtable says) and tried again, answers are read under the node's
 * working memory, errors are in words ({@link Words}), and the token is blanked in every text. Every
 * failure is the kit's {@code CallFailed}, whose kind says what happened. On top of the kit, every
 * call to a base takes its turn at the base's {@link Gate}: Airtable allows 5 requests a second to
 * one base.
 */
final class AirtableApi implements AutoCloseable {

  /**
   * The most bytes of one answer that are read. Measured on a 512 MB server: a single answer up to
   * 75 MB was delivered 3 of 3; 60 MB leaves room for other work. The parser's working copy of a
   * long text is not counted, so a larger answer could end the server.
   */
  static final long ANSWER_STOP_BYTES = 60L * 1024 * 1024;
  /** The service's name in errors and log lines. */
  static final String SERVICE = "Airtable";

  /** The most records Airtable gives a page, and a call may create, update or delete. */
  static final int PAGE = 100;

  static final int BATCH = 10;

  /** The longest address Airtable takes. */
  static final int LONGEST_ADDRESS = 16_000;

  static final Pattern BASE_ID = Pattern.compile("app[A-Za-z0-9]{10,30}");
  static final Pattern TABLE_ID = Pattern.compile("tbl[A-Za-z0-9]{10,30}");
  static final Pattern RECORD_ID = Pattern.compile("rec[A-Za-z0-9]{8,30}");

  private final KitHttp http;
  private final AirtableAccount settings; // what it was made from: the token and the API server
  private final Map<String, String> bases = new ConcurrentHashMap<>(); // name -> id, once found

  private AirtableApi(KitHttp http, AirtableAccount settings) {
    this.http = http;
    this.settings = settings;
  }

  /**
   * The API of the account a node names.
   *
   * @param waits the waits a stop ends: a trigger's own, or null for the host's (a processing node's)
   * @throws NodeError in words if there is no such service, no token, or an unusable one
   */
  static AirtableApi of(NodeHost<?> host, String service, Sleeper waits) throws NodeError {
    return of(host, service, settings(host, service), waits, KitHttp.MAX_TRIES);
  }

  /** As above, with at most this many tries a call (1: each call is sent once, with no wait). */
  static AirtableApi of(NodeHost<?> host, String service, Sleeper waits, int tries)
      throws NodeError {
    return of(host, service, settings(host, service), waits, tries);
  }

  /**
   * The service's settings as they are now: the server fills in its secret fields at each call, so
   * a token changed in the server's encrypted secrets file (which restarts no node) is seen here at once.
   */
  static AirtableAccount settings(NodeHost<?> host, String service) throws NodeError {
    if (service == null || service.isBlank()) {
      throw new Unusable("Choose an Airtable account service");
    }
    AirtableAccount a = host.service(service, AirtableAccount.class);
    if (a == null) {
      throw new Unusable("There is no Airtable account service named '" + service + "'");
    }
    return a;
  }

  /** Whether this client was made from these settings (the same token and API server). */
  boolean uses(AirtableAccount now) {
    return settings.equals(now);
  }

  /**
   * This client if the service's settings are still the ones it was made from, else a new one made
   * from them (and this one closed): a token changed on a running service is used from the next
   * poll or message on, with no reset.
   */
  static AirtableApi current(AirtableApi now, NodeHost<?> host, String service, Sleeper waits)
      throws NodeError {
    AirtableAccount a = settings(host, service);
    if (now != null && now.uses(a)) {
      return now;
    }
    AirtableApi fresh = of(host, service, a, waits, KitHttp.MAX_TRIES);
    if (now != null) {
      now.close();
      host.log()
          .info(
              "The Airtable account service '" + service + "' changed: its new settings are used from now on");
    }
    return fresh;
  }

  private static AirtableApi of(
      NodeHost<?> host, String service, AirtableAccount a, Sleeper waits, int tries)
      throws NodeError {
    String token = a.token() == null ? "" : a.token().strip();
    if (token.isEmpty()) {
      throw new Unusable("The Airtable account service '" + service + "' has no personal access token");
    }
    if (token.startsWith("key") && !token.startsWith("pat")) {
      throw new Unusable(
          "The Airtable account service '"
              + service
              + "' holds an old API key (key...), which Airtable no longer accepts: make a personal"
              + " access token at airtable.com/create/tokens");
    }
    if (token.chars().anyMatch(c -> c <= ' ' || c == 127)) {
      // never the token itself, nor a part of it
      throw new Unusable(
          "The personal access token of the Airtable account service '"
              + service
              + "' has a space or a control character in it: paste the token alone");
    }
    KitHttp.Builder kit;
    try {
      kit = KitHttp.of(host, a.server());
    } catch (IllegalArgumentException e) {
      throw new Unusable(
          "The API server of the Airtable account service '" + service + "': " + e.getMessage());
    }
    kit.service(SERVICE)
        .secretHeader("Authorization", "Bearer " + token)
        .secret(token)
        .maxTries(tries)
        .retryAfterFrom(AirtableApi::retryAfter)
        .errorWords(Words::of)
        .answerCap(ANSWER_STOP_BYTES);
    if (waits != null) {
      kit.waits(waits);
    }
    Sleeper turn = waits != null ? waits : host::sleep;
    // every try of a call takes the base's turn, the first and each one sent again after a 429 or a
    // lost answer: Airtable counts the calls that arrive, not the calls that were meant
    kit.beforeTry(
        (request, attempt) -> {
          Gate gate = CALLING.get();
          if (gate != null) {
            gate.pass(turn);
          }
        });
    return new AirtableApi(kit.build(), a);
  }

  /** The gate of the call this thread is making, so a 429 answered to it holds the whole base. */
  private static final ThreadLocal<Gate> CALLING = new ThreadLocal<>();

  private static java.util.Optional<java.time.Duration> retryAfter(String answer) {
    java.util.Optional<java.time.Duration> wait = Words.retryAfter(answer);
    Gate g = CALLING.get();
    if (wait.isPresent() && g != null) {
      g.hold(wait.get());
    }
    return wait;
  }

  /** Whether the node is simulated: the client makes one try and never waits. */
  boolean simulating() {
    return http.simulating();
  }

  /** The text with the token blanked. */
  String scrub(String text) {
    return http.scrub(text);
  }

  // ---------------------------------------------------------------- addresses

  /** Percent-encodes a text for a path segment or a query part. */
  static String enc(String s) {
    return URLEncoder.encode(s, StandardCharsets.UTF_8).replace("+", "%20");
  }

  /** The path of a table: /v0/{base}/{table}, the table by id or name. */
  static String tablePath(String base, String table) throws NodeError {
    if (table == null || table.isBlank()) {
      throw new Unusable("There is no table: give its name or its id (tbl...)");
    }
    String t = table.strip();
    if (t.indexOf('/') >= 0 || t.indexOf('\\') >= 0) {
      throw new Unusable(
          "The table name '"
              + Support.cut(t, 60)
              + "' has a / or a \\ in it, which cannot be put in an address: use the table's id"
              + " (tbl..., in the base's API documentation) instead");
    }
    return "/v0/" + base + "/" + enc(t);
  }

  /** A record's path under its table; the id must be a record id (rec...). */
  static String recordPath(String base, String table, String record) throws NodeError {
    return tablePath(base, table) + "/" + recordId(record);
  }

  /** A record id, checked: letters and digits after rec. */
  static String recordId(String id) throws NodeError {
    String r = id == null ? "" : id.strip();
    if (!RECORD_ID.matcher(r).matches()) {
      throw new NodeError(
          "'"
              + Support.cut(r, 40)
              + "' is not a record id (an Airtable record id is rec followed by letters and digits)");
    }
    return r;
  }

  /** "?a=b&c=d" from names and values, encoded; empty for none. */
  static String query(List<String[]> params) throws NodeError {
    StringBuilder q = new StringBuilder();
    for (String[] p : params) {
      q.append(q.length() == 0 ? '?' : '&').append(enc(p[0])).append('=').append(enc(p[1]));
    }
    if (q.length() > LONGEST_ADDRESS - 200) {
      throw new Unusable(
          "The request's address would be over "
              + (LONGEST_ADDRESS - 200)
              + " characters (Airtable takes at most "
              + LONGEST_ADDRESS
              + "): shorten the filter formula, or ask for fewer fields");
    }
    return q.toString();
  }

  // ---------------------------------------------------------------- the base

  /**
   * The id of a base given by id or by name. A name is looked up with Airtable's list of bases (the
   * token needs the scope schema.bases:read) and must be exactly one base's.
   */
  String baseId(String idOrName) throws NodeError {
    if (idOrName == null || idOrName.isBlank()) {
      throw new Unusable("There is no base: give its id (app...) or its name");
    }
    String b = idOrName.strip();
    if (BASE_ID.matcher(b).matches()) {
      return b;
    }
    String known = bases.get(b);
    if (known != null) {
      return known;
    }
    List<String> ids = new ArrayList<>();
    List<String> names = new ArrayList<>();
    String offset = null;
    do {
      List<String[]> params = new ArrayList<>();
      if (offset != null) {
        params.add(new String[] {"offset", offset});
      }
      JsonNode page = call(KitRequest.get("/v0/meta/bases" + query(params)), null);
      for (JsonNode base : page.path("bases")) {
        String name = base.path("name").asString("");
        names.add(name);
        if (name.equals(b)) {
          ids.add(base.path("id").asString());
        }
      }
      offset = page.path("offset").asString(null);
    } while (offset != null);
    if (ids.size() == 1) {
      bases.put(b, ids.getFirst());
      return ids.getFirst();
    }
    if (ids.size() > 1) {
      throw new Unusable(
          "More than one base is named '"
              + Support.cut(b, 60)
              + "' ("
              + ids.size()
              + " of them): give the base's id (app...) instead");
    }
    String some = String.join(", ", names.stream().limit(10).map(n -> "'" + Support.cut(n, 40) + "'").toList());
    throw new Unusable(
        "The token sees no base named '"
            + Support.cut(b, 60)
            + "'"
            + (names.isEmpty()
                ? " (it sees no base at all: give the token access to the base when making it)"
                : " (it sees " + Support.count(names.size(), "base") + ": " + some + (names.size() > 10 ? ", ..." : "") + ")")
            + ". Check the name, or give the base's id (app...)");
  }

  /** Airtable's account check: who the token belongs to (needs no scope). */
  JsonNode whoami() throws NodeError {
    return call(KitRequest.get("/v0/meta/whoami"), null);
  }

  // ---------------------------------------------------------------- records

  /** One page of records: {records: [...], offset?}. */
  JsonNode list(String base, String table, List<String[]> params) throws NodeError {
    return list(base, table, params, false);
  }

  /** As above; {@code holding}: the caller holds the records it has gathered, so the read never waits for working memory. */
  JsonNode list(String base, String table, List<String[]> params, boolean holding) throws NodeError {
    KitRequest r = KitRequest.get(tablePath(base, table) + query(params));
    if (holding) {
      r.holding();
    }
    return call(r, base);
  }

  /**
   * One page of a list, asking for fewer records at a time when the answer is over the answer cap
   * (records with long text or many attachments): {@code size[0]} is the page size, and is halved.
   *
   * @param fixed the query without the page size and the offset
   */
  JsonNode listPage(String base, String table, List<String[]> fixed, String offset, int[] size)
      throws NodeError {
    return listPage(base, table, fixed, offset, size, false);
  }

  /**
   * As above; {@code holding}: the caller holds the records gathered so far, so the read never waits
   * for working memory (two lists each holding records and waiting for the other's would stall for
   * the whole time limit): when there is no room it is asked again for half as many, and at one
   * record the server's refusal ({@code Overloaded}) is the caller's to put in words.
   */
  JsonNode listPage(
      String base, String table, List<String[]> fixed, String offset, int[] size, boolean holding)
      throws NodeError {
    while (true) {
      List<String[]> params = new ArrayList<>(fixed);
      params.add(new String[] {"pageSize", Integer.toString(size[0])});
      if (offset != null) {
        params.add(new String[] {"offset", offset});
      }
      try {
        return list(base, table, params, holding);
      } catch (com.modcron.node.Overloaded busy) {
        if (!holding || size[0] <= 1) {
          throw busy;
        }
        size[0] = Math.max(1, size[0] / 2);
      } catch (com.modcron.kit.CallFailed f) {
        if (f.kind() != com.modcron.kit.CallFailed.Kind.TOO_LARGE) {
          throw f;
        }
        if (size[0] <= 1) {
          throw new Unusable(
              "A single record cannot be read. " + f.getMessage()
                  + ". Ask for fewer fields (a record's long texts and attachments make it large).",
              f);
        }
        size[0] = Math.max(1, size[0] / 2);
      }
    }
  }

  /** One record. */
  JsonNode get(String base, String table, String record) throws NodeError {
    return call(KitRequest.get(recordPath(base, table, record)), base);
  }

  /** Creates the records in the body (a POST, never repeated once it may have been received). */
  JsonNode create(String base, String table, ObjectNode body) throws NodeError {
    return call(KitRequest.post(tablePath(base, table)).json(body), base);
  }

  /** Updates the fields given of the records in the body (a PATCH, never repeated). */
  JsonNode update(String base, String table, ObjectNode body) throws NodeError {
    return call(KitRequest.patch(tablePath(base, table)).json(body), base);
  }

  /** Deletes records by id (a DELETE: not sent again once it may have arrived, as a second delete would answer "not found"). */
  JsonNode delete(String base, String table, List<String> ids) throws NodeError {
    List<String[]> params = new ArrayList<>();
    for (String id : ids) {
      params.add(new String[] {"records[]", recordId(id)});
    }
    return call(KitRequest.delete(tablePath(base, table) + query(params)), base);
  }

  /** Makes the call, each try at the base's turn, and returns the answer's JSON. */
  private JsonNode call(KitRequest r, String base) throws NodeError {
    Gate gate = base == null ? null : Gate.of(base);
    CALLING.set(gate);
    try (KitAnswer a = http.send(r)) {
      return a.json();
    } finally {
      CALLING.remove();
    }
  }

  @Override
  public void close() {
    http.close();
  }
}
