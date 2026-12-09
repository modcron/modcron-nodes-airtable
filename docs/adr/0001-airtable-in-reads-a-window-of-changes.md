# 0001 Airtable In reads a window of changes, not one time
**Status:** Accepted (8 Dec 2026)

**Context:** Airtable has no feed of changes for a program to read. The only way to find new and changed records is to
ask for those whose Last modified time is newer than what was read. Many records can share one millisecond, a page of
100 can end inside such a crowd, and Airtable may show a change a little after the time it carries. A place that is one
time loses the records that share it or that turn up late; a place that is a list of every record sent grows without end.

**Decision:** The saved place is a window (`from`) and the records already sent inside it (`seen`, with their times). A
record is sent when its change is inside the window and it is not in `seen` with that time. The window reaches 5 s back
from the newest change sent and never moves back, and `seen` holds at most 1,000 records (the window narrows instead,
but never past the newest change). The place is saved only after a page was sent (the kit's saved place). Rejected: a
place of one time (loses ties and late changes); asking with "greater than or equal" and nothing remembered (sends the
same change again at every poll); the clock of the server (a clock that is off skips changes).

**Consequences:** A restart or an upgrade sends nothing twice and skips nothing that Airtable showed within 5 s of its
time. A change shown later than that is not sent (said in the README). Each poll re-reads the last 5 s of changes. The
place is a few tens of kilobytes at most.
Every poll re-reads the window (the last 5 s of changes, up to 1,000 records) as pages of records already sent before it reaches the news, so a page of 100 new records costs about 1 + seen/100 requests, up to about 11. A sustained burst of about 50 changes a second or more uses most of the base's 5 requests a second, which every node on the base shares.
