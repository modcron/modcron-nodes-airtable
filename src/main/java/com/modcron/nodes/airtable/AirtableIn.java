// SPDX-License-Identifier: Apache-2.0
package com.modcron.nodes.airtable;

import com.modcron.kit.Page;
import com.modcron.kit.PollingTrigger;
import com.modcron.node.DraftView;
import com.modcron.node.Field;
import com.modcron.node.FieldKind;
import com.modcron.node.NodeError;
import com.modcron.node.NodeType;
import com.modcron.node.Problem;
import com.modcron.node.TriggerHost;
import java.time.Duration;
import java.time.Instant;
import java.util.AbstractMap;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

/**
 * Airtable In: the records of a table that are new or changed, one Modcron message per record, found
 * by asking Airtable for the records whose last-modified field is newer than the saved place (see
 * {@link Place}). The saved place moves on only after the messages of a page were sent, so a restart
 * or an upgrade loses and repeats nothing.
 */
@NodeType(
    id = "airtable-in",
    name = "Airtable In",
    category = "airtable",
    icon = "brand-airtable",
    takesOutsideInput = true,
    description =
        "Sends a Modcron message for each record of an Airtable table that is new or has changed, "
            + "found by polling: Airtable has no way to tell a server that cannot be reached from "
            + "outside. It needs a \"Last modified time\" field in the table (add one that watches all "
            + "fields, or only the fields whose change matters) and asks for the records whose change is "
            + "newer than where it read to. Each Modcron message is {id, createdTime, fields, change "
            + "(created or updated), modifiedTime, base, table}. A record that changed several times "
            + "between two polls is sent once, as it is then. A change is sent once and none is skipped, "
            + "also across a restart or an upgrade: the saved place moves on only after the Modcron "
            + "messages were sent. On its first start it sends nothing that is already there (or, if "
            + "asked, every record first). Airtable allows 5 requests a second to a base: the node keeps "
            + "to it. A trigger has no error output, so it says what is wrong in the node's alarm. While "
            + "Airtable cannot be reached or answers \"not now\", it keeps trying: at most a minute after "
            + "the last try, or at most 15 minutes for \"not now\". When Airtable refuses what the node "
            + "asks for (403, 404, a wrong field name, say) or a setting cannot be used, it keeps trying "
            + "at most every 5 minutes until that is put right. A longer interval of the node wins over "
            + "these times. Only a refused token (401) can make it end its polling. While the same token is refused it "
            + "tries less often, and after at least 5 refused sign-ins over a time that grows with the "
            + "node's interval (about 22 minutes at 60 seconds) it ends its polling, with its alarm raised, because "
            + "trying again can do harm. With an interval of 150 seconds or more it does not end its polling at all: it "
            + "tries at each interval. The node still shows as Enabled when it has ended its polling. Put the "
            + "token right: the node sees the change at its next look and goes on by itself, with no "
            + "reset. A reset of the node, a deploy that changes it, an enable, a server restart or an "
            + "update of the plugin starts it again too: while the token is still refused, it counts "
            + "from the start. Triggered by hand, it looks at once."
            + Help.NOT_TRIED)
public class AirtableIn extends PollingTrigger<AirtableIn.Config> {

  static final String NEW_AND_CHANGED = "new and changed";
  static final String NEW = "new";
  static final String CHANGED = "changed";

  static final String FROM_NOW = "from now on";
  static final String FROM_START = "every record first";

  static final int DEFAULT_SECONDS = 60;

  public record Config(
      @Field(
              label = "Account",
              kind = FieldKind.SERVICE,
              serviceType = "airtable-account",
              required = true,
              help = Help.ACCOUNT)
          String account,
      @Field(label = "Base", required = true, help = Help.BASE) String base,
      @Field(
              label = "Table",
              required = true,
              help = "The table: its name or its id (tbl...). Use the id for a name with a / in it.")
          String table,
      @Field(
              label = "Last modified field",
              required = true,
              help =
                  "The name of a \"Last modified time\" field of the table (add one in Airtable: field"
                      + " type Last modified time, watching all editable fields, or only the ones whose"
                      + " change matters). A record is sent when this field's time is newer than where"
                      + " the node read to. It must show the date and the time of day.")
          String lastModifiedField,
      @Field(
              label = "Send",
              kind = FieldKind.SELECT,
              options = {NEW_AND_CHANGED, NEW, CHANGED},
              defaultValue = "\"" + NEW_AND_CHANGED + "\"",
              help =
                  "Which records: new ones (created since the node last read), changed ones (that"
                      + " existed before), or both. The Modcron message says which in change. A record created and"
                      + " changed between two polls is new.")
          String send,
      @Field(
              label = "Start",
              kind = FieldKind.SELECT,
              options = {FROM_NOW, FROM_START},
              defaultValue = "\"" + FROM_NOW + "\"",
              help =
                  "On the first start only (and when the base, table or last modified field is changed):"
                      + " from now on sends nothing that is already in the table; every record first sends"
                      + " each record there is (as new), oldest change first, then goes on from there.")
          String start,
      @Field(
              label = "Filter formula",
              help =
                  "Optional. An Airtable formula that is true for the records to send, such as"
                      + " {Status} = 'Open'. Field names go in { }, text in quotes. A record that stops"
                      + " matching is not sent.")
          String filterFormula,
      @Field(
              label = "Check every (seconds)",
              kind = FieldKind.NUMBER,
              defaultValue = "60",
              help =
                  "How often to ask Airtable, 5 to 86,400 seconds. Each look costs at least one request to"
                      + " the base, of the 5 a second it allows.")
          Integer pollSeconds) {}

  private volatile AirtableApi api;
  private volatile boolean checked;

  /** The records asked for a page at a time: fewer if the answers are over the answer cap. */
  private final int[] pageSize = {AirtableApi.PAGE};

  @Override
  public List<Problem> validate(Config c, DraftView draft) {
    List<Problem> problems = new ArrayList<>();
    Integer s = c.pollSeconds();
    if (s != null && (s < 5 || s > 86_400)) {
      problems.add(Problem.error("pollSeconds", "From 5 to 86,400 seconds."));
    }
    if (Support.blank(c.lastModifiedField())) {
      problems.add(Problem.error("lastModifiedField", "Name the table's Last modified time field."));
    }
    return problems;
  }

  @Override
  protected Duration interval(Config c) {
    return Duration.ofSeconds(c.pollSeconds() == null ? DEFAULT_SECONDS : c.pollSeconds());
  }

  @Override
  protected String serviceName(Config c) {
    return AirtableApi.SERVICE;
  }

  @Override
  protected void stopping(TriggerHost<Config> host) {
    AirtableApi a = api;
    if (a != null) {
      a.close();
    }
  }

  @Override
  protected String describe(JsonNode place) {
    Place p = Place.read(place);
    return p == null
        ? "the first run"
        : p.from() == null ? "the start of the table" : "changes from " + Place.format(p.from());
  }

  /** The filter that asks Airtable for the changes in the window, with the user's own. */
  static String formula(String field, Place place, String user) {
    String mine = null;
    if (place.from() != null) {
      mine = "NOT(IS_BEFORE({" + field.replace("\\", "\\\\").replace("}", "\\}") + "}, '" + Place.format(place.from()) + "'))";
    }
    boolean hasUser = !Support.blank(user);
    if (mine == null) {
      return hasUser ? user.strip() : "";
    }
    return hasUser ? "AND(" + mine + ", (" + user.strip() + "))" : mine;
  }

  // what the next poll signs in with: current() makes a new client when these settings differ
  @Override
  protected Record signsInWith(TriggerHost<Config> host) throws Exception {
    return AirtableApi.settings(host, host.config().account());
  }

  @Override
  protected String credentialName(Config c) {
    return "personal access token";
  }

  @Override
  protected Trouble trouble(Throwable e) {
    return e instanceof Unusable ? Trouble.OPERATOR_MUST_CHANGE : super.trouble(e);
  }

  @Override
  protected Page poll(Poll<Config> poll) throws Exception {
    TriggerHost<Config> host = poll.host();
    Config c = poll.config();
    // made here and not at start: an account that cannot be used must not fail the start
    AirtableApi a = AirtableApi.current(api, host, c.account(), waits());
    if (a != api) {
      api = a; // the service's token or server changed: asked again who the token is
      checked = false;
    }
    if (!checked) {
      JsonNode me = a.whoami();
      host.log().info("Reading Airtable as the user " + me.path("id").asString("(unnamed)"));
      checked = true;
    }
    String field = c.lastModifiedField() == null ? "" : c.lastModifiedField().strip();
    if (field.isEmpty()) {
      throw new Unusable("Name the table's Last modified time field (Last modified field)");
    }
    String base = a.baseId(c.base());
    String table = c.table() == null ? "" : c.table().strip();
    String scope = base + "/" + table + "/" + field;
    Place place = poll.firstRun() ? null : Place.read(poll.place());
    if (place != null && !place.scope().equals(scope)) {
      host.log().info("The base, table or last modified field changed: reading from the start again, as on a first run");
      place = null;
    } else if (place == null && !poll.firstRun()) {
      host.log().warn("The saved place is not one this version understands: reading from the start again");
    }
    if (place == null) {
      if (!FROM_START.equals(c.start())) {
        return catchUp(a, base, table, field, scope, c);
      }
      place = Place.empty(scope);
    }
    return read(poll, a, base, table, field, place);
  }

  /** From now on: finds the newest change there is, sends nothing, and saves the place at it. */
  private Page catchUp(AirtableApi a, String base, String table, String field, String scope, Config c)
      throws NodeError {
    List<String[]> q = new ArrayList<>();
    String user = c.filterFormula();
    if (!Support.blank(user)) {
      q.add(new String[] {"filterByFormula", user.strip()});
    }
    q.add(new String[] {"fields[]", field});
    q.add(new String[] {"sort[0][field]", field});
    q.add(new String[] {"sort[0][direction]", "desc"});
    List<Map.Entry<String, Instant>> newest = new ArrayList<>();
    String offset = null;
    Instant top = null;
    for (int pages = 0; pages < 20; pages++) { // until the window (5 s) below the newest change is covered
      JsonNode body = a.listPage(base, table, q, offset, new int[] {AirtableApi.PAGE});
      Instant last = null;
      for (JsonNode r : body.path("records")) {
        Instant t = Place.parse(r.path("fields").path(field));
        if (t != null) {
          newest.add(new AbstractMap.SimpleEntry<>(r.path("id").asString(), t));
          top = top == null || t.isAfter(top) ? t : top;
          last = t;
        }
      }
      offset = body.path("offset").asString(null);
      if (offset == null || last == null || top == null || last.isBefore(top.minus(Place.SLACK))) {
        break;
      }
    }
    // The newest change is the first of the sort, so the place is made from them all: those inside
    // its window are remembered as sent.
    return Page.last(List.of(), Place.empty(scope).after(newest).toJson());
  }

  private Page read(Poll<Config> poll, AirtableApi a, String base, String table, String field, Place place)
      throws Exception {
    TriggerHost<Config> host = poll.host();
    Config c = poll.config();
    // Every poll asks from the saved place and holds no page token of Airtable's between polls (a
    // token can go stale, and records changed meanwhile move in the sort and shift a token's pages).
    // Within a poll, pages are followed by asking again from the time the last page ended at (a
    // lower bound), not by a token, unless a whole page shares one time.
    Instant lower = place.from();
    String offset = null;
    List<JsonNode> news = new ArrayList<>();
    List<Instant> times = new ArrayList<>();
    int noTime = 0;
    boolean more = false;
    while (true) {
      poll.checkNotStopped();
      Place bound = new Place(place.scope(), lower, place.seen());
      List<String[]> fixed = new ArrayList<>();
      String formula = formula(field, bound, c.filterFormula());
      if (!formula.isEmpty()) {
        fixed.add(new String[] {"filterByFormula", formula});
      }
      fixed.add(new String[] {"sort[0][field]", field});
      fixed.add(new String[] {"sort[0][direction]", "asc"});
      JsonNode body = a.listPage(base, table, fixed, offset, pageSize);
      Instant last = null;
      for (JsonNode rec : body.path("records")) {
        Instant t = Place.parse(rec.path("fields").path(field));
        if (t == null) {
          noTime++;
          continue;
        }
        last = t;
        if (place.emits(rec.path("id").asString(), t)) {
          news.add(rec);
          times.add(t);
        }
      }
      String next = body.path("offset").asString(null);
      if (next == null) {
        break;
      }
      if (!news.isEmpty()) {
        more = true; // the next poll goes on from the place this page leaves, at once
        break;
      }
      if (last != null && (lower == null || last.isAfter(lower))) {
        lower = last; // a page of what was sent already: ask again from where it ended
        offset = null;
      } else {
        offset = next; // the whole page shares one time: only a token can go on
      }
    }
    if (noTime > 0) {
      host.log()
          .warn(
              Support.count(noTime, "record")
                  + " had no time in '"
                  + field
                  + "' and were left out: is it a Last modified time field of this table?");
    }
    List<Page.Item> items = new ArrayList<>();
    List<Map.Entry<String, Instant>> sent = new ArrayList<>();
    for (int i = 0; i < news.size(); i++) {
      JsonNode rec = news.get(i);
      String id = rec.path("id").asString();
      Instant t = times.get(i);
      sent.add(new AbstractMap.SimpleEntry<>(id, t));
      boolean created = !place.seen().containsKey(id) && isNew(rec, place);
      if (wanted(c.send(), created)) {
        ObjectNode p = Support.F.objectNode();
        p.put("id", id);
        p.set("createdTime", rec.path("createdTime"));
        p.set("fields", rec.path("fields"));
        p.put("change", created ? "created" : "updated");
        p.put("modifiedTime", Place.format(t));
        p.put("base", base);
        p.put("table", table);
        items.add(Page.Item.of(id + "@" + Place.format(t), p));
      }
    }
    JsonNode saved = sent.isEmpty() ? null : place.after(sent).toJson();
    return more ? Page.more(items, saved) : Page.last(items, saved);
  }

  /** A record not sent before is new if it was made inside the window (or the window is all of time). */
  private static boolean isNew(JsonNode rec, Place place) {
    if (place.from() == null) {
      return true;
    }
    Instant made = Place.parse(rec.path("createdTime"));
    return made != null && !made.isBefore(place.from());
  }

  private static boolean wanted(String send, boolean created) {
    if (NEW.equals(send)) {
      return created;
    }
    if (CHANGED.equals(send)) {
      return !created;
    }
    return true;
  }
}
