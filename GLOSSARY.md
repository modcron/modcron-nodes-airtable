# Glossary

The words the Airtable plugin uses in its code, help texts, errors and docs. Modcron's own words (node, trigger, flow,
service, alarm, simulated, working memory) mean what the Modcron Node API says they mean. The plugin kit's words (saved
place, outage, refused sign-in, operator must change something, no resend once sent, answer cap, try) mean what the [plugin kit's
glossary](https://github.com/modcron/modcron-plugin-kit/blob/main/GLOSSARY.md) says.

**Account** — An Airtable account service (`airtable-account`): a personal access token and the API server it is
reached through. Nodes name the service and hold no token. _Avoid_: connection, login, API key (Airtable's old keys no
longer work).

**API server** — Where the calls go: Airtable's own (`https://api.airtable.com`) unless a gateway stands in front of it.
_Avoid_: base URL, endpoint, host.

**Base** — An Airtable base: a set of tables, with an id (`app…`) and a name. A node names it by either. A name is looked
up once with Airtable's list of bases and kept. _Avoid_: database, workspace, app.

**Batch** — Up to 10 records in one create, update or delete request: Airtable makes or refuses it as a whole. More than
10 records go as several batches, and an error says how many were done before the one that failed. _Avoid_: bulk, chunk.

**Change** — What Airtable In says about a record it sends: `created` (a record it had not sent, made inside the window)
or `updated` (any other). _Avoid_: event, kind.

**Convert values** — The node's setting for Airtable's `typecast`: Airtable converts text to the field's type and adds a
new choice. Off by default. _Avoid_: typecast (in help texts and errors).

**Last modified field** — A "Last modified time" field of the table, which Airtable In asks about. A record is sent when
its time there is newer than where the node read to. _Avoid_: timestamp field, updated-at.

**Place (Airtable In)** — The saved place: a window, not one time. `from` is the start of the window (nothing older is ever
sent) and `seen` lists the records already sent whose change lies inside it, with the time of the change sent. It reaches
5 s back from the newest change sent, so a change that Airtable shows a little after its time is still sent, and holds at
most 1,000 records. It belongs to one base, table and field (its scope); a place of another is not used. _Avoid_: cursor,
offset (Airtable's word for a page's token only).

**Rate limit** — Airtable's 5 requests a second to one base, whoever makes them. The nodes keep to it before Airtable has
to say so (a turn every 225 ms per base, shared by all the nodes of the server). Past it Airtable answers 429 and blocks
the base for 30 s, which the nodes wait out and say. _Avoid_: throttle (alone), quota.

**Record** — A row of a table: `{id, createdTime, fields}` as Airtable gives it. The id is `rec…`. A field with no value is
left out by Airtable, and so is a checkbox that is off. _Avoid_: row, entry, item.

**Table** — A table of a base, named by its name or its id (`tbl…`). A name with a `/` cannot be put in an address: use the
id. _Avoid_: sheet.

**View** — A view of a table, by name or id (`viw…`): the records as it filters and sorts them.
