# 0002 A create or an update is never repeated once it may have reached Airtable
**Status:** Accepted (8 Dec 2026)

**Context:** Airtable has no idempotency key. A create whose answer is lost (a timeout, a dropped connection, a 5xx from a
gateway) may or may not have been made, and a repeat would make the record twice. Airtable makes or refuses each request of
up to 10 records as a whole.

**Decision:** Creates are POSTs and updates are PATCHes through the kit's `KitHttp`, which never sends them again once
they may have reached the service; only a 429 (Airtable did nothing) is waited out and tried again. Records go 10 to a
request and the requests one after the other. When a later request fails the error says how many records were done, which
request failed, whether it may or may not have been carried out, and how many were not tried. Reads are tried
again after a lost connection; deletes are not (the kit sends only reads again, and a second delete of a record
answers "not found" though the first one worked, so it would look like a failure): a lost delete says it may or may not
have been carried out. Rejected: retrying creates
(duplicates cannot be taken back quietly); a key of our own in a field (it needs a field in every table).

**Consequences:** A lost answer is an error, not a duplicate. A flow that must make sure retries on its own terms, from
the error output, after looking at the table.

**Note 30 Dec 2026:** between two requests of a create or a delete the node keeps in its node context, by message id, how many
records were sent: a server stop, a deploy or a plugin update that falls in the wait there puts the message back into the
inbox, and the node, handling it again, refuses it in words instead of creating the records a second time or failing on those
already deleted. An update keeps nothing, as making it again completes it and changes nothing more, unless
somebody changed those records in between (their change is then overwritten). Rejected: going on with
the rest, as the result would need every earlier answer kept in the context. This does not hold for a server that is killed
before it saved the context, or for a context that is full: the records may then be sent again. After a
killed server or a crash the count kept can be too low, as it holds what was done before the request under way and context is
saved only from time to time: the error says to look at the table first.
