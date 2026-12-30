// SPDX-License-Identifier: Apache-2.0
package com.modcron.nodes.airtable;

import com.modcron.kit.CallFailed;
import com.modcron.node.DraftView;
import com.modcron.node.Field;
import com.modcron.node.FieldKind;
import com.modcron.node.MemoryEstimate;
import com.modcron.node.MemoryLease;
import com.modcron.node.Overloaded;
import com.modcron.node.Message;
import com.modcron.node.NodeError;
import com.modcron.node.NodeHost;
import com.modcron.node.NodeType;
import com.modcron.node.Outputs;
import com.modcron.node.Path;
import com.modcron.node.Problem;
import com.modcron.node.ProcessNode;
import java.util.ArrayList;
import java.util.List;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

/**
 * Airtable: one operation on the records of a table per Modcron message. Creates and updates are
 * made once: once one may have reached Airtable it is never sent again (Airtable has no way to tell
 * a repeat), so a lost answer is an error that says it may or may not have been carried out. A 429
 * (Airtable did nothing) is waited out and tried again. At most 5 requests a second go to one base.
 */
@NodeType(
    id = "airtable",
    name = "Airtable",
    category = "airtable",
    icon = "brand-airtable",
    simulateSafe = true,
    description =
        "Does one thing with the records of an Airtable table for each Modcron message: list records"
            + " (of a view, filtered by a formula, with chosen fields, sorted, following Airtable's pages"
            + " up to a limit), get a record, create records, update records (only the fields given are"
            + " changed) or delete records. The base and the table are given by id or by name. Creates,"
            + " updates and deletes of more than 10 records are sent 10 at a time, as Airtable takes"
            + " them; each batch is made or refused as a whole, and if a later batch fails the error"
            + " says which records were made and which were not. A create or an update is never repeated"
            + " once it may have reached Airtable: if the answer is lost, the error says it may or may"
            + " not have been carried out. Airtable allows 5 requests a second to a base: the node keeps"
            + " to it, and a 429 is waited out (30 s) and tried again. Airtable's result is written to"
            + " the result path; anything Airtable refuses goes to the error output in words. When"
            + " simulated nothing is changed: the result shows what would be sent; list and get read"
            + " from Airtable once."
            + Help.NOT_TRIED)
public class Airtable implements ProcessNode<Airtable.Config> {

  /** Where the result goes when no result path is set. */
  static final String RESULT_PATH = "payload.airtable";

  /** Where the fields to create or update come from when no path is set. */
  static final String DATA_PATH = "payload.fields";

  static final String LIST = "list records";
  static final String GET = "get record";
  static final String CREATE = "create records";
  static final String UPDATE = "update records";
  static final String DELETE = "delete records";

  static final List<String> OPERATIONS = List.of(LIST, GET, CREATE, UPDATE, DELETE);

  /** The most records one list gives. */
  static final int MOST_RECORDS = 10_000;

  static final int DEFAULT_RECORDS = 100;

  /** The most characters of records a list holds: more is refused in words, never cut. */
  static final long RESULT_CHARS = 4L * 1024 * 1024;

  /** The records of a preview. */
  static final int PREVIEW_RECORDS = 10;

  public record Config(
      @Field(
              label = "Account",
              kind = FieldKind.SERVICE,
              serviceType = "airtable-account",
              required = true,
              help = Help.ACCOUNT)
          String account,
      @Field(
              label = "Operation",
              kind = FieldKind.SELECT,
              required = true,
              options = {LIST, GET, CREATE, UPDATE, DELETE},
              defaultValue = "\"" + LIST + "\"",
              help =
                  "What to do. list records: the records of a table, up to a limit. get record: one record"
                      + " by its id. create records: one or more, from fields in the Modcron message."
                      + " update records: change the fields given of one or more (a field not given is"
                      + " left as it is). delete records: one or more, by id.")
          String operation,
      @Field(label = "Base", required = true, help = Help.BASE) String base,
      @Field(
              label = "Table",
              templates = true,
              required = true,
              help =
                  "The table: its name or its id (tbl...). Use the id for a name with a / in it, or if the"
                      + " table may be renamed. May use {{path}}.")
          String table,
      @Field(
              label = "Record id",
              templates = true,
              defaultValue = "\"{{payload.id}}\"",
              showWhen = "operation=" + GET + "|" + UPDATE + "|" + DELETE,
              help =
                  "The record (rec...). The default is the id of a record that Airtable In or list records"
                      + " gave. Not used for update or delete records when Records from is set. May use"
                      + " {{path}}.")
          String recordId,
      @Field(
              label = "Records from",
              kind = FieldKind.PATH,
              showWhen = "operation=" + CREATE + "|" + UPDATE + "|" + DELETE,
              help =
                  "Where in the Modcron message the records are. create: an object of fields (one record)"
                      + " or a list of them (empty: payload.fields). update: an object of fields (one"
                      + " record, the one in Record id; empty: payload.fields) or a list of {id, fields}"
                      + " objects. delete: empty for the one in Record id, or a list of record ids (or of"
                      + " objects with an id). Fields are named as in the table, with values as Airtable"
                      + " reads them: text, numbers, true/false, a list for choices and links ([\"Red\"],"
                      + " [\"recXXXXXXXXXXXXXX\"]), {url, filename} for attachments.")
          String data,
      @Field(
              label = "Convert values",
              kind = FieldKind.BOOLEAN,
              defaultValue = "false",
              showWhen = "operation=" + CREATE + "|" + UPDATE,
              help =
                  "Airtable's typecast. Off: a value must already be the field's type, and a choice must be"
                      + " one of the field's options (else Airtable refuses it, and the error says so). On:"
                      + " Airtable converts text to the field's type (\"12\" to a number, a name to a linked"
                      + " record, a date text to a date) and adds a new choice if there is none.")
          Boolean typecast,
      @Field(
              label = "View",
              templates = true,
              showWhen = "operation=" + LIST,
              help =
                  "Optional. A view's name or id (viw...): only its records, in its order, as it filters"
                      + " and sorts them. May use {{path}}.")
          String view,
      @Field(
              label = "Filter formula",
              templates = true,
              showWhen = "operation=" + LIST,
              help =
                  "Optional. An Airtable formula that is true for the records to list, such as"
                      + " {Status} = 'Open'. Field names go in { }, text in quotes. May use {{path}}.")
          String filterFormula,
      @Field(
              label = "Fields",
              kind = FieldKind.LIST,
              showWhen = "operation=" + LIST + "|" + GET,
              help =
                  "Optional. The names of the fields to return. Empty returns every field (a field with no"
                      + " value is left out by Airtable, as is a checkbox that is off).")
          List<String> fields,
      @Field(
              label = "Sort",
              kind = FieldKind.ROWS,
              showWhen = "operation=" + LIST,
              help = "Optional. Sort by these fields, the first first. Without a sort, the view's order.")
          List<SortBy> sort,
      @Field(
              label = "Most records",
              kind = FieldKind.NUMBER,
              defaultValue = "100",
              showWhen = "operation=" + LIST,
              help =
                  "The most records to list, 1 to 10,000 (Airtable gives 100 a page and the node follows"
                      + " the pages). If Airtable has more than that, the result says truncated: true (only then; a whole list says false). The records are held in"
                      + " the server's working memory: a list over about 4 MB is refused in words (ask for"
                      + " fewer records or fewer fields), never cut.")
          Integer maxRecords,
      @Field(
              label = "Result path",
              kind = FieldKind.PATH,
              defaultValue = "\"" + RESULT_PATH + "\"",
              help =
                  "Where Airtable's result is written: {records, count, truncated} for a list, the record"
                      + " for get record, {records, count} for create, update and delete (a deleted"
                      + " record is {id, deleted}). Must be under payload. When simulated, what would be"
                      + " sent.")
          String resultPath) {}

  /** One field to sort by. */
  public record SortBy(
      @Field(label = "Field", required = true, help = "The field's name.") String field,
      @Field(
              label = "Direction",
              kind = FieldKind.SELECT,
              options = {"ascending", "descending"},
              defaultValue = "\"ascending\"",
              help = "Smallest first, or largest first.")
          String direction) {}

  private volatile AirtableApi api;
  private volatile boolean alarmRaised;

  /**
   * Makes the account's client and checks its token. A service that is missing or whose token is not
   * usable does not stop the node: each Modcron message then goes to the error output saying so.
   */
  @Override
  public void start(NodeHost<Config> host) throws Exception {
    Config c = host.config();
    try {
      api = AirtableApi.of(host, c.account(), null);
    } catch (NodeError e) {
      host.alarm(e.getMessage());
      host.log().error(e.getMessage());
      return;
    }
    check(host);
  }

  /**
   * Checks the token with Airtable's whoami, once, as the node starts (also when simulated: it
   * changes nothing). A refused token raises the alarm; an Airtable that cannot be reached now is
   * only logged: each operation says so itself.
   */
  private void check(NodeHost<Config> host) {
    try (AirtableApi once = AirtableApi.of(host, host.config().account(), null, 1)) {
      JsonNode me = once.whoami();
      host.log().info("Acting as the Airtable user " + me.path("id").asString("(unnamed)"));
    } catch (CallFailed f) {
      if (f.kind() == CallFailed.Kind.SIGN_IN_REFUSED) {
        String text =
            "Airtable refused the token of the service '"
                + host.config().account()
                + "' ("
                + f.getMessage()
                + "): give the service a personal access token that is still valid";
        host.alarm(text);
        alarmRaised = true;
        host.log().error(text);
      } else {
        host.log().warn("Could not check the token with Airtable now: " + f.getMessage());
      }
    } catch (NodeError e) {
      host.log().warn("Could not check the token with Airtable: " + e.getMessage());
    }
  }

  @Override
  public void stop(NodeHost<Config> host) {
    AirtableApi a = api;
    if (a != null) {
      a.close();
    }
  }

  @Override
  public List<Problem> validate(Config c, DraftView draft) {
    List<Problem> problems = new ArrayList<>();
    Support.checkResultPath(c.resultPath(), problems);
    Support.checkTemplate("table", c.table(), problems);
    Support.checkTemplate("recordId", c.recordId(), problems);
    Support.checkTemplate("view", c.view(), problems);
    Support.checkTemplate("filterFormula", c.filterFormula(), problems);
    if (!Support.blank(c.data()) && !Path.isValid(c.data().strip())) {
      problems.add(Problem.error("data", "Not a valid path."));
    }
    if (c.maxRecords() != null && (c.maxRecords() < 1 || c.maxRecords() > MOST_RECORDS)) {
      problems.add(
          Problem.error("maxRecords", "From 1 to " + String.format("%,d", MOST_RECORDS) + " records."));
    }
    if (!Support.blank(c.operation()) && !OPERATIONS.contains(c.operation())) {
      problems.add(Problem.error("operation", "Not one of: " + String.join(", ", OPERATIONS) + "."));
    }
    if (c.sort() != null) {
      for (SortBy s : c.sort()) {
        if (s == null || Support.blank(s.field())) {
          problems.add(Problem.error("sort", "A sort needs the name of a field."));
        }
      }
    }
    return problems;
  }

  @Override
  public Outputs onMessage(Message in, NodeHost<Config> host) throws Exception {
    // before any field is read: whatever a deploy has changed since, those records have been sent
    SentSoFar.refuseIfCut(host, in);
    boolean saidByTheMessage = false;
    try {
      Outputs out = handle(in, host);
      saidByTheMessage = true;
      return out;
    } catch (NodeError | Overloaded e) {
      saidByTheMessage = true;
      SentSoFar.forget(host, in); // the message leaves by the error output, in words of its own
      throw e;
    } finally {
      if (!saidByTheMessage) {
        SentSoFar.log(host, in);
      }
    }
    // anything else thrown (the engine ending a wait, a crash it may retry) keeps what was sent
  }

  private Outputs handle(Message in, NodeHost<Config> host) throws Exception {
    Config c = host.config();
    String op = Support.blank(c.operation()) ? LIST : c.operation();
    // A token changed on the running service (a secret: no deploy, so no restart) is used from this
    // message on. The service gone, or its token unusable, is said in words.
    AirtableApi a = AirtableApi.current(api, host, c.account(), null);
    if (a != api) {
      boolean wasBroken = api == null;
      api = a;
      if (wasBroken) {
        host.clearAlarm(); // the service has a usable token now
      }
    }
    String base = a.baseId(Support.text(c.base(), in));
    String table = Support.required(c.table(), in, "table");
    Message out =
        switch (op) {
          case LIST -> list(in, host, a, base, table);
          case GET -> get(in, host, a, base, table);
          case CREATE -> write(in, host, a, base, table, CREATE);
          case UPDATE -> write(in, host, a, base, table, UPDATE);
          case DELETE -> write(in, host, a, base, table, DELETE);
          default -> throw new NodeError("Unknown operation '" + op + "'");
        };
    if (alarmRaised) {
      alarmRaised = false;
      host.clearAlarm(); // Airtable took the token after all
    }
    return Outputs.to("out", out);
  }

  // ---------------------------------------------------------------- operations

  private Message list(Message in, NodeHost<Config> host, AirtableApi a, String base, String table)
      throws Exception {
    Config c = host.config();
    int most = c.maxRecords() == null ? DEFAULT_RECORDS : c.maxRecords();
    if (most < 1 || most > MOST_RECORDS) {
      throw new NodeError("Most records must be from 1 to " + String.format("%,d", MOST_RECORDS));
    }
    List<String[]> fixed = new ArrayList<>();
    String view = Support.text(c.view(), in);
    if (!view.isEmpty()) {
      fixed.add(new String[] {"view", view});
    }
    String formula = Support.text(c.filterFormula(), in);
    if (!formula.isEmpty()) {
      fixed.add(new String[] {"filterByFormula", formula});
    }
    addFields(fixed, c.fields());
    if (c.sort() != null) {
      int i = 0;
      for (SortBy s : c.sort()) {
        if (s != null && !Support.blank(s.field())) {
          fixed.add(new String[] {"sort[" + i + "][field]", s.field().strip()});
          fixed.add(
              new String[] {
                "sort[" + i + "][direction]", "descending".equals(s.direction()) ? "desc" : "asc"
              });
          i++;
        }
      }
    }
    ArrayNode records = Support.F.arrayNode();
    boolean truncated = false;
    long chars = 0;
    int[] size = {Math.min(AirtableApi.PAGE, most)};
    String offset = null;
    // The records are held in working memory while they are gathered: a lease grown by page.
    try (MemoryLease lease = host.memory().reserve(1024)) {
      while (true) {
        JsonNode page;
        try {
          page = a.listPage(base, table, fixed, offset, size, !records.isEmpty());
        } catch (Overloaded busy) {
          if (records.isEmpty()) {
            throw busy;
          }
          // Records are held and the read never waits for room while holding them: refused in words saying how much is held.
          throw new NodeError(
              "The list holds "
                  + Support.count(records.size(), "record")
                  + " ("
                  + Support.mib(chars)
                  + " of text) and the server has no working memory for the next page now ("
                  + busy.getMessage()
                  + "). Nothing was changed: ask for fewer records (Most records) or fewer fields (Fields), or list again"
                  + " when other nodes have finished",
              busy);
        }
        long pageChars = page.toString().length();
        chars += pageChars;
        if (chars > RESULT_CHARS) {
          throw new NodeError(
              "The list is over "
                  + Support.mib(RESULT_CHARS)
                  + " after "
                  + Support.count(records.size() + page.path("records").size(), "record")
                  + ", more than a node holds in working memory: ask for fewer records (Most records),"
                  + " fewer fields (Fields), or a narrower Filter formula, and list the rest in a"
                  + " second step");
        }
        lease.grow(MemoryEstimate.jsonText(pageChars)); // never waits while holding records: refused in words if there is no room now
        for (JsonNode r : page.path("records")) {
          if (records.size() >= most) {
            truncated = true;
            break;
          }
          records.add(r);
        }
        offset = page.path("offset").asString(null);
        if (records.size() >= most) {
          truncated |= offset != null;
          break;
        }
        if (offset == null) {
          break;
        }
      }
    }
    ObjectNode result = Support.F.objectNode();
    result.set("records", records);
    result.put("count", records.size());
    result.put("truncated", truncated);
    return Support.write(in, c.resultPath(), result);
  }

  private static void addFields(List<String[]> params, List<String> fields) {
    if (fields != null) {
      for (String f : fields) {
        if (!Support.blank(f)) {
          params.add(new String[] {"fields[]", f.strip()});
        }
      }
    }
  }

  private Message get(Message in, NodeHost<Config> host, AirtableApi a, String base, String table)
      throws Exception {
    Config c = host.config();
    String id = Support.required(c.recordId(), in, "record id");
    AirtableApi.recordId(id);
    if (c.fields() != null && c.fields().stream().anyMatch(f -> !Support.blank(f))) {
      // Airtable's get takes no field list: the whole record is read and cut to the fields asked for.
      JsonNode r = a.get(base, table, id);
      ObjectNode only = Support.F.objectNode();
      for (String f : c.fields()) {
        if (!Support.blank(f) && r.path("fields").has(f.strip())) {
          only.set(f.strip(), r.path("fields").get(f.strip()));
        }
      }
      ObjectNode cut = ((ObjectNode) r).deepCopy();
      cut.set("fields", only);
      return Support.write(in, c.resultPath(), cut);
    }
    return Support.write(in, c.resultPath(), a.get(base, table, id));
  }

  /** Creates, updates or deletes records, in batches of 10. */
  private Message write(
      Message in, NodeHost<Config> host, AirtableApi a, String base, String table, String op)
      throws Exception {
    Config c = host.config();
    boolean typecast = Boolean.TRUE.equals(c.typecast()) && !op.equals(DELETE);
    List<JsonNode> items = items(in, c, op); // fields objects, {id, fields} objects, or ids as strings
    List<List<JsonNode>> batches = new ArrayList<>();
    for (int i = 0; i < items.size(); i += AirtableApi.BATCH) {
      batches.add(items.subList(i, Math.min(items.size(), i + AirtableApi.BATCH)));
    }
    if (a.simulating()) {
      ObjectNode p = Support.F.objectNode();
      p.put("simulated", true);
      p.put("operation", op);
      p.put("base", base);
      p.put("table", table);
      p.put("records", items.size());
      p.put("requests", batches.size());
      if (typecast) {
        p.put("typecast", true);
      }
      ArrayNode shown = p.putArray("first");
      items.stream().limit(PREVIEW_RECORDS).forEach(shown::add);
      host.log().info("Simulated: " + op + " of " + Support.count(items.size(), "record") + " in "
          + Support.count(batches.size(), "request") + " to Airtable, none sent");
      return Support.write(in, c.resultPath(), p);
    }
    ArrayNode results = Support.F.arrayNode();
    int done = 0;
    String past = op.equals(CREATE) ? "created" : op.equals(UPDATE) ? "updated" : "deleted";
    for (int b = 0; b < batches.size(); b++) {
      List<JsonNode> batch = batches.get(b);
      if (b > 0 && !op.equals(UPDATE)) {
        SentSoFar.keep(host, in, past, done, items.size());
      }
      try {
        JsonNode answer =
            switch (op) {
              case CREATE -> {
                ObjectNode body = Support.F.objectNode();
                ArrayNode rs = body.putArray("records");
                batch.forEach(f -> rs.addObject().set("fields", f));
                if (typecast) {
                  body.put("typecast", true);
                }
                yield a.create(base, table, body);
              }
              case UPDATE -> {
                ObjectNode body = Support.F.objectNode();
                ArrayNode rs = body.putArray("records");
                batch.forEach(rs::add);
                if (typecast) {
                  body.put("typecast", true);
                }
                yield a.update(base, table, body);
              }
              default -> a.delete(base, table, batch.stream().map(JsonNode::asString).toList());
            };
        JsonNode got = answer.path("records");
        if (!got.isArray() || got.size() != batch.size()) {
          throw new NodeError(
              "Airtable answered without the "
                  + Support.count(batch.size(), "record")
                  + " it was sent (it gave "
                  + (got.isArray() ? Support.count(got.size(), "record") : "no list of records")
                  + "); check the table before sending these again");
        }
        got.forEach(results::add);
        done += batch.size();
      } catch (NodeError e) {
        // the kit says whether a sent request that is not safe to repeat got no readable answer
        boolean lost = e instanceof CallFailed f && f.mayHaveBeenCarriedOut();
        throw failed(e, lost, past, items.size(), done, b, batch);
      }
    }
    SentSoFar.forget(host, in);
    ObjectNode result = Support.F.objectNode();
    result.set("records", results);
    result.put("count", results.size());
    return Support.write(in, c.resultPath(), result);
  }

  /** The error of a batch, with what was done before it and what was not. */
  private NodeError failed(
      NodeError e,
      boolean unsure,
      String past,
      int total,
      int done,
      int index,
      List<JsonNode> batch) {
    if (total <= AirtableApi.BATCH) {
      if (!unsure || (e.getMessage() != null && e.getMessage().contains("check before sending it again"))) {
        return e; // one request: its own words say it all
      }
      return new NodeError(
          e.getMessage() + " The request was sent, so it may have been carried out: check the table before sending it again.", e);
    }
    int first = index * AirtableApi.BATCH + 1;
    int last = first + batch.size() - 1;
    StringBuilder w = new StringBuilder();
    w.append(done == 0 ? "None" : done + " of " + total).append(" records were ").append(past).append("; the request for records ")
        .append(first).append(" to ").append(last).append(" failed: ").append(e.getMessage());
    if (!unsure) {
      w.append(" Airtable makes or refuses each request of up to ")
          .append(AirtableApi.BATCH)
          .append(" records as a whole, so none of records ")
          .append(first)
          .append(" to ")
          .append(last)
          .append(" was ")
          .append(past)
          .append('.');
    } else {
      w.append(" Records ").append(first).append(" to ").append(last).append(" may or may not have been ").append(past).append(": check the table before sending them again.");
    }
    if (last < total) {
      w.append(" Records ").append(last + 1).append(" to ").append(total).append(" were not tried.");
    }
    return new NodeError(w.toString(), e);
  }

  /**
   * What the operation works on, checked: for create, the fields objects; for update, {id, fields}
   * objects; for delete, record ids (as text nodes).
   */
  private static List<JsonNode> items(Message in, Config c, String op) throws NodeError {
    boolean given = !Support.blank(c.data());
    String path = given ? c.data().strip() : DATA_PATH;
    List<JsonNode> out = new ArrayList<>();
    if (op.equals(DELETE)) {
      if (!given) {
        out.add(Support.F.stringNode(AirtableApi.recordId(Support.required(c.recordId(), in, "record id"))));
        return out;
      }
      JsonNode v = value(in, path);
      if (!v.isArray()) {
        throw new NodeError(path + " must be a list of record ids, not " + kind(v));
      }
      int i = 0;
      for (JsonNode e : v) {
        String id = e.isString() ? e.asString() : e.path("id").asString("");
        try {
          out.add(Support.F.stringNode(AirtableApi.recordId(id)));
        } catch (NodeError bad) {
          throw new NodeError("Item " + i + " of " + path + ": " + bad.getMessage());
        }
        i++;
      }
      if (out.isEmpty()) {
        throw new NodeError(path + " is an empty list: there is no record to delete");
      }
      return out;
    }
    JsonNode v = value(in, path);
    if (op.equals(CREATE)) {
      List<JsonNode> all = v.isArray() ? list(v) : List.of(v);
      if (!v.isArray() && !v.isObject()) {
        throw new NodeError(path + " must be an object of fields or a list of them, not " + kind(v));
      }
      int i = 0;
      for (JsonNode f : all) {
        if (!f.isObject()) {
          throw new NodeError("Item " + i + " of " + path + " must be an object of fields, not " + kind(f));
        }
        out.add(f);
        i++;
      }
      if (out.isEmpty()) {
        throw new NodeError(path + " is an empty list: there is no record to create");
      }
      return out;
    }
    // update
    if (v.isObject()) {
      String id = AirtableApi.recordId(Support.required(c.recordId(), in, "record id"));
      ObjectNode r = Support.F.objectNode();
      r.put("id", id);
      r.set("fields", nonEmpty(v, path));
      out.add(r);
      return out;
    }
    if (!v.isArray()) {
      throw new NodeError(path + " must be an object of fields, or a list of {id, fields} objects, not " + kind(v));
    }
    int i = 0;
    for (JsonNode e : v) {
      if (!e.isObject() || !e.path("fields").isObject()) {
        throw new NodeError("Item " + i + " of " + path + " must be an object {id, fields}, not " + kind(e));
      }
      ObjectNode r = Support.F.objectNode();
      try {
        r.put("id", AirtableApi.recordId(e.path("id").asString("")));
      } catch (NodeError bad) {
        throw new NodeError("Item " + i + " of " + path + ": " + bad.getMessage());
      }
      r.set("fields", nonEmpty(e.path("fields"), path + " item " + i));
      out.add(r);
      i++;
    }
    if (out.isEmpty()) {
      throw new NodeError(path + " is an empty list: there is no record to update");
    }
    return out;
  }

  private static JsonNode nonEmpty(JsonNode fields, String where) throws NodeError {
    if (fields.isEmpty()) {
      throw new NodeError("There are no fields to change in " + where);
    }
    return fields;
  }

  private static List<JsonNode> list(JsonNode array) {
    List<JsonNode> l = new ArrayList<>();
    array.forEach(l::add);
    return l;
  }

  private static JsonNode value(Message in, String path) throws NodeError {
    JsonNode v;
    try {
      v = Path.parse(path).read(in);
    } catch (IllegalArgumentException e) {
      throw new NodeError("Bad path '" + path + "': " + e.getMessage(), e);
    }
    if (v == null || v.isMissingNode() || v.isNull()) {
      throw new NodeError("There is nothing at " + path + " in the Modcron message");
    }
    return v;
  }

  private static String kind(JsonNode v) {
    return v.isString() ? "text" : v.isNumber() ? "a number" : v.isBoolean() ? "true or false" : v.isArray() ? "a list" : v.isObject() ? "an object" : "nothing";
  }
}
