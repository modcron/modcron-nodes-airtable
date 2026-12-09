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
