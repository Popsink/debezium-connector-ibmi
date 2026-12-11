# Project

Use the IBM I journal as a source of CDC events see https://github.com/debezium/debezium-connector-ibmi/tree/main/journal-parsing/ for the journal fetch/decoding

# Popsink fork

This repository is Popsink's fork of [debezium/debezium-connector-ibmi](https://github.com/debezium/debezium-connector-ibmi).
`main` is upstream `v3.6.3.Final` with the patches below rebased on top, so `git log v3.6.3.Final..main` lists exactly the fork delta.
Builds are published to GCP Artifact Registry as `<debezium version>-ppsk-<date>[-N]` by `publish-release.yml`.

Patches that upstream accepts are dropped from the fork at the next rebase. Upstream enforces DCO, so commits proposed there need a `Signed-off-by` line.

## Fork delta

| Patch | Status |
|---|---|
| Release management: GCP Artifact Registry repositories, `gcloud` deploy profile, `publish-release.yml` / `publish-snapshot.yml` / `build-pr.yml`, checkstyle and Sonatype publishing disabled, `version.debezium` pinned | Popsink-only |
| Optional transaction support (`transaction.management`) | Popsink-only until there is a demand upstream |
| Ad-hoc blocking snapshots in journal streaming, journal watchdog suspended during a blocking snapshot | Popsink-only for now; depends on how upstream wants blocking snapshots to interact with the watchdog |
| Blocking-snapshot boundary probe hinted with `OPTIMIZE FOR 1 ROW` (#21), optimisation hints on the snapshot selects, IBM i query governor off by default | Popsink-only; tuned for our customers' systems |
| Better configuration defaults and JDBC validation | Popsink-only |
| RRN retrieved from journal entries and exposed in the source block | Popsink-only |
| `$` in table names | Candidate for upstream (#93) |
| Null handling in the journal decoder | Candidate for upstream (#93) |
| DATE/TIME decoded using the column's DATFMT instead of assuming `*ISO`, PUB400-compatible `DateTimeFormatCache` | Candidate for upstream (#93) |
| Tables across several libraries sharing one journal | Candidate for upstream (#93) |
| Recovery from a pruned journal receiver (#14) | Candidate for upstream (#93) |
| `latest` journal position recovery strategy (#84) | Candidate for upstream (#93) |
| SLF4J placeholder mismatches (#56) | Candidate for upstream (#93) |
| A DDS keyed access path only keys records when the file requires unique keys, `dds.key.require.unique` (#96) | Candidate for upstream (#93) |
| Time-bounded streaming retries per kind of failure, CPF7007 member locks waited out, rejected sign-ons not retried (#107) | Popsink-only for now; tuned for an orchestrator that restarts a failed engine |
| Journal regime line at task start, journal rates in the diagnostics and as gauges, measured recovery cost in the recovery warnings (#87) | Candidate for upstream (#93) |
| A file emptied in one operation (`CLRPFM`, fast `DELETE`, `TRUNCATE`) sent as a truncate event (Popsink/data-plane#7024) | Popsink-only for now; upstream drafts the same in debezium/debezium-connector-ibmi#114 |

Already accepted upstream and no longer carried here: persist and load the incremental snapshot status (debezium/dbz#1861) and the reliable connection close that clears the prepared-statement cache (debezium/dbz#2204).

# Configuration

## IBMI Permissions

```
GRTOBJAUT OBJ(<JRNLIB>) OBJTYPE(*LIB) USER(<CDC_USER>) AUT(*EXECUTE)
GRTOBJAUT OBJ(<JRNLIB>/*ALL) OBJTYPE(*JRNRCV) USER(<CDC_USER>) AUT(*USE)
GRTOBJAUT OBJ(<JRNLIB>/<JRN>) OBJTYPE(*JRN) USER(<CDC_USER>) AUT(*USE *OBJEXIST)
```
```
GRTOBJAUT OBJ(<PROJECT_LIB>) OBJTYPE(*LIB) USER(<CDC_USER>) AUT(*EXECUTE)
GRTOBJAUT OBJ(<PROJECT_LIB>/*ALL) OBJTYPE(*FILE) USER(<CDC_USER>) AUT(*USE)
```
Where:

* `<JRNLIB>` is the library where the journal and receivers reside
* `<JRN>` is the journal name
* `<PROJECT_LIB>` is the Figaro database library
* `<CDC_USER>` is the username of the CDC service account

## Required
The following environment variables are mandatory configuration and have no default values

```
DEBEZIUM_BOOTSTRAP_SERVERS
SCHEMA_REGISTRY_URL

DEBEZIUM_REST_ADVERTISED_HOST_NAME
```

## Production

It is highly recommended that the partitions and replicaion_factor is increased for production

```
PARTITIONS=3
REPLICATION_FACTOR=3
```

# Limitations

* TODO integrate with exit program to prevent journal loss https://github.com/jhc-systems/debezium-ibmi-exitpgm
* Limited support for table changes - the journal entries for table changes are not documented so rely on fetching table structure at runtime and refetching when table change detected
* No support for remote journals and fail over
* CLOB, DBCLOB, BLOB and XML columns are captured, but a journal entry carries no lob data - only a
  pointer into the journal receiver that can only be followed on the IBM i itself - so the values are
  read back with `QSYS2.DISPLAY_JOURNAL`. Entries are read a run at a time, so the first lob entry of
  a batch pays for the ones behind it rather than each costing a query of its own. Set
  `lob.fetch=false` to skip the reads entirely: lob columns then stream as null, no extra query is
  made, and the rest of the table is unaffected.
* A file created in DDS has no SQL primary key, only the keyed access path of its `K` specifications.
  That access path is an ordering, not an identity: unless the file was created with `UNIQUE`, IBM i
  accepts any number of records sharing one key value, and keying records on it makes every keyed
  destination - a compacted topic, a merged table - keep one record per key value and drop the rest.
  The access path is therefore only used as the record key when `QSYS2.SYSFILES.ACCESS_PATH_TYPE`
  reports `KEYED UNIQUE` (IBM i 7.4 TR7 / 7.5 TR1 and later; `QSYS.QADBXREF.DBXUNQ` holds the same
  flag but reading it needs an authority the connector user often lacks); a file that allows
  duplicates streams without a record key, and the decision is logged per table. Set
  `dds.key.require.unique=false` to key records on a duplicate-allowing access path anyway, which
  is only safe when the key is known to be unique in practice. Files with a real SQL primary key
  are unaffected. Note that a table that loses its key
  changes the key of its topic, so a destination loaded from it has to be re-loaded, and its records
  are no longer pinned to one partition by key - check that the affected topics are single-partition
  if update ordering per record matters.
* Every journal entry of a table with a lob column also arrives owning a pointer handle on the IBM i,
  whether or not the lob data is read. Handles are only released when the job that requested them
  ends, and returning them individually would cost a round trip per entry, so they are counted and
  freed together once `journal.pointer.handle.threshold` (default 50000) have accumulated, by
  replacing the connection so that the next retrieve runs in a different host server job. Nothing on
  the system is cancelled or ended - the connection is simply re-established, transparently. Lower it
  on a system with a constrained job storage limit.

# Problems

## running with a self signed certificate

To configure a custom truststore for the secure journal connection, set both
`journal.ssl.truststore.location` and `journal.ssl.truststore.password`. These
are independent of the JDBC properties `driver.tls truststore` and
`driver.tls truststore password`; the same truststore may be used for both.
If neither journal property is set, the journal connection retains its existing
JVM default trust behaviour, even when a JDBC truststore is configured. Store
passwords securely, for example using a Kafka Connect configuration provider.

capture your ca cert normally the bottom of the output:
`openssl s_client -showcerts -connect <host>:9471`

between the last pair of `-----BEGIN CERTIFICATE-----` and end and save it to iseries-cert.pem
	

If using docker simply mount your certs at /var/tls

If running natively import the cert
	
	keytool -import -noprompt -alias iseries-cert  -storepass changeit -keystore /usr/lib/jvm/java-1.17.0-openjdk-amd64/lib/security/cacerts -file iseries-cert.pem

## Journals deleted

### Journal position no longer available

If the connector has been down longer than the source keeps its journal receivers, its committed offset
points at a receiver that has since been pruned/rotated. On restart the connector cannot resolve that
position. This is a **non-transient** condition — the receiver will never come back — so retrying the
engine only delays an inevitable failure.

The same thing happens *while streaming*, e.g. when the journal or its receivers are deleted under a
running connector. Both cases apply the same recovery strategy; earlier versions silently reset
streaming to the earliest available receiver instead, which lost data without failing.

Three things are done to keep this from turning into a silent crash-loop:

* A pruned receiver is told apart from a transient RPC/connection error. Only the former is treated as
  "position lost"; a transient failure is retried as before.
* **Nothing resets the offset until the position is confirmed gone.** Before any mid-stream recovery the
  position is looked up in the journal's live receiver chain; if its receiver is still there and the
  offset falls inside that receiver, the poll is simply retried. A range the connector resolved badly
  reports itself exactly like a pruned receiver does (the server answers `CPF7054`, "last < first, or an
  offset that does not belong to the journal"), and recovering from one of those re-reads the whole
  retained journal to recover nothing — which is what used to throw a caught-up connector tens of
  millions of entries back every time a journal receiver rolled. A refused range is now recalculated on
  the next poll instead, and only reaches recovery if the receiver chain says the position really has
  gone. A failure to read the chain counts as "still available", so a connection problem can never
  produce a reset.
* The `journal.unavailable.position.recovery` option controls what happens when the stored position is
  gone:

  | value | behaviour |
  | --- | --- |
  | `fail` (default) | Stop with a distinct, non-transient error (marker `IBMI_OFFSET_NO_LONGER_AVAILABLE`) so an orchestrator can reset the offset / trigger a snapshot / alert, rather than retry to death. |
  | `snapshot` | Reset the offset and let the configured `snapshot.mode` take a fresh snapshot to re-establish table state, then resume streaming from the current journal position. Use with `snapshot.mode=initial`/`always`/`when_needed`. A snapshot cannot be started from the streaming thread, so when the position is lost mid-stream the task fails with the same marker and the snapshot is taken by the startup recovery on the next start. |
  | `earliest` | Reset streaming to the earliest available journal receiver and continue. Intended for streaming-only / `no_data` connectors. Changes between the lost position and the earliest available receiver are **unrecoverable** and a loud warning is logged. Its cost scales with retention x journal rate: everything already delivered is re-read. On a busy journal this is effectively a denial of service against yourself - see below. |
  | `latest` | Reset streaming to the current journal head and continue, replaying nothing. Recommended for streaming-only / `no_data` connectors. Changes between the lost position and the head are **unrecoverable** and a loud warning is logged - exactly the same gap as `earliest`, without the replay. Requires `errors.tolerance=all` - see below. |

  Mid-stream recovery is bounded in time, then the task stops rather than looping forever (see
  [Streaming retries](#streaming-retries)). A position that
  no longer exists is not retriable and stops the task; to have the engine restart on that too, set
  `errors.max.retries` together with `custom.retriable.exception=.*IBMI_OFFSET_NO_LONGER_AVAILABLE.*`.

  Setting `snapshot.mode=when_needed` also triggers Debezium core's own re-snapshot-on-data-error path,
  which is equivalent to `journal.unavailable.position.recovery=snapshot`.

  `latest` does not recover the gap, it *declares* it, so it is only accepted together with Kafka
  Connect's `errors.tolerance=all`. With any other tolerance - including Connect's default `none` - the
  connector refuses to start with an `IllegalStateException` naming both settings, rather than
  discovering the contradiction at the first pruned receiver, when it would already have cost data.
  Where a dropped record is not acceptable, `snapshot` is the safe recovery: it fills the gap instead
  of skipping it.

Before any strategy is applied, a `WARN` states what the recovery costs, measured against the receiver
chain at that moment: the entries no retained receiver holds any more (lost under every strategy), what
`earliest` re-reads, what `latest` skips, the retention window and roll cadence, and the time `earliest`
needs to return to the head at the rates the diagnostics last measured - projected only when the connector
was then reading full buffers, since a connector keeping up reads what the journal produces and says
nothing of how fast it can re-read. Re-reading is duplicates, a hole is data loss, and telling the two
apart used to mean parsing the receiver list a failure dumped. The `DATA GAP` warning only calls entries
unrecoverable when the chain shows some are missing: a pruned receiver whose successor starts with the
very next entry loses nothing, a lost position whose sequence number still falls inside the chain is
reported as apparently retained, and a chain that cannot be read, or whose head is below the lost
position (a journal recreated or its sequence reset), is reported as not measured.

Data already lost from pruned receivers cannot be recovered via CDC; recovery is about getting the
connector healthy again, not replaying the gap. Ad-hoc snapshots (both incremental and blocking) are
also supported via the signalling channel.

`earliest` and `latest` therefore leave the same gap: entries between the lost position and the resume
point are gone either way. What `earliest` adds is re-reading everything the target already has. On a
measured deployment with 2.7 days of retention and ~15 000 entries/s, `earliest` reset the connector
3.5 billion entries behind and it needed ~8 days to return to where it already was - longer than the
retention window, so it could never catch up. Prefer `latest` unless the journal is low-volume and you
specifically want the retained entries replayed.

### Blocking-snapshot pause safety

An ad-hoc **blocking** snapshot is a cooperative handshake: the coordinator pauses streaming and waits
for the streaming thread to acknowledge before the snapshot starts, then resumes it when the snapshot
finishes. The streaming thread only reaches those handshake points between journal polls, so three wedges
are possible while the connector still reports `live`: a requested pause is never honored (the thread
keeps draining a large shared-journal block, issue #27), a finished snapshot never resumes streaming
(#27), or both sides sit on "paused" with no snapshot running at all (#74). Three safeguards prevent
this:

* The journal-drain loop breaks out as soon as a blocking-snapshot pause is requested, so the pause is
  honored within one journal entry rather than after a whole block.
* While paused, the streaming thread polls the coordinator's pause flag and re-acknowledges the pause
  every 250 ms instead of parking on the coordinator's condition variable. Parking there deadlocks when
  the orchestrator queues per-table backfills: the single-threaded blocking-snapshot executor starts the
  next queued snapshot before the woken streaming thread can re-read the flag, so the thread parks again
  while that snapshot waits forever for an acknowledgement it will never get. Re-acknowledging also means
  a snapshot requested while streaming is already paused still runs, instead of being silently dropped.
* `blocking.snapshot.pause.timeout.ms` (default `120000`) bounds how long the handshake may stay stuck in
  any of the three states above — including "paused with no snapshot running", which is invisible to a
  check that only compares the two views against each other. Past that, the `WatchDog` fails the task
  with a retriable error and Debezium restarts it (bounded by `errors.max.retries`), clearing the wedge
  instead of stalling silently — a loud, logged restart rather than an in-place rescue, because
  interrupting the wedged thread cannot reliably resync the handshake. The snapshot itself is never
  bounded by this timeout: a blocking snapshot may run for hours.

> Not to be confused with a stale JDBC connection detected mid-snapshot, which is a connection-liveness
> issue rather than offset/position recovery.

## Streaming retries

Every failure the streaming loop retries goes through one policy, bounded by **time** rather than by a
count of attempts. A retry window opens at the first failed poll and closes at the next successful one;
each failure is measured from the start of the window against the budget of its own kind:

| Failure | While retrying | ERROR after | Gives up after |
| --- | --- | --- | --- |
| A journaled member locked by another job (**CPF7007**) | waits, keeps the connection | 1 hour | `journal.lock.timeout.ms` (default 8 hours) |
| The IBM i unreachable (`IOException`, `SQLNonTransientConnectionException`, a call the watchdog interrupted) | reconnects | 15 minutes | `connection.retry.timeout.ms` (default 2 hours) |
| A journal position the server refuses while it is still in the receiver chain | resolves the range again | 5 minutes | 15 minutes |
| Anything else | retries | at once | 5 minutes |
| The sign-on rejected (wrong or expired password, disabled profile, missing authority) | — | at once | at once |

The backoff between attempts grows from `poll.interval.ms` to 8 times it. A failure is logged with its
stack trace when the window opens (or when the kind of failure changes), then summarised every 5
minutes, at WARN until the wait passes its ERROR threshold and at ERROR after it; the recovery is logged
at INFO. Because each budget is finite and measured from the start of the window, a stream that keeps
failing stops by the largest budget even when the kind of failure keeps changing: a permanent failure
that looks transient is never retried forever.

When a budget is spent the task stops with an error naming the failure and the setting that bounds it.
That error is **never retried by Debezium**, even when a lost connection is in its cause chain, so
`errors.max.retries` does not run the same retries a second time on top of the loop's; the orchestrator
decides what happens next (Popsink restarts the process). `errors.max.retries` still applies to the
failures the loop does not retry: task start, snapshots, and a stuck blocking-snapshot handshake.

**Member locks.** A job holding a lock on a journaled member — typically a nightly reorganise, clear or
save — makes the journal call fail with CPF7007 for every table of the source, not just the locked one.
The lock clears on its own, so it gets the longest budget: no restart, no reconnect, no re-delivered
batch. The budget is there for a job that never releases its lock. Raise it if your batch windows run
longer than 8 hours.

**Rejected sign-ons** are not retried at all, by the streaming loop or by Debezium: reconnecting reports
them as an `IOException`, but no retry can fix them, and each attempt is one more failed sign-on counted
towards the system's limit (`QMAXSIGN`), which can disable the profile.

## Files emptied in one operation

IBM i journals no row delete when a file is emptied in one operation, only one file-level entry (measured
on IBM i 7.5 by `RetrieveJournalClearIT`):

| Operation | Journal entry |
|---|---|
| `CLRPFM`; `DELETE` without `WHERE` or `TRUNCATE TABLE` outside commitment control | `F.CR`, member cleared |
| `DELETE` without `WHERE` under commitment control | `D.CG`, change type `3` |
| `TRUNCATE TABLE` under commitment control | `D.CG`, change type `8` |

A `DELETE` without `WHERE` only takes this path above the fast-delete threshold (QAQQINI
`SQL_FAST_DELETE_ROW_COUNT`); below it, it deletes row by row.

Each becomes a Debezium truncate event (`op=t`, no key, no `before` or `after`), which Debezium's
default `skipped.operations=t` drops: set `skipped.operations=none` to send it. Without it, a destination
keeps every row the source emptied. The truncate takes the place of the clear among the row changes:
under `transaction.management` it waits for its commit and a rollback drops it; without it, it is sent
in journal order like the row changes, so a clear rolled back afterwards still empties the destination.

A truncate empties the whole table, so the clear of one member of a multi-member file is not sent: a
WARN names the table, the member and the member count, and the rows of that member stay at the
destination.

## Tables that cannot be captured

A table listed in `table.include.list` cannot be streamed at all when it does not exist, when it has no
journal (never `STRJRNPF`'d), or when it is an **SQL view** — a view has no journal of its own and the
IBM i journal RPC calls only accept physical files. Every case below is logged at **ERROR** level.

**A table that does not exist is always dropped**, whatever `errors.tolerance` is set to, because
Debezium ignores `table.include.list` entries with no matching table everywhere else (the snapshot
discovers tables from the catalog).

For a table that *does* exist but has no journal, `errors.tolerance` decides:

| value | behaviour |
| --- | --- |
| `none` (default) | Startup fails, so the misconfiguration has to be fixed (or the table removed from the include list) rather than silently never streaming. |
| `all` | The table is left out of the journal filters; the remaining tables stream as usual. |

Two things stay fatal even with `all`, because they are not "one bad table": tables spanning more than
one journal (the offset model is single-journal), and an include list where *no* table can be captured —
an empty filter list would otherwise be read as "no include list", i.e. stream the whole library.

Missing tables and views come from `QSYS2.SYSTABLES` before any RPC call (`TABLE_TYPE = 'V'` is a view);
an unjournaled table shows up when its journal is resolved. That catalog lookup is deliberately loose —
long or system name, any case, and `SYSTEM_TABLE_NAME` may come back delimited (`"Vue10002"`) — because a
miss drops the table. If the lookup itself fails the table is kept, so a catalog hiccup cannot silently
stop a healthy table from being captured.

Snapshots already skipped both (table discovery asks for `TABLE` only), so this is about the streaming
side.

**A physical file with no member** (typically an empty source file such as `QCMDSRC` swept in by a
library-wide include list) is listed by the catalog like any table, but every SQL access to it fails
with `SQL0204 *FIRST in *N type *MEM not found`. With `none` the snapshot fails on it, and the error
names the table and `errors.tolerance=all`; with `all` it is dropped from the snapshot at ERROR level
(files without a row in `QSYS2.SYSPARTITIONSTAT`) and the other tables are snapshotted as usual.

> `errors.tolerance` is the same property name and the same `none`/`all` values as Kafka Connect's own,
> which governs converter/transform/producer errors; the setting is shared and the intent is the same.

## Catching up

The journal is read a block at a time with `QjoRetrieveJournalEntries`; a call takes longer the more
bytes it returns (about 3 MB/s on a good link, under 300 KB/s seen in production).

* `buffer.size` (default 131072): the most bytes one call may return. A block that comes back full
  (`MORE_DATA_NEW_OFFSET` in the diagnostics) means the buffer, not the journal, ran out. Calls start
  at 131072 bytes; after a call that came back full the next asks for all of `buffer.size`, otherwise
  for twice what the last one returned, never under 131072 (`next buffer` in the diagnostics). The host
  spends CPU in proportion to the size asked for, not to what comes back, so a burst is read at
  `buffer.size` while a source that keeps up asks for little.
* `max.journal.timeout` (default 60000 ms): how long the streaming thread may go without progress,
  which bounds one call. A buffer that cannot be filled within it never delivers, so raise the two
  together (16 MiB at 300 KB/s needs about 60 s; give it 120 s).
* `journal.prefetch` (default true): the call for the next block is issued in the background while the
  current one is decoded and dispatched, hiding the round trip behind the processing for a second
  buffer's worth of heap.
* `journal.read.connections.max` (default 1): the most connections a source that is behind reads the
  journal on at once, the main one included (Popsink/data-plane#6878). Two calls on one connection run one
  after the other in its host job, and one connection reads no faster than its TCP stream (about 3 MB/s at
  a 130 ms round trip on PUB400). Once a call comes back full with at least
  `journal.read.connections.backlog.buffers` buffers left in its range, the rest is cut into consecutive
  sub-ranges by sequence number, each three quarters of what a full buffer covers, and a call for each runs
  on a connection of its own. Entries are still delivered in journal order and the offset only moves over
  what has been delivered. A sub-range that fills its buffer has its rest read before the next one, and the
  sub-ranges cut after it are shorter; one read to its end in under half a buffer doubles them. On a caching
  journal the receiver the head is on is never cut (its end is not proven). Each connection is a host job
  (`QZRCSRVS`) holding temporary storage of about twice `buffer.size`, and up to this many buffers are
  fetched ahead, so plan heap for `journal.read.connections.max + 1` buffers. Needs `journal.prefetch`; 1
  reads on the main connection only. It helps only where one connection is the limit; see "Reading a
  backlog over several connections" below for when to enable it, measured.
* `journal.read.connections.backlog.buffers` (default 2): the buffers a catch-up must have left in its
  range to read on a second connection, and on each further one: one connection, plus one per this many
  buffers left, up to the maximum. Below it the rest of the range is read one call at a time, so a source at
  the head or a short burst stays on the main connection, and the end of a catch-up drops back to one.
* `journal.read.connections.initial` (default 2, never more than the maximum, so none with the default
  maximum of 1): how many connections, the main one included, are opened in the background when the task
  starts, since a backlog often follows a restart and a sign-on takes about
  a second. Any connection other than the main one is closed after two minutes unused, so an idle source
  keeps the main connection only; they show as `extra read connections` in the diagnostics. A connection
  that fails, to open or during a call, is left alone for two minutes, and the rest of the range is worked
  out again from the position (the blocks already fetched after the failed one are fetched again), so a
  host refusing more sessions slows the catch-up instead of failing it. A connection unused for over a
  minute is pinged before its next call, as the main one is, and replaced if it does not answer.

**Reading a backlog over several connections: when to enable it.** Off by default
(`journal.read.connections.max=1`): a source on a usual link, such as PUB400.COM at a 29 ms round trip,
reads on one connection with no extra host job, and that is the fastest there. The other two defaults are
the ones to keep once `max` is raised, so enabling it takes that one property. Measured on PUB400 on 2026-12-10 (Popsink/data-plane#6878): a backlog of
30,000 rows of `CHAR(1000)` (38.4 MB of journal), `buffer.size` 4 MiB, the extra connections already open,
median time to read it all. The 129 ms round trip is PUB400's 29 ms plus 100 ms added with `netem`:

| Round trip | `backlog.buffers` | 1 connection | 2 connections | 4 connections |
|---|---|---|---|---|
| 29 ms | 4 | 2.65 s (14.5 MB/s) | 2.59 s | 3.65 s (slower) |
| 129 ms | 4 | 10.1 s (3.8 MB/s) | 12.0 s | 7.3 s (1.4×) |
| 129 ms | 1 | 11.5 s | 9.3 s, either ~6.3 s or ~12.5 s | 5.2 s (2.2×) |
| 129 ms | 2, 5 rounds | 8.0 s | | 5.0 s (1.6×) |
| 129 ms | 1, 5 rounds | 8.3 s | | 4.7 s (1.75×) |

(One connection's rate moved between series, 3.8 to 4.8 MB/s: compare within a row.)

* Enable it only for a source whose catch-up is bound by one connection: a long round trip (about 100 ms or
  more), and the diagnostics line showing a full buffer every call with `waited` close to `rpc` and a low
  `link rate`. On a short round trip one connection already fills the link and more only add calls.
* Raise the host's TCP buffers first when the diagnostics show tens of KB `in flight per round trip`
  (`CHGTCPA TCPSNDBUF`, see above): it lifts every connection's rate at no cost in host jobs. Changing the
  connector side's socket receive buffer does not help; the window it advertises is already far larger than
  what the host sends.
* Use 4 connections, not 2. The reader takes blocks in journal order, so when one call stalls (seen at 2–5 s
  on PUB400) it waits; with 2 connections nothing covers for it, and a run was as often slower than one
  connection as faster. With 4 the stalls were absorbed in every run.
* Keep `journal.read.connections.backlog.buffers` at 2. At 4, a backlog of 9 buffers never used more than
  3 connections, and its last ~4 buffers were read one call at a time on the main connection (1.4×
  instead of 1.6–2.2×); 1 measured within noise of 2, and opens connections for shorter bursts.
* Configuration for such a source: `journal.read.connections.max=4`, the rest at its defaults
  (`backlog.buffers=2`, `initial=2`, `journal.prefetch=true`).
* Budget for it: up to `max` host jobs (`QZRCSRVS`) per source while it catches up, each holding about
  `2 × buffer.size` of temporary storage on the host; `max + 1` buffers of `buffer.size` of heap; `initial`
  connections for the first two minutes after every start, even with no backlog. Behind an SSH tunnel
  they are more forwarded channels of the pod's one SSH session, not more sessions. An idle source goes
  back to one connection after two minutes.
* Check it worked: `extra read connections` in the diagnostics line during a catch-up, and the `read` and
  `catch-up` rates against those of the same source before.

These are PUB400 figures with a simulated round trip, and the run-to-run spread is large (one connection
took between 7 s and 23 s for the same backlog). Compare 1 and 4 connections on the real source before
rolling it out.

The `Current position diagnostics` line, every five minutes, shows for the last block `rpc` (the call),
`waited` (how long the streaming thread actually stood still) and `consumed` (walking and dispatching
the previous block). `waited` close to `rpc` means the read is wire bound; `consumed` dominating means
the pipeline works and the downstream is the limit. The same line times a `small call` (all round
trip) and derives the `link rate` and the bytes `in flight per round trip`: a low rate with tens of KB
in flight over a long round trip is a TCP window, not a slow network. An IBM i ships with 64 KiB
buffers (`CHGTCPA TCPSNDBUF`/`TCPRCVBUF`), about 320 KB/s at 200 ms whatever `buffer.size` is; raise
them on the host.

From its second sample the same line derives the rates between two samples: journal `production`,
connector `read`, their difference `closing` (negative while the lag grows), and the `catch-up` time at
that rate. They are also exposed as `JournalProductionRate`, `JournalReadRate` and `JournalClosingRate`
(entries per second). A sample across an offset reset or a sequence reset measures nothing; the gauges
keep their last measured values.

At task start one `INFO` line states the journal regime and what the retained chain holds:

```
Journal LIB/QSQJRN: caching=true, head=proven by the read, cacheWait=25000ms,
  additionalDelay=0ms, effectiveHeadDelay=25000ms, receivers=424, retention=64.7h, retainedEntries=3525020805,
  averageProduction=15129/s, medianRoll=7.3min, oldest=RCVLIB/RCV0001, attached=RCVLIB/RCV0424
```

`effectiveHeadDelay` is how far behind live the head may be held (`journal.additional.delay`, plus the
system's journal cache wait on a caching journal). A journal that does not cache is read on the timer;
fast-rolling receivers on a caching journal are what exposed connectors to the reset of issue #79.

On a caching journal the server only returns an entry once the journal cache has written it out, and answers
"no entries", or a short block, for what it still holds (issue #103). The read asks for the range up to the live
head and proves the head itself: entries leave the cache in sequence order, so on the attached receiver the
position moves only as far as the last entry the server returned, and the next read starts there. A receiver
change writes the cache out, so a range on a detached receiver is read to its end. While the captured tables
are quiet the position waits at their last entry, at worst at the end of the receiver before the attached one
(Popsink/data-plane#6400). There is one journal-entry call per poll and catch-up is bounded by `buffer.size`
alone (Popsink/data-plane#6877); a range on the attached receiver is not cut at `max.entries`. The diagnostics
line says whether the last read was `at readable head`, and `behind` is zero then: what lies between the
position and live is still in the cache or belongs to no captured table.

When the lag (`behind`, `JournalBehind`) has grown for three consecutive samples with a full buffer
every call, the connector logs `CANNOT CATCH UP` at WARN and exposes the count as
`JournalBehindGrowthSamples`: it reads as fast as the buffer and link allow and the journal still
grows faster, so it will drift out of the retained receivers (see "Journals deleted").
### Journal entries that cannot be processed

A journal entry the connector cannot decode or dispatch is skipped with one **ERROR** line naming the offset,
table, RRN, journal code and entry type, and the position moves past it. A single field that cannot be decoded
(a blank-filled numeric, say) does not cost the row: it is read as null and logged at **WARN** with the column
name, once per row-count decade. Both lines end with the row's **record image in hex** (the bytes after the
journal entry's 16-byte length prefix, capped at 4 KiB), so the offending column can be checked by hand from the
log alone: slice `2 * byteLength` hex characters per column in table-format order. `4040…` is an uninitialised
field, random bytes are corruption, a valid-looking pattern that is shifted means the table format changed
after the entry was journaled. The RRN is what the customer needs to locate the row.

### Control characters in text columns

A control, format, private-use, surrogate or unassigned character in a text value is replaced with `?` and the
value delivered: the row and the column are not lost, but a consumer cannot tell a substituted `?` from a
genuine one. The first value altered in a column is logged once at **WARN** (`replaced N control character(s)
with '?' in column …`), naming the table and, for a journal row, the offset, RRN, member, journal code, entry
type and commit cycle; a snapshot row names only its table. After that the log carries at most one summary a
minute per task (`… in N more value(s) over the last 60s [LIB.TABLE.COLUMN: …]`), and every altered value
at **DEBUG** under `io.debezium.connector.db2as400.As400ValueConverters`. The summary goes out with the next
altered value, so values altered in the last minute before the rewrites stop show only in the counter and at
DEBUG.

The streaming metrics MBean counts them since the task started: `SanitisedValues` (total, snapshot included)
and `SanitisedValuesByColumn` (`LIBRARY.TABLE.COLUMN` → count). A recurring rewrite on a fixed set of columns
usually means their CCSID is wrong (see "CCSID") or that they hold binary data.

## Memory

Recommended minimum memory 1GB

This can either be configured with cloud resources or using `JAVA_OPTIONS=-Xmx1g`

## Tracing

```
DEBEZIUM_


```

```
producer.interceptor.classes=brave.kafka.interceptor.TracingProducerInterceptor
consumer.interceptor.classes=brave.kafka.interceptor.TracingConsumerInterceptor

producer.zipkin.sender.type=KAFKA
producer.zipkin.local.service_name=ksql
producer.zipkin.bootstrap.servers=mskafka:9092
```

# Configuring the CDC

## Use the REST interface to post a new connector

Create a new connector configuration `connector-name.json`:

`curl -i -X POST -H "Accept:application/json" -H "Content-Type:application/json" http://localhost:8083/connectors/ -d '@./connector-name.json'`

file connector-name.json:

```
{
  "name": "connector-name",
  "config": {
    "connector.class": "io.debezium.connector.db2as400.As400RpcConnector",
    "sanitize.field.names": "true",
    "tasks.max": "1",
    "database.hostname": "ibmiserver",
    "database.dbname": "database name",
    "database.schema": "SCHEMA",
    "database.user": "xxx",
    "database.password": "xxx",
    "port": "",
    "secure": true
    "poll.interval.ms": "2000",
    "transforms": "unwrap",
    "transforms.unwrap.delete.handling.mode": "rewrite",
    "transforms.unwrap.drop.tombstones": "false",
    "transforms.unwrap.type": "io.debezium.transforms.ExtractNewRecordState",
    "table.include.list": "SCHEMA.TABLE1",
    "snapshot.mode": "initial",

    "key.converter.schema.registry.url": "http://schema-registry:8081",
    "value.converter.schema.registry.url": "http://schema-registry:8081",
    "key.converter": "io.confluent.connect.avro.AvroConverter",
    "value.converter": "io.confluent.connect.avro.AvroConverter",

    "snapshot.max.threads": 4
  }
}
```


Note the `dbname` can be blank and will be used as part of the jdbc connect string : `dbc://hostname/dbname`


Optional:

```
    "driver.socket timeout": "300000",
    "driver.keep alive": "true",
    "driver.thread used": "false"
```
the above help with connections that can be blocked (firewalled) or dropped due to vpn issues

## CCSID

Character conversion is always done against the CCSID of the **remote IBM i**, never one inferred from
the connector's own locale. jt400's `new AS400Text(length)` constructor falls back to
`ExecutionEnvironment.getBestGuessAS400Ccsid()`, which derives a CCSID from the JVM's default locale -
so a connector container defaulting to `en_US` reading a French or Japanese system would encode journal
API parameters with the wrong EBCDIC page and decode journal headers and record images into mojibake.
Every character `AS400DataType` is therefore built through `As400TextFactory`, which pins the CCSID the
system itself reports at sign-on (`AS400.getCcsid()`).

CCSIDs are resolved in this order:

1. the column's own CCSID from `qsys2.syscolumns` (remapped by `from.ccsid`/`to.ccsid` if configured);
2. the remote system CCSID, for API parameters and headers, and for any column the catalogue has no
   CCSID for (or that is tagged 65535, meaning "no translation");
3. the local locale guess - only if the system could not be reached to ask, which is logged as an error.

Unusually we have the incorrect CCSID on all our tables and the data is forced into the tables with the wrong encoding

This issue should really be corrected and the data translated but with thousands of tables and many clients all configured incorrectly this is a huge job with significant risk. Instead we have an additional pair of settings from.ccsid which is the ccsid on the table and to.ccsid which will use this ccsid instead - this is for the entire system and all tables.

`from.ccsid=65535` with a `to.ccsid` forces the untagged (`FOR BIT DATA`) `CHAR`/`VARCHAR` columns too:
they are read in `to.ccsid` as given, never the system CCSID's superset, and a column whose sample does
not read as text in it stays binary. A text decision an earlier version persisted in the offset is
re-pointed at `to.ccsid`; a binary one stays binary.


## The list of connectors

`curl -i -X GET -H "Accept:application/json" -H "Content-Type:application/json" http://localhost:8083/connectors/`

```
[connector-name]
```

## Deleting a connector

and deleted with

`curl -i -X DELETE -H "Accept:application/json" -H "Content-Type:application/json" http://localhost:8083/connectors/connector-name`

## Getting the running configuration of the connector

`curl -i -X GET -H "Accept:application/json" -H "Content-Type:application/json" http://localhost:8083/connectors/connector-name`

## Adding tables

The configuration can be updated with

`curl -i -X PUT -H "Accept:application/json" -H "Content-Type:application/json" http://localhost:8083/connectors/connector-name/config/ -d "@connector-name-config.json"`

Notes
* the `connector-name` in the url must match the `name` in the json file
* the update file only contains the inner `config`

```
{
    "connector.class": "io.debezium.connector.db2as400.As400RpcConnector",
    "sanitize.field.names": "true",
    "database.hostname": "ibmiserver",
    "database.dbname": "database name",
    "database.schema": "SCHEMA",
    "database.user": "xxx",
    "database.password": "xxx",
    "port": "",
    "poll.interval.ms": "2000",
    "transforms": "unwrap",
    "transforms.unwrap.delete.handling.mode": "rewrite",
    "transforms.unwrap.drop.tombstones": "false",
    "transforms.unwrap.type": "io.debezium.transforms.ExtractNewRecordState",
    "table.include.list": "SCHEMA.TABLE1",
    "snapshot.mode": "initial",

    "key.converter.schema.registry.url": "http://schema-registry:8081",
    "value.converter.schema.registry.url": "http://schema-registry:8081",
    "key.converter": "io.confluent.connect.avro.AvroConverter",
    "value.converter": "io.confluent.connect.avro.AvroConverter",
    "tasks.max": "1"
}
```

Here we've added TABLE2 to the list.

# monitoring

prometheus stats are avaialble on port 7071

sample prometheus stats are in

* metrics/prometheus

sample grafana charts

* metrics/grafana.txt


# Troubleshooting

See upstream project: https://github.com/debezium/debezium-connector-ibmi/tree/main/journal-parsing

## No journal entries found check journalling is enabled and set to *BOTH

`dspfd MYTABLE`

```
    File is currently journaled . . . . . . . . :            Yes
    Current or last journal . . . . . . . . . . :            MYJRN
      Library . . . . . . . . . . . . . . . . . :            MYLIB
    Journal images  . . . . . . . . . . . . . . : IMAGES     *BOTH

```

# Development

## Class diagram
https://lucid.app/lucidchart/invitations/accept/inv_b0dba11e-fb73-4bfc-9efd-1c14d7ef2642

## Testing/debugging

main class
* `org.apache.kafka.connect.cli.ConnectDistributed`

runtime argument of the configuration e.g. for
* local kafka `src/test/resources/protobuf.properties`
* remote confluent `src/test/resources/confluent.properties`

Logging - vm args `-Dlogback.configurationFile=src/test/resources/logback.xml`

## Running kafka locally
https://bitbucket.org/jhc-systems/kafka-kubernetes/src/master/docker/

## Running debezium locally

Configure the IP addresses in `conf/local.env`, `src/test/resources/protobuf.properties`, and `src/test/resources/confluent.properties` to be your IP address. If running using localhost, you can use `0.0.0.0` for each of these.

### VS Code

To run in VS Code, configure the following launch.json file, and run from the Run and Debug extension.
```
{
    // Use IntelliSense to learn about possible attributes.
    // Hover to view descriptions of existing attributes.
    // For more information, visit: https://go.microsoft.com/fwlink/?linkid=830387
    "version": "0.2.0",
    "configurations": [
        {
            "type": "java",
            "name": "Launch",
            "request": "launch",
            "mainClass": "org.apache.kafka.connect.cli.ConnectDistributed",
            "projectName": "debezium-connector-ibmi",
            "env": {},
            "args": "src/test/resources/protobuf.properties",
            "logback.configurationFile": "src/test/resources/logback.xml"
        }
    ]
}
```

## Release notes

## debezium v3.0.0

`from_ccsid` is now `from.ccsid` and `to_ccsid` is `now to.ccsid` they stay as top level config

jdbc configuration needs the prefix `driver.<parameter>` e.g. `driver.date format` it now defaults to `iso`

### 1.10.4

New configuration paramater `secure` this defaults to true

### 1.10.2

Fixes data loss bugs:
* * when receivers reset
* * after receiving a continuation offset the first entry is occasionally lost (when the next request doesn't contain a continuation offset)

### 1.9

additional configuration parameters required for avro in the submitted json

```
    "key.converter.schema.registry.url": "http://schema-registry:8081",
    "value.converter.schema.registry.url": "http://schema-registry:8081",
    "key.converter": "io.confluent.connect.avro.AvroConverter",
    "value.converter": "io.confluent.connect.avro.AvroConverter",
```

optional parameter

```
"snapshot.max.threads": 4
```

# Build

## build docker image and publish to local docker server

mvn compile jib:dockerBuild
