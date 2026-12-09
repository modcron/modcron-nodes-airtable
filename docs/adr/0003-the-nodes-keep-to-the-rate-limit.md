# 0003 The nodes keep to Airtable's rate limit before Airtable asks
**Status:** Accepted (8 Dec 2026)

**Context:** Airtable allows 5 requests a second to a base and, past that, answers 429 and blocks the base for 30 s,
for every user and program of the base. Waiting out a block stalls every flow that uses the base.

**Decision:** Every call to a base takes a turn at that base's gate, one every 225 ms (a little under a fifth of a second,
so five calls never fall in one second whatever the network does). The gates are shared by every node of the server.
A 429 puts the base's gate on hold for 30 s, and the call that got it is waited out and tried again, as the kit does, with
the wait said in the node log. Rejected: one gate per node (two nodes would pass the limit); waiting for 429s only
(a block of 30 s for every burst).

**Consequences:** 12 calls to one base take about 2.5 s. Programs outside Modcron that use the same base are not seen by
the gate, so a 429 can still come, and is waited out.
The kit's own tries after a 429 or a 5xx inside one call do not take a turn again, so a try can land beside the gate's turns, for example when a hold ends; Airtable's 429 is then waited out again.
