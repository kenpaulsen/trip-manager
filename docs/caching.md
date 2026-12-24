# Caching -- architecture, freshness, and invalidation

Read this before touching anything in `org.paulsens.trip.cache` or a DAO read path. It reflects the
2026-08 overhaul (envelope freshness, the shared `Revalidator`, the connection bulkhead, and event-driven
invalidation) that followed the 2026-08-18 request-queue incident.

![Cache architecture](cache-architecture.svg)

## The layers

| Layer | Class | What it holds |
|---|---|---|
| Typed caches | `PointCache`, `PartitionCache`, `PartitionScanCache`, `AdjacencyCache`, `SearchIndex`, `TripIndex` | Per-DAO access shapes over the shared cache; serialize/deserialize per read so every caller gets a fresh copy |
| Near cache | `NearCacheClient` | In-JVM heap of the delegate's raw strings/hashes, for `Cached.YES` reads of `t1:` keys only; 5m per-key converge-check, 24h hard bound (both runtime settings) |
| Shared cache | `ValkeyCacheClient` | ElastiCache Serverless Valkey; every instance shares it; survives restarts |
| Source of truth | DynamoDB | Always wins; every cache layer fails open to it |

Local mode swaps `ValkeyCacheClient` for `InMemoryCacheClient` (which then IS the datastore for
write-through data -- see the local-mode notes below), `TRIP_CACHE_MODE=off` swaps in `NoopCacheClient`.

## The read path

1. Every public `DAO` read takes a `Cached` flag; `NearCacheContext.call` binds it as a `ScopedValue` so
   `NearCacheClient` knows whether the heap may answer. `Cached.NO` (edit/RMW seeds, `ForEdit` variants)
   bypasses the heap. Background threads are unbound, which deliberately reads as `Cached.NO`.
2. A near-cache hit costs zero network. A miss (or `Cached.NO`) goes to Valkey; a Valkey miss runs the
   typed cache's loader against DynamoDB and writes back through.
3. DAO reads return **copies** -- the typed caches deserialize per read. Mutating a returned object does
   nothing until you save it through the DAO.

## Freshness -- one mechanism, three tiers

**Tier 1 (primary): event-driven invalidation.** Writes through the DAO invalidate exactly what they
touched (write-through + `NearCacheClient`'s remove-on-write). Out-of-band writers -- migration scripts,
console edits someone remembered to follow up, the admin Settings button -- call `DAO.invalidate(scope)`,
which clears the scope's Valkey namespaces plus this JVM's heap, then broadcasts on the
`sys:v1:cache_inval` pub/sub channel so every other instance drops its heap copies (`CacheInvalidation`;
subscribed at startup by `web/CacheInvalidationListener`, declared in the live `web.xml` after
`TripBootstrapListener`). Scopes are `DAO.CacheScope` names -- scopes, not raw prefixes, so key-layout
knowledge (person ⇒ `t1:person:` + `t1:email` + the search index) stays out of shell scripts. Trip budgets
(`t1:budget:{tripId}`, one `PointCache` entry per trip, `docs/budget.md`) are the `BUDGET` scope, and trip
expense reports (`t1:expense:{tripId}`, the same shape, `docs/expense-report.md`) the `EXPENSE` scope. The `WAIVER`
scope clears an organization's documents (`t1:waiver:{orgId}`) and every trip's signatures
(`t1:waiver_accept:{tripId}`, a `PartitionCache` per trip, `docs/waivers.md`).

**Tier 2 (backstop): soft-TTL revalidation.** Every cached value knows when it was loaded:
`PointCache` stores an envelope `"<epochMillis>|<json>"`, `PartitionCache` an in-hash `__loaded_at__`
field, the index caches a marker key. On a hit, staleness is decided **inline from data already in hand**
-- a fresh hit spawns nothing and issues no extra commands. A stale hit schedules a background reload
through `Revalidator`: per-key dedup, the global `RefreshPermits` cap (8), a distributed lock, then the
reload -- gates first, spawn last, always. The stale hit READS its answer first and schedules after: a
reload scheduled before the read can land first on a fast background thread, and the "a stale read answers
from what it found" tests then fail one run in many (all four index caches, 2026-12-09).
`CacheKeys.SOFT_TTL` is 6h (indexes 24h, content 5m); it only heals what tier 1 missed.

**A background reload is a compare-and-set, never an overwrite (2026-11).** The stale hit that schedules a
reload is very often the `Cached.NO` read a save makes just before it writes, so the reload's eventually
consistent query or scan races that save's own write-through and reads the row from BEFORE it. Every template
therefore applies what it loaded only where the cache is still what it was when the reload began:
`PointCache.applyBackgroundLoad` writes (or removes) only if the raw entry is still the stale one that scheduled
it (every put stamps a new envelope); `PartitionCache.mergeLoaderResult` overlays a loader row only onto a field
that still equals the pre-load snapshot; `PartitionScanCache` snapshots every registered partition before the
scan (the registry set `<loadedKey>:parts` names them) and then, per field, writes the scanned row or removes a
row the scan no longer returns only if the field is unchanged since the snapshot. Before this an unconditional
overlay put a revoked privilege back for a day (and the next grant, reading the stale holders, wrote the revoked
person into the table), and a scan-cache rebuild never removed anything, so a deleted content block a racing
rebuild had put back was served until someone cleared the caches. The compare and the write are two commands,
not one atomic step; the window left is the microseconds between them, not the length of a table scan.

Two things the compare alone gets wrong, and what covers each:

- **A key dropped during the load is a cold load.** A whole key going away (`PartitionCache.recover` after a
  failed write-through, an `invalidate`, the admin Clear caches) leaves every field missing, exactly what
  "each of these rows was removed during the load" looks like. Taken that way the reload would write nothing
  back and still mark the cache loaded: an authoritative empty answer until the soft TTL. So `PartitionCache`
  treats a loaded sentinel that was in the snapshot and is gone after the load as a drop; a COLD load over rows
  that were only written through has no sentinel, so it relies on a mark field (`__load_mark__:<id>`, a meta field
  like the sentinel: no reader takes it for a row) and treats that field's absence after the load as the drop. It
  reuses a mark another cold load left (running or failed) and plants one only when there is none, the way the scan
  cache reuses its epoch; the mark is never removed, since only a drop may take it. And
  `PartitionScanCache` plants an epoch member in its registry set at snapshot time and trusts the snapshot only
  while that member is still there (every drop takes the registry with it; a write-through after the drop
  re-creates the registry, but without the epoch). A dropped load is merged onto an EMPTY snapshot: every
  loaded row is written, except over a field a write-through has filled since the drop.
- **The loader behind a `PartitionScanCache` scans with `consistentRead(true)`.** The snapshot only protects a write
  that lands DURING the scan. A row written just before it is in the snapshot, unchanged, and an eventually consistent
  scan may not return it yet, so the rebuild would remove it and mark the cache loaded without it. All six loaders
  (privileges, config, templates, content, organizations, lodging accommodations; media left them for its albums,
  below) therefore ask for a strongly consistent scan, through the one `JsonRows.scanAll`, which fixes
  `consistentRead(true)` so that no loader can leave it out; these are small tables scanned once per soft TTL, so
  twice the read units is nothing. `PartitionCache`'s per-partition queries are still eventually consistent, except
  the waiver signatures' (`WaiverDAO`): a signature hidden by a reload would refuse that traveler's registration until
  the next soft TTL, so that one loader queries strongly consistently.

**A lost version check refreshes the cached row (2026-11).** The versioned DAOs (family, budget, expense
report, organization, payment processor config, waiver document, the five lodging rows) answer a
`ConditionalCheckFailedException` with "reload and try again", and that reload reads the cache. A cache entry
still at the losing version (a write-through that failed: `PointCache.put` and `PartitionScanCache.put`
deliberately survive it, and `PartitionCache.recover`'s key drop can fail the same way) made every retry lose
again until the soft TTL. So every conflict handler calls the one `VersionedWrites.recacheStored` before
rethrowing: it re-reads the stored row and puts it into the cache. A reload, never a removal, because in local
mode the cache is the store. The re-read is a STRONGLY CONSISTENT `GetItem`, made inside the helper so no DAO
can leave it out: the winner has usually just written the new version through to this cache, and a default
read landing on a replica that has not caught up would replace it with the version that lost.

**"Not found" is cached too (2026-12-07).** A row that does not exist used to cost a DynamoDB read on every
lookup: a trip with no budget on every budget read, an implicit chat member (family, trip viewer, a site admin who
never posted) on every poll, a mail recipient outside the site on every send. Such an answer is now an
`AbsentMarker`, `"<epochMillis>|"` (the `PointCache` envelope with no JSON after the bar), in two places:

- `PointCache` with `cacheMisses(true)`: person, trip, trip event, family, budget, expense report and chat channel.
  Not the access-token cache: its ids are whatever a caller presents, and a marker per made-up token is junk.
- `t1:email:miss:{email}`, one string key per address no person has. Keys, not fields of `t1:email`, because
  only a key can expire, and the addresses come from anyone.

A marker is written only with `putValueIfAbsent` (`SET NX`): the read that
found nothing may have raced a save, and a plain set would overwrite that save's write-through and hide the new
row. Every save overwrites a marker the way it overwrites a value. A marker is stale after `MISS_SOFT_TTL` (5m,
not 6h: it is wrong only when a write-through failed or a script wrote the row) and is then still served while a
background reload replaces it, under the same gates and compare-before-write as any other reload. It expires after
`MISS_GC_TTL` (1h) unless reads keep re-stamping it, which bounds markers for junk ids. The email markers are read
only after the `t1:email` mapping misses, so a marker a racing lookup planted never hides a mapped person.

Chat memberships need no marker: they are a `PartitionCache` per channel (`chat:v1:members:{channelId}`, field =
person id), and a LOADED partition answers "no row" for anyone it does not hold, as every partition cache does. The
same load serves the roster that every trip-chat send lists (`ChatNotifications`), the roster page, support chat and
the daily digest, which each queried the table before. Saves write through, and `purgeChannel` drops the partition.
A row written outside the DAO shows up at the 6h soft TTL, not a marker's 5m. A guest's channel ids ("My Chats", the
`person:{personId}` reverse rows) are an `AdjacencyCache` (`chat:v1:guestch:{personId}:c`), written through by
`addGuestChannel` and `removeGuestChannel`. Both loaders query with `consistentRead(true)`: these rows authorize
(REMOVED, guest, muted), a load overlays its row onto any field unchanged since its snapshot, and an adjacency load
removes whatever it held that the load does not return, even on a first load. Twice the read units, on a cold or
soft-stale load only.

Only a definite "no such row" becomes a marker (or an empty loaded partition). A loader lets a store failure
PROPAGATE (`JsonRows.get`), and a fail-open catch sits outside the cache (`ChatDAO.getChannel`, `getMembership`):
caught inside, an outage would be remembered as
"absent". A row that exists but cannot be parsed reads as absent either way, and is cached as such; a repair
script clears its scope as usual.

*Rolling back* past this change: an older build reads a `PointCache` marker as an unparseable value (an ERROR log
and a load per read, until the marker's 1h expiry). The hot buffer's
`~watermark` entry is safe on an older build: it parses as message 0 there, and every read it would answer is one
the watermark vouches for.

*Deploying the chat partition caches* (and rolling back): the old membership hashes (`chat:v1:mem:*`, which held
marker fields and partial rows) are no longer read or written by this build: they are dead and can be deleted any
time. An older build reads and writes only those, and this one only `chat:v1:members:*` and `chat:v1:guestch:*`, so a
membership or guest row one build saves during the blue/green overlap (or while rolled back) reaches the table but not
the other build's cache, until the 6h soft TTL. Once traffic has shifted, and again after rolling forward from a
rollback, clear the `CHAT_MEMBERS` scope (or "Clear caches" on admin Settings, which includes it: these two prefixes
are pure copies of `chat_members`, unlike the buffers, drafts and cursors elsewhere under `chat:`, which no clear
touches). The next read reloads each from the table. After a rollback, delete `chat:v1:mem:*` by hand, which the older
build would otherwise serve as it stood at the deploy: no scope covers the retired keys.

**Tier 3 (hygiene): `GC_TTL`** (7 days) bounds abandoned keys. Never the coherence mechanism.

The envelope is why the 2026-08-18 incident cannot recur in kind: the old `PointCache` probed a sibling
`:at` key from a spawned thread on *every hit*, ahead of every gate, so probe volume scaled with hit rate
-- ~7,100 commands/sec once the near cache made hits heap-speed -- and overran the shared connection's
queue. Legacy (un-enveloped) values still parse: they read as stale-once and rewrite themselves enveloped.

**Why the near-cache health check still exists at all:** the broadcast fires only for *deliberate*
invalidations -- ordinary write-through does not publish per-key events. A write from another JVM (a CLI
tool with `TRIP_VALKEY_URI` set, a future second task) updates Valkey and that JVM's heap only; this
JVM's heap converges at the next health check (default 5m, `cache.near.checkSeconds`). The near-cache
TTL (default 24h, `cache.near.ttlSeconds`) is the absolute bound should both the event and the check
path fail. The heap map is deliberately unbounded -- the `t1:` keyspace is a few MB by construction; note
expiry is lazy-on-read, so if the keyspace ever grows real (many tenants), the fix is a size cap with
eviction, not a shorter TTL.

## The people search index

`PersonDAO` searches through one `SearchIndex` (`t1:idx:people:v3`), PARTITIONED by the first two characters of each
token: a sorted set of `token|personId` entries per partition (`t1:idx:people:v3:<two chars>`) that `SearchIndex` can
only look up by PREFIX, plus ONE hash `t1:idx:people:v3:parts` whose field per partition is the epoch millis that
partition was last fully loaded. The tokens are `PersonMatch.indexTokens`: every SUFFIX of the first name, last name,
nickname and the cell's digits, plus the whole email, none shorter than two characters. A prefix lookup over suffixes
is a contains lookup, so "ulse" finds Paulsen and "5309" finds (555) 867-5309, while email stays prefix-only by owner
decision ("gmail" would match half the site). `PersonMatch` also holds the matcher the results are filtered through
and that every in-memory people list uses (`PersonCommands.listOrSearch`), so the directory search and the pages
agree.

**Two-character minimum (owner decision 2026-11-24).** Every people search refuses a query whose LONGEST word (digits
only when phone-like) is under two characters (`PersonMatch.tooShort`; "K Paulsen" is fine, "K" is not). Pages show
"Type at least 2 characters to search." (`PeopleResult.tooShort`, `CheckinCommands.Lookup.tooShort`; the searches
behind a Find button answer a plain list, so their pages read `people.queryTooShort(query)` for the same hint), the
people pickers take `minQueryLength` from `people.minQueryLength`, `GET /api/people` answers an empty list, and both
apps hint before calling it.
Since a one-character lookup never happens, one-character suffixes are not stored, and the two-character prefix of
any searchable word names exactly one partition.

**Why partitioned (2026-11-24).** The single-key `:v2` index was built by ONE ZADD of every entry in the directory
(about 25 per person, so megabytes once a directory reaches a few thousand people). That one command can exceed
the 3 s command timeout; when it did, the loaded marker was never set, so EVERY search rescanned the person table
and retried the ZADD, taking seconds per search -- and while Valkey worked through it, other commands on that shard
timed out too. A partition is a few hundred entries, written in chunks of `SearchIndex.WRITE_BATCH` (1,000), and a
partition of at most 128 entries uses Valkey's compact listpack encoding.

**Per-partition markers (owner decision 2026-11-24).** A partition's field is set ONLY after every chunk of that
partition was written. A search does one HMGET of its own partition's field: present means the partition is trusted;
missing (or unparseable, or older than `GC_TTL`) means the search is answered from a full table scan -- always
correct -- that partition is written for next time, and the same scan fills every other unmarked partition in the
background (one scan per cold index, not one per partition). So a partial or failed load can never make a person
look nonexistent. Partitions are marked even when empty, so a query nobody matches does not rescan until the daily
rebuild, which drops the field of every partition the load no longer produces (any two characters make a partition,
so restamping would keep every made-up prefix forever). A cold load is single-flight and reused for 60 s
(`reuseWindow`), so a burst of never-seen prefixes costs one table scan; a search answered from a reused load also
reads its partition key, so a person saved after the load is still found. A field counts only while younger than
`GC_TTL`, and a partition's key expiry is pushed out BEFORE its field is written, so a field can never outlive the
entries it vouches for. The same hash is the partition registry: `invalidate` and the daily reconcile enumerate it
(no SCAN). Write-through (`update`) ZADDs/ZREMs only the tokens a save changed, into a partition whether or not it
is loaded (harmless: a load re-adds everything); drift from a failed write is healed by the daily rebuild. When the
searched partition's field is older than `INDEX_SOFT_TTL` (a day), a lock-guarded background rebuild reloads every
partition and reconciles away entries the load no longer produces.

The index window is read in token order (`limit * 3` ids), so a short word common across the site can fill it;
`PersonDAO.Search.cut` says so, and the admin People page then asks for a narrower search. The abandoned `:v2` key
ages out on `GC_TTL`. Size is roughly 25 entries per person (about 3 KB in Valkey).

**Resolving the rows.** The admin People search reads `Cached.YES` (owner decision 2026-11-24: the rows are a
display, and the near cache saves a Valkey round trip per row). `PersonDAO.resolvePeople` forks one virtual thread
per id so the cache reads go out together and Lettuce pipelines them; only misses that fall through to DynamoDB are
bounded (16 at once). Measured 2026-11-24 on a local 3-shard cluster (180 ids): one GET at a time 9.0 ms, concurrent
GETs 0.9 ms, one MGET 1.0 ms -- the cluster client splits an MGET into one command per hash slot anyway, so it buys
nothing, and no single command came near the 10 ms slow-log threshold (server-side max 113 us).

## The trip lists, per organization

Every trip list is read from `TripIndex`, kept PER ORGANIZATION (owner, 2026-12-01: "this data should be stored
by org"). The `trips` table is unchanged (PK `id`); the boundary is in the cache keys every list reads:

| Key | Shape |
|---|---|
| `t1:o:{orgId}:idx:trips` | ZSET tripId, score = end date epoch millis (no end date = far future) |
| `t1:o:{orgId}:idx:person_trips` | lex ZSET `personId|tripId` |
| `t1:idx:orgtrips:orgs` | SET of every org that has index keys, plus one epoch member (the drop detector) |
| `t1:idx:orgtrips:loaded` | the ONE loaded marker for every org |

- **The only way to list trips** is `DAO.listTrips(OrgSet, TripWindow, Cached)` and
  `DAO.listTripsForPerson(OrgSet, Person.Id, Cached)`. `OrgSet` (in `action/`) has no public constructor: its
  factories check the caller first (`one(org, caller, Need)`, `ofTrip`, `ofPerson`, `reachableHere`, `all` under a
  `SystemAuthority`). A read across several orgs reads each org's key and merges by end date; each org gives at
  most the window's limit, so the answer is exact and does not grow with the site. Resolving ids drops any trip
  whose stored org is not one the set names, so a stale entry can never leak across orgs.
- **Why the orgs set is required.** Under one marker, an org with no trips has no keys and must read as empty.
  But one org's key can also go on its own (eviction, `GC_TTL`, a hand clear). A missing key is trusted as empty
  only for an org the set does not name; for one it names, the read rebuilds, as a missing marker does. Every org
  key keeps a sentinel member, so "present but empty" is never mistaken for lost, and an org whose last trip
  leaves is taken out of the set (only while its key is still there).
- **Rebuild.** A missing marker or a lost key is answered from ONE strongly consistent scan (`JsonRows.scanAll`),
  grouped by org, and written back under the refresh lock; concurrent cold readers wait for that one scan
  ("Cold loads" below). Past `INDEX_SOFT_TTL` the same scan runs in the
  background. Both are the compare-and-set above (scores compared by value: `CacheClient.getScoredRange`), with the
  epoch member telling a drop from a removal; a trip the scan finds in org B that the snapshot holds in org A is a
  move seen by the rebuild. A row with no organization is skipped and logged at ERROR: it is listed nowhere.
- **Write-through** (`TripIndex.update`) sees a move from the stored row's org (`TripDAO.saveTrip` reads it before
  it writes): out of the old org's two keys, into the new org's. A failed write is logged at WARN and healed by the
  next rebuild. `TripDAO.saveTrip` refuses a trip with no organization, and one whose roster GAINS a person who is
  not a member of the trip's org (`org_members`; the whole roster on a move), since `OrgSet.ofPerson` reads a
  person's trips from their own orgs. `TripCommands.saveTrip` (the editor and REST) therefore joins the roster to
  the new org before a move's write (owner, 2026-12-01). Every save re-adds the whole roster to the person index,
  so an entry lost since the last save (a local-mode cache clear, where nothing rebuilds) comes back.
- **Invalidation**: the `TRIP` scope clears `t1:trip:`, every `t1:o:` key, the orgs set and the marker. There is
  no per-org clear: with one marker, a partial clear would read as "loaded and empty". The index range reads stay
  off the near cache.
- **Health**: `health.xhtml` asks `trip.tripListsReady()` (the marker, or one rebuild), never a list.
- **Deploying it (and rolling back)**: the old build writes only the retired site-wide keys and the new one only
  the per-org keys, so during the blue/green overlap a save on the old task misses the index the new task already
  built (and the reverse after a rollback). Once traffic has shifted, and again after any rollback, clear the
  `TRIP` scope (admin Settings, "Clear caches"); the next read rebuilds from the table.
- **Local mode** fills by write-through only (`FakeData` seeds through `DAO.saveTrip`, orgs and memberships
  first), and never rebuilds.

## Cold loads: single-flight, startup warm-up, per-render lists (2026-12-17)

A whole-table cache with no loaded marker (after a deploy, the admin Clear caches, a `TRIP`-scope clear) is answered
from a scan. Before this, every request that found it so ran its own: `PartitionScanCache` scanned BEFORE taking its
lock, and `TripIndex` let only the lock winner write back while every loser scanned anyway. Twenty concurrent cold
reads cost twenty strongly consistent scans (measured, a 200 ms stub scan: 20 scans then, 1 now, same wall time).

- **Single-flight in the JVM** (`cache/ColdLoad`, the shape of the people search's `freshLoad`): the cold readers wait
  on one `ReentrantLock` for one load. Deliberately a JVM lock: `NoopCacheClient` grants every cache lock (see
  "Gotchas"). The cache's refresh lock still guards the write-back across servers, inside the load, as before. A reader
  that waited answers from the CACHE the load warmed, so a write-through since the load is in its answer; only when the
  cache stayed cold (its writes failed, or it is off) does it reuse the load's rows, and only a load that finished while
  it waited and that no write overlapped (`put`, `removeOne`, `update` and `invalidate` call `forget`; a `getOne`
  back-fill copies a row the table already holds and does not). A wait past `ColdLoad.WAIT` (10 s) gives up and scans on
  its own, so a hung scan never lines the requests up behind it. A load that fails is published like a finished one: the
  readers that waited on it fail with it at once, instead of each retrying the failing scan under the lock in turn.
  Local mode never gets here: `softRevalidate` is off, and nothing rebuilds.
- **Startup warm-up** (`web/CacheWarmUp`, started by `TripBootstrapListener` once the mode is resolved; production
  only): one background `Cached.YES` read per whole-table cache (config, organizations, privileges, the trip index
  through `tripListsReady`, content, templates, the media library album, mail problems), as the system, each failure
  logged and left for the first request. Valkey usually survives a deploy, but the near cache never does: these reads
  put the hashes in the heap before the first page asks, and scan a table only where Valkey is cold too. A request
  arriving mid-warm-up waits on the same load. Discover is not warmed: its rebuild needs the CDI beans, which do not
  exist yet. A Clear caches is not followed by a warm-up; its first readers share one load each.
- **The sidebar's public trip list is read once per page render** (`TripCommands.publicTripsAnywhere`, memoized in the
  request map under `trip:publicTrips`): `mainTemplate.xhtml` asked for it once for its languages, twice per
  language and once for the countdown cards. Only during RENDER_RESPONSE: a postback evaluates the sidebar while
  it decodes, before its action, and a list memoized there would hide that request's own trip save. `saveTrip`
  forgets it too.

## Media, one album at a time (2026-12-17)

The `media` table used to be ONE `PartitionScanCache` hash: every trip album page, photo thread, chat page with an
album reference and Discover listing downloaded and parsed all of it (767 rows, mostly chat photos, at the change) to
keep the few it wanted. `MediaDAO` now caches it by ALBUM, and loads each album on its own:

| Key | Shape |
|---|---|
| `t1:media:v2:album:{album}` | a `PartitionCache` hash per album: field = item id, value = `MediaItem` JSON, plus the loaded sentinel |
| `t1:media:v2:item:{id}` | a `PointCache` entry per item id (with "not found" markers), for the reads that know only an id |

- **The album of a row** (`MediaDAO.albumOf`): its slot when that is a trip's chat slot (`tripChat-{tripId}`) or
  receipt slot (`receipts-{tripId}`), exactly as written; otherwise the one LIBRARY album (`~library`): curated files
  in any slot, lodging pictures, unplaced uploads. Not one album per slot: the library's readers (the trip page's look
  and stylesheet on every render, the editors' pick lists) want every library row at once, which per-slot albums
  could only answer by reading them all. A slot read (`getMediaInSlot`) reads its chat or receipt album, or filters
  the library album (trimmed, case-insensitive, as before).
- **A cold album is loaded through the table's `by-album` index, never a scan.** Every save writes the album as the
  top-level `album` attribute beside `content`; the KEYS_ONLY index (private infra, `MediaStack`) answers an album's
  ids. An index is only eventually consistent (DynamoDB refuses a consistent index read, and so does
  `InMemoryPersistence`), so the index only NOMINATES ids, and so do the ids the album's hash holds already (read after
  the load's snapshot); the rows are then read from the table with strongly consistent batched point reads
  (`Persistence.getItems`, 100 keys per `BatchGetItem`) and kept only while their stored slot still puts them in the
  album. Taking the index's own rows would let a reload just after an upload remove the photo (not in the index yet),
  put back a hidden flag the save had just cleared, or keep a moved row in the album it left.
- **An empty album is remembered** (the partition's sentinel), so a trip with no photos costs one index query an
  hour, not one per page. An hour (`PartitionCache.emptyGcTtl`, `MISS_GC_TTL`), not the 7-day `GC_TTL`: an empty
  album is a "not found", and album names come from photo keys, which the photo-chat API takes from anyone (a key
  names its trip), so a made-up trip costs what any cached miss costs. The first upload gives the album `GC_TTL`.
- **Single-flight per album** (`PartitionCache.singleFlight`, one `ColdLoad` per partition, never shared: a waiter
  may reuse a finished load's rows, which must be its own album's), dropped again once nobody holds or waits for it,
  so caller-chosen names never pile up in the heap. Saves during a load are never overwritten by it:
  the `PartitionCache` compare-and-set merge above.
- **A move between albums** (an admin re-placing a chat photo into a library slot): `saveMedia` reads the stored row
  from the TABLE (strongly consistent) before it writes, and takes the id out of the album it leaves. A cached old
  album could be stale, and the photo would show in two albums until the next reload. A delete reads it the same way.
- **Only `getAllMedia` scans** (uncached, strongly consistent): the admin media page, and the write paths that must
  know whether ANY row holds an object key (`MediaCommands.getByKey`: uploads, stylesheet saves). Everything else is
  a narrower read: a chat photo's key names its trip (`chat/{tripId}/...`), so a photo thread reads that trip's album;
  chat references read their trips' albums plus the library (a photo moved to a library slot is still the photo); the
  album picker reads each listed trip's album; the library lookups read the library album.
- **Scripts that write media rows must write `album` too**, or no album load finds them (`reconcile-media.sh` and
  `migrate-media.sh` do). `DAO.clearMediaCache` ("Refresh from database" on the admin media page, the `MEDIA` scope)
  clears `t1:media:v2:`, and each album reloads on its next read.
- **Deploying it (and rolling back)**: the private infra's `media-album-index.sh` gives every existing row its
  `album`. Order: `cdk deploy TripMedia` (the index and the task role's Query grant on it), the script, the app
  deploy, then the script AGAIN once traffic has shifted (it ends with the `MEDIA` scope clear): the build before
  this one puts rows without the attribute, so what it saved during the blue/green overlap is in no album until then.
  The same pair after a rollback and the roll forward. The old build's hash (`t1:media:__all__`, marker
  `t1:media_loaded`) is no longer read or written and ages out on `GC_TTL`; the two builds never read each other's
  keys.

## The bulkhead

`ValkeyCacheClient` holds **two** Lettuce clients over the same URI: the foreground connection
(request-path reads, queue 5000) and a background connection (queue 500). `TripThreads` binds
`CacheLane.runBackground` around every spawn, so all background work -- revalidator reloads, near-cache
health checks, index rebuilds, chat-nudge hand-offs -- rides the small queue and **sheds early instead of
starving the request path**. `StructuredTaskScope` forks inherit the lane, so a request's fan-out stays
foreground and a background reload's fan-out stays background. Queue overflow and command errors alike
degrade to miss/false; DynamoDB absorbs it (fail-open is the contract -- a cache problem may never fail a
request).

## Outside the data namespace

Not everything in Valkey is a cache of DynamoDB: `chat:v1:`, `push:v1:`, `auth:v1:`, `pub:v1:` and the app's own
metrics (`metrics:v1:`, `docs/metrics.md`) live outside `t1:` on purpose, so `DAO.clearAllCaches()` (which clears
`t1:` only) never touches them. The metrics are the store of record for their week of numbers, written once a
minute on the background lane; a cache clear is one of the moments they exist to show.

**The chat hot buffer answers history and reaction windows too (2026-12-07).** The per-channel log
(`chat:v1:log:{channelId}`, message ids scored by millisecond, plus the one `~watermark` entry) and its body hash
hold every message at or above the log's lowest entry. Besides the poll, two reads now trust that, in `ChatDAO`:

- A history page (the chat's first load and "load older", `getMessagesBefore`; also `rawMessagesBefore`) is
  served from the buffer when one reverse scored read below `before` finds `limit` messages, or reaches the
  watermark at 0: the buffer then holds the whole channel, so a short page is the true end of history.
- The reaction-window refetch every client makes after a reaction bump (`summariesForWindow`) is served when the
  log's lowest entry is at or below the window's oldest id. Its summaries come from the same `rsum` hash a page
  uses, already folded with photo reactions; only the messages with reactions are returned ("absent = none").

Each read takes its proof and its page from ONE log read, so a write's trim cannot fall between them. A missing
body, an id not in the canonical 13-digit form (DynamoDB orders ids as text, the log by number), or a range the
buffer does not cover goes to DynamoDB exactly as before, and neither read refills the buffer. The cost: the
window refetch, which used to read DynamoDB every time, is now only as fresh as `rsum` invalidation
(`afterReactionWritten`, `rollupToParent`). An `rsum` rebuild is NOT a compare-and-set like the reloads above:
`cacheSummaries` overwrites, so a rebuild racing a second reaction on the same message can store the summary
from before it, and that is served until a miss on a page or window holding the message rebuilds the range.

## Invalidating from a script

Source `trip/scripts/lib/cache-invalidate.sh` and call `trip_invalidate_cache <scope>` after a live run.
Opt-in via `TRIP_APP_URL` + `TRIP_ADMIN_EMAIL` (password prompted, or `TRIP_ADMIN_PASSWORD`); it logs in
as an admin session, calls `POST /api/cache/invalidate` (CONFIG_ADMIN + `X-Trip-Api: 1`, audited), and
logs out. It is best-effort by design -- anything missing prints the manual "Clear caches on admin
Settings" instruction and never fails the migration. *Future work:* a non-interactive machine token
(pre-shared secret + dedicated filter) would remove the admin-credential handling from scripts; the
session login is the only auth mechanism the API has today.

## Local-mode differences

- `InMemoryCacheClient` is the datastore for write-through data; `softRevalidate` is forced off
  (`CacheSupport`) because a rebuild against empty `FakeData` loaders would wipe seeded data.
- Local mode on a REAL Valkey (`trip.cache.local.useConfigured`, the pipeline's integration test) keeps
  `softRevalidate` ON, so the scan caches rebuild against `InMemoryPersistence`, and a rebuild removes what its
  scan does not return. Every table a rebuild reconciles against a scan (each `PartitionScanCache`, and the
  trips' `TripIndex`) must therefore be registered in `InMemoryPersistence.TABLES`: privileges and config were
  not, every scan of them came back empty, and the first full read removed every seeded role (pipeline run
  f3752b04, 2026-11-13); trips were not either, and the first trip-list read unlisted every seeded trip.
  `ScanCachedDAOTest` fails for any such table missing from `TABLES`: it reads through every DAO that holds a
  `PartitionScanCache` or a `TripIndex`, and fails as well when a DAO in `org.paulsens.trip.dynamo` holds one that
  it does not read through.
- The near cache is deliberately NOT wrapped around `InMemoryCacheClient`.
- Pub/sub works in-process; the invalidation broadcast is a no-op with one JVM (and skipped via the
  per-JVM origin id anyway). `DAO.invalidate` still clears, so the endpoint behaves.

## Sessions -- which requests save them

The session lives in the JVM's heap, and Valkey holds the copy that a restart or a deploy reads back. A request
saves the whole session to Valkey when it ends, except a GET or HEAD of `/api/*`, a JSF resource or a static file:
those only read, and each save costs the size of the whole session (view state included), on every stylesheet and
every chat poll. A session created by such a request is saved all the same.

So **a GET under `/api` must never change the session.** In a running JVM the change would look fine, and the next
deploy would lose it, unless a page view or a write happened to save the session in between. Make it a POST, as
every endpoint that signs someone in already is. The same holds for a servlet that serves a file-like path
(`*.js`, `*.png`, ...). Pages are always saved, `/p/*` included.

## Sessions -- serialization and `serialVersionUID`

Sessions live in Valkey through Redisson, and Redisson writes them with Kryo's `JavaSerializer` -- plain
Java serialization of everything in `sessionScope` **and** `viewScope` (`STATE_SAVING_METHOD=server` folds
the view into the session). Without an explicit `serialVersionUID` the JVM derives one from the class
shape, so a class that gains a field makes every session written before the deploy unreadable: that is the
2026-08-14 outage (`Trip` gained `badgeImages`, every returning visitor got a 500 until
`SessionRecoveryFilter` learned to turn the unreadable blob into a clean re-login).

Two tests hold the line, and every session-borne change has to satisfy both:

- **The pin.** Every `Serializable` class under `org.paulsens.trip.model` (recursively, nested types
  included) and every view-held row type outside it (`RegRow`, `ChatSummary`, `PrivacyView`, the payment
  `Quote`/`Completion`, ...) declares `private static final long serialVersionUID = 1L;`.
  `ModelSerializationTest.everySerializableClassPinsItsSerialVersionUID` sweeps `model`, `action` and
  `chat` and fails with the exact line to add.
- **The golden streams.** `SerializationCompatibilityTest` keeps one JDK-serialized instance per
  session-borne type in `trip/src/test/resources/serialized/<SimpleName>.ser` and reads every one back on
  each build, checking identity fields against what the factory wrote. A stream that deserializes but reads
  garbage fails just like one that throws.

When `SerializationCompatibilityTest` fails after you changed a class, apply THE RULE:

- If the change is **compatible** -- a new field with a safe default, a removed field -- keep the
  `serialVersionUID` and regenerate that class's fixture.
- If objects written before the change would be **unsafe to read** -- a field that must never be null, a
  changed meaning -- bump the class's `serialVersionUID` AND regenerate. The bump is a deliberate one-time
  re-login for every session holding that class, handled by `SessionRecoveryFilter`. Say so in the commit.

Regenerate (then commit the `.ser` files with the change):

```sh
cd trip/trip && mvn -q test -Dtest=SerializationCompatibilityTest -Dserialization.regenerate=true
```

The pinning itself (2026-09-02) shifted every computed UID once, so the deploy that shipped it was a
one-time re-login for everyone. Verify any deploy touching these classes with a **pre-deploy cookie** -- a
cookie-less curl or an incognito window is blind to exactly this failure.

## Gotchas (each has caused a real bug)

- A DAO on `PartitionScanCache` must delete rows via `removeOne`, never `invalidate()` -- in local mode
  the cache IS the datastore and a full invalidation deletes every other row too.
- `NoopCacheClient.tryAcquireLock` grants every lock -- never use a cache lock for exclusion without
  probing the cache mode. The cold-load single-flight is a JVM lock for this reason (`cache/ColdLoad`).
- Settings tuning (`cache.near.*`) must never be read on the cache read path -- ConfigDAO sits ON these
  caches (the `NearCacheClient` volatile-fields + push-resync machinery exists for this cycle).
- ElastiCache Serverless needs BOTH 6379 and 6380 open (2026-07-26 outage) and has no PSUBSCRIBE --
  channel names are static.
- `DAO.clearAllCaches()` clears `t1:` only -- never chat (`chat:`), auth (`auth:v1:`), or sessions.
- Read-after-write can be stale in production; pass along the object you just saved.
