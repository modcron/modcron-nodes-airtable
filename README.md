# modcron-nodes-airtable

Airtable nodes for [Modcron](https://github.com/modcron): **Airtable In** (the new and changed records of a table) and **Airtable** (list, get, create, update and delete records). Plugin id `modcron-nodes-airtable`. The words the plugin uses are in [GLOSSARY.md](GLOSSARY.md), and the decisions behind its less obvious rules are in [docs/adr/](docs/adr/).

| Node type | Name | What it is |
|---|---|---|
| `airtable-in` | Airtable In | a trigger: one Modcron message per record that is new or has changed |
| `airtable` | Airtable | one operation on records per Modcron message |
| `airtable-account` | Airtable account | the service: a personal access token |

**Status: beta.** The plugin has **not yet been tried against the real Airtable**. Its tests run against a stand-in for the Airtable web API (a local server answering with the shapes Airtable documents), and `api.airtable.com` is never called by them. Try it with a base of your own and tell us what you find.

## How it is built

- **On the plugin kit.** Every call goes through [modcron-plugin-kit](https://github.com/modcron/modcron-plugin-kit)'s `KitHttp` (proxy, trust, timeouts, answer caps, secrets blanked, **no resend once sent**), and Airtable In is a kit `PollingTrigger` (saved place, outage / refused sign-in / stuck handling, alarms). The kit is shaded into the jar and relocated under `com.modcron.nodes.airtable.kit`. No other library is bundled: the Node API and Jackson come from the server.
- **Needs a kit that has `Why`** and **Node API 0.7** (`host.httpClient`, `host.simulating()`, `host.memory()`).
- **Build:** Java 26 or newer, Maven, the Node API and the plugin kit in your local Maven repository (`mvn install` in a checkout of the kit). `mvn verify` runs the tests, which need Modcron's engine and test harness (not public yet).

## The account (`airtable-account`)

Make a **personal access token** at [airtable.com/create/tokens](https://airtable.com/create/tokens), give it the bases it may reach and the scopes `data.records:read`, `data.records:write` (to create, update and delete) and, to name a base by its name instead of its id, `schema.bases:read`. Under Services create an **Airtable account** service and pick it in each node's *Account* field. Nodes hold no token.

| Field | Meaning |
|---|---|
| Personal access token | `pat…`. A secret field: kept in the server's encrypted secrets file, never shown again, never in a log line, an error, an alarm or a Modcron message. A new token is used from the next poll or message on, with no reset (also by a trigger that had ended its polling because the old one was refused). Airtable's old API keys (`key…`) no longer work, and the error says so. |
| API server | `https://api.airtable.com` unless something stands in front of it |

Each node checks the token with Airtable's `whoami` when it starts. A refused token raises the node's alarm.

## Airtable In

One Modcron message per record that is **new or changed**, found by polling (Airtable cannot call a server that cannot be reached from outside). It needs a **Last modified time** field in the table: add one in Airtable (watching all fields, or only the fields whose change matters).

| Field | Meaning |
|---|---|
| Base, Table | by id (`app…`, `tbl…`) or by name |
| Last modified field | the name of that field |
| Send | `new and changed` (default), `new`, `changed` |
| Start | `from now on` (default: nothing that is already there is sent) or `every record first` (each record there is, oldest change first, as new) |
| Filter formula | optional Airtable formula, such as `{Status} = 'Open'` |
| Check every (seconds) | 5 to 86,400, default 60 |

```json
{ "id": "recXXXXXXXXXXXXXX", "createdTime": "2026-12-08T10:00:00.000Z",
  "fields": { "Name": "write the report", "Status": "Open", "Modified": "2026-12-08T10:03:00.000Z" },
  "change": "updated", "modifiedTime": "2026-12-08T10:03:00.000Z", "base": "appXXXXXXXXXXXXXX", "table": "Tasks" }
```

- **A change is sent once, and none is skipped**, also across a restart or an upgrade. The saved place is a *window* of recent changes, not one time, so records that share a millisecond are all sent, and a change that Airtable shows a little late (up to **5 seconds** after the time it carries) is still sent. A change shown later than that is not. The place is saved only after the Modcron messages of a page were sent. ([ADR 0001](docs/adr/0001-airtable-in-reads-a-window-of-changes.md))
- **Paging.** Every poll asks from the saved place and keeps no page token of Airtable's between polls. Within a poll, pages are followed by asking again from the time the last page ended at; only a page whose records all share one millisecond is followed with Airtable's token. A first start "from now on" reads back until the 5 s window below the newest change is covered.
- **Cost of a burst.** Each poll re-reads the last 5 s of changes before the news (up to about 11 requests for a page of 100 new records). A sustained burst of about 50 changes a second or more uses most of the base's 5 requests a second ([ADR 0001](docs/adr/0001-airtable-in-reads-a-window-of-changes.md)).
- A record that changed several times between two polls is sent once, as it is then. One made and changed between two polls is `created`.
- If the base, the table (a name changed to its id, or a rename, counts) or the last modified field is changed, the node reads as on a first run.
- Airtable's field names and values are kept as Airtable gives them (a field with no value is not there; a checkbox that is off is not there).
- A trigger has no error output, so it says what is wrong in the node's alarm. While Airtable cannot be reached or answers "not now", it keeps trying: at most a minute after the last try, or at most 15 minutes for "not now". When Airtable refuses what the node asks for (403, 404, a wrong field name, say) or a setting cannot be used, it keeps trying at most every 5 minutes until that is put right. A longer interval of the node wins over these times. Only a refused token (401) can make it end its polling. While the same token is refused it tries less often, and after at least 5 refused sign-ins over a time that grows with the node's interval (about 22 minutes at 60 seconds) it ends its polling, with its alarm raised, because trying again can do harm. With an interval of 150 seconds or more it does not end its polling at all: it tries at each interval. The node still shows as Enabled when it has ended its polling. Put the token right: the node sees the change at its next look and goes on by itself, with no reset. A reset of the node, a deploy that changes it, an enable, a server restart or an update of the plugin starts it again too: while the token is still refused, it counts from the start. Triggered by hand, it looks at once.

## Airtable (operations)

| Operation | What it does |
|---|---|
| list records | the records of a table, from a *View*, filtered by a *Filter formula*, with chosen *Fields*, *Sort*ed; follows Airtable's pages (100 a page) up to *Most records* (default 100, at most 10,000). Result: `{records, count, truncated}`; `truncated` is `true` only when *Most records* was reached and Airtable had more, and `false` when the list is whole. A list over about 4 MB is refused in words, never cut. A list is held under the server's working memory while it is gathered, about twelve times its JSON text, so on a 128 MB server (16 MB of working memory) a list of more than about 1 MB of JSON text is refused by the server's working memory, well before the 4 MB cap, in words naming the node and the list; two lists at once may not both fit: the second is refused in words. A list that already holds records never waits for room to read the next page: it asks for fewer records per request, and if even one has no room it is refused in words saying how much it holds. Never cut, never an exit. |
| get record | one record by *Record id* (default `{{payload.id}}`) |
| create records | from the fields at *Records from* (default `payload.fields`): an object (one record) or a list of objects |
| update records | only the fields given are changed (Airtable's PATCH): one record (*Record id* and an object of fields) or a list of `{id, fields}` |
| delete records | one (*Record id*) or a list of ids at *Records from* |

Base and table are given by id or by name (a base's name needs the scope `schema.bases:read`). *Table*, *Record id* and the other text fields may use `{{path}}`. *Convert values* is Airtable's `typecast`. The result goes to *Result path* (default `payload.airtable`).

- **Batches.** Airtable takes 10 records a request. More are sent 10 at a time, one request after the other; Airtable makes or refuses each request as a whole. If a later one fails, the error says how many records were done, which ones failed (and that none of them was made), and which were not tried.
- **No resend.** A create or an update is never sent again once it may have reached Airtable: if the answer is lost the error says it **may or may not have been carried out**, and the flow decides. Reads are tried again after a lost connection; a delete is not (a second one would answer "not found"), so a lost delete says it **may or may not have been carried out**. If the server is stopped, or a deploy or a plugin update changes the node, between two requests of a *create records* or a *delete records* (each request takes 10 records), the node sends nothing again when it starts again: the message goes to the error output, which says which records were sent. If the stop falls in a request instead, the message goes to the error output too and nothing is sent again, but that error says only that the node was stopped: how much was sent is in the node log. A node that crashes there and is set to try again does the same. An *update records* is made again from the beginning: that changes nothing more, unless somebody changed those records in between, whose change is then overwritten. If the server is killed there, a message that the node keeps on disk (*Keep waiting messages on disk*) is handled again when the server starts: from the beginning if nothing was saved yet, else it goes to the error output. After a killed server or a crash more records may have been sent than the error says, so look at the table first. Without *Keep waiting messages on disk* the message is lost when the server is killed. If the node's context is full, how much was sent cannot be kept: the node log says so, and a stop, a deploy or a plugin update there sends the records again from the beginning. ([ADR 0002](docs/adr/0002-creates-and-updates-are-never-repeated.md))
- **Rate limit.** Airtable allows 5 requests a second to a base, for all its users together. The nodes of a server share one gate per base and keep to it (a call every 225 ms), every try of a call alike: a call made again after a 429's wait or a server error takes its turn at the gate again, as the first try did. A 429 puts the base on hold for the 30 s Airtable asks, said in the node log. ([ADR 0003](docs/adr/0003-the-nodes-keep-to-the-rate-limit.md))
- **Errors in words,** such as `Airtable answered 422 (UNKNOWN_FIELD_NAME): a field named in the request is not in the table. Field names must match exactly, including capitals and spaces. Airtable says: Unknown field name: "Colour".`
- **Simulated:** nothing is changed. The result shows the operation, the number of records and requests and the first records; list and get read from Airtable once.
- **Values.** Send values as Airtable reads them: text, numbers, `true`/`false`, a list of choices (`["Red"]`), a list of record ids for links, `{url, filename}` for attachments; with *Convert values* on, Airtable also converts text to the field's type. An empty value (`""`, `[]`, `false` for a checkbox, `null`) clears the field.

## Checked against a stand-in; to be confirmed on a real base

The tests use a stand-in written from Airtable's documentation, so these points are not yet confirmed on a real base:

- the filter formula Airtable In sends, `NOT(IS_BEFORE({Field}, '2026-12-08T10:00:00.000Z'))`: that Airtable reads the quoted ISO time (with `Z`) as that instant, whatever the base's time zone, and compares to the millisecond or the second (the node copes with either);
- sorting a list by a Last modified time field, ascending and descending;
- batch delete as `DELETE ...?records[]=rec1&records[]=rec2` with the brackets percent-encoded;
- that a page's `offset` still works when the page size was lowered after an answer over the answer cap;
- the exact `error.type` names of Airtable's errors (they are said from the documentation; an unknown type still gets Airtable's own message);
- that records with the same Last modified time keep one order across pages (a page that ends inside a tie is followed with Airtable's token);
- that `whoami` works with a personal access token with only the record scopes;
- that Airtable shows a change within 5 s of the time it carries (otherwise Airtable In would not send it);
- the 429 answer (`RATE_LIMIT_REACHED`) and the 30 s block.

## Tests

`mvn verify` runs, against a stand-in Airtable API (never the real one): paging, filter, view, sort and fields; batches of 10 and their failures; 429 (waited out, whole base held) and 5xx; a dropped connection (no resend of a create, a retried read); every field type round trip; the rate gate (every try of a call, the retries too, takes its turn); a token changed on the account service used from the next message; the saved place over a restart, ties in one millisecond, late changes, a place saved by an earlier version, the kit's poller matrix; and the **limit test** on a 128 MB heap (`-Xmx128m -XX:+ExitOnOutOfMemoryError`, working memory sized as a server sizes it): Airtable In reading 10,000 records while a list of 10,000 (refused in words: by its own cap or by the server's working memory, naming the list) and a list of about 380 records, 0.7 MB of text (given, or refused in words for want of room while the big one is held, and given whole once the big one is refused) run at once, and two lists at once of just under the cap (each refused in words) or of what the share holds alone (one given, the other given or refused in words, never stalled). None ends in an exit.

## Licence

Apache-2.0. © Luumo Factory Limited.
