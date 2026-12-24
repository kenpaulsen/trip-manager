---
paths:
  - "trip/src/main/java/org/paulsens/trip/dynamo/**"
  - "trip/src/main/java/org/paulsens/trip/cache/**"
  - "trip/src/test/java/org/paulsens/trip/dynamo/**"
  - "trip/src/test/java/org/paulsens/trip/cache/**"
---

# Persistence (`org.paulsens.trip.dynamo`) and caching (`org.paulsens.trip.cache`)

- `Persistence` interface -- abstracts the store. `DynamoPersistence` is the real one (sync `DynamoDbClient` over the
  Apache HTTP client, pool 200); `InMemoryPersistence` is a real in-memory table store used in local mode and tests
  (`FakeData` seeds it).
- `LocalMode` is the single authority on local vs production: the rule itself is in `CLAUDE.md`, "Rules that apply
  everywhere". Never reintroduce environment sniffing for it in any form ("no FacesContext", an env var): the first
  thread to reach `DAO.getInstance()` decides the datastore for the whole JVM, and since every test runs local, a
  bug that makes local EASIER to enter turns every suite greener. Same family: any ThreadLocal read whose absence
  is treated as information; fix one, grep for the others.
- Every table a cache rebuild reconciles against a scan (each `PartitionScanCache`, and the trips' `TripIndex`)
  must be registered in `InMemoryPersistence.TABLES`: in local mode on a real Valkey those caches rebuild against
  the fake, and a missing table wipes its seeded rows (`ScanCachedDAOTest` fails on a gap). For tables the fake
  does NOT back (registrations, todo_items, person_data...) the CACHE is the local store: a delete sweep must
  enumerate through the cached read path AS WELL AS the raw query/scan, or it deletes nothing locally.
  `trip_events` carry no tripId: delete them via `Trip.getTripEventIds()` BEFORE the trip row.
- Every `DAO` read takes a mandatory `Cached` flag. Anything SAVED wholesale (edit pages, read-modify-write) is
  seeded `Cached.NO` through the ForEdit variants (`getTripForEdit`, `getPersonForEdit`, `getSubjectForEdit`);
  display getters stay YES (`ForEditReadsTest`). Near-cache settings are never read on the cache read path
  (ConfigDAO sits on it): sysprops `trip.cache.near.*` pin them, and a TTL of 0 disables the near cache.
- `DAO` -- singleton composing the domain DAOs: Person, Family, Trip, TripEvent, Registration, Transaction, Credentials,
  Todo, PersonDataValue, Privileges, Binding, Config, Media, Template, Content, Audit, Chat. Payments add:
  Organization/OrgMember (org_members is the membership source of truth, Person.orgIds the derived edge),
  PaymentProcessorConfig (org-partitioned; secrets live in Secrets Manager via `security/ProcessorSecrets`, never in
  rows), and Payment (UNCACHED state machine CREATED/CAPTURED/RECORDED with conditional-put transitions) -- read
  `docs/payments.md` before touching any of them. Lodging adds `LodgingDAO` (`lodging_accommodations` whole-table
  `PartitionScanCache`; `lodging_offers` and `lodging_reservations` per-trip `PartitionCache`s, the latter with a sparse
  `by-accommodation` GSI (PK `accommodationId`, SK `stayEnd`) behind the uncached cross-trip read `getReservationsAt`;
  `lodging_blocks` per-hotel `PartitionCache` for the nights a hotel has taken its own rooms back, kept off the
  accommodation row so a block never races a room edit; `lodging_rate_plans` a second per-hotel `PartitionCache` in the
  same shape for the hotel's reusable `RatePlan`s, which linked offers COPY from (write-through, never a read-time
  join); versioned conditional puts) -- `docs/lodging.md`. The `family` row is the source of truth for household
  membership (optimistic-version conditional puts); managers' `Person.managedUsers` lists are DERIVED from it -- see
  `docs/family-accounts.md` before touching anything family-related. Trip budgets add `BudgetDAO` (`trip_budgets`, PK
  `tripId`: ONE `TripBudget` row per trip with its lines inline, one `PointCache`, one versioned conditional put per
  save) -- `docs/budget.md`. Trip expense reports add `ExpenseReportDAO` (`trip_expense_reports`, the same shape: ONE
  shared `TripExpenseReport` per trip, currencies, expenses and receipt ids inline) -- `docs/expense-report.md`. Trip
  documents ("waivers") add `WaiverDAO`: `org_waivers` (PK orgId, SK id; every published version inline, versioned puts)
  and `waiver_acceptances` (PK tripId, SK personId#waiverId#version; WRITE-ONCE, never deleted, a per-trip
  `PartitionCache` written through only after the conditional put succeeded, consistent loader) --
  `docs/waivers.md`. Trip reminders add `ReminderDAO` (`trip_reminders`, PK tripId, SK sk: the one versioned `PLAN` row
  and one `SEND#reminderId#date#personId` row per send, CLAIMED write-once (the claim that sends a reminder at most
  once), then rewritten only with its outcome and by account deletion's scrub of a name and address; uncached
  (the cache holds one answer for the sweep, "this trip has nothing to send", never a plan: `getPlanToSend`),
  deleted with the trip; an ORGANIZATION's partition `org:<orgId>` holds its suggested list, its one `OUTREACH`
  email, that email's `SEND#` rows and `STOP#<personId>` rows, never read as a trip) -- `docs/reminders.md`.
  Inbound mail forwarding adds `MailRouteDAO` (`mail_routes`, PK `address`; UNCACHED; route rows are PLAIN attributes
  `orgId`/`target`/`updated`, not `content` JSON, because the private infra's Lambdas read them; the put is
  `attribute_not_exists OR orgId = :me`, one owner per address, a lost condition answering false; the `#status` row is
  the sync Lambda's alone and is only read here) -- written only by
  `mail/MailRoutes`. The generic scheduler adds `JobDAO` (`scheduled_jobs`, PK `jobId`; UNCACHED; every write a
  versioned conditional put, which IS the ticker's claim, answering empty rather than throwing on a lost check;
  a sparse `due` index (PK `due`, SK `dueAt`, the attribute present only on a PENDING or RUNNING job) and a
  `by-owner` index (PK `owner`, SK `runAt`); index sort keys are fixed-width UTC strings, never
  `Instant.toString`) -- `docs/scheduler.md`. Airports add `AirportDAO` (`airports`, PK `code`; the whole small,
  GLOBAL table in one `PartitionScanCache` hash like organizations; rows are only ever created, a put conditional
  on a new code) -- `docs/airports.md`. Delivery problems add `MailProblemDAO` (`mail_problems`, PK `address`; the
  same one-hash shape, read on every send, a later report replacing an earlier one) -- `docs/mail-problems.md`.
- Row plumbing is shared, never re-spelled in a DAO: `JsonRows` is the one JSON row codec (`parse`, `parseAll`,
  `scanAll` for a consistent table scan, `get`/`tryGet` point reads); `Persistence.getItems` is the batched point
  read (100 keys per `BatchGetItem`, unprocessed keys retried, a partial answer never returned).
- `MediaDAO` is NOT a scan cache since 2026-12-17: one `PartitionCache` per album (`singleFlight`), loaded through the
  KEYS_ONLY `by-album` index and then consistent point reads, plus a `PointCache` per id; only `getAllMedia` scans.
  `docs/caching.md`, "Media, one album at a time".
- `Persistence.queryPartition(table, pkName, pk)` is the one whole-partition query; it follows pagination.
- `VersionedWrites.conditionalPut` is the one optimistic-version put, and `requireFits` its row-size guard, which
  counts UTF-8 BYTES (DynamoDB's 400 KB limit is bytes, not chars).
- **Caching** (`org.paulsens.trip.cache`) -- full architecture doc: `docs/caching.md` (read it before
  touching any cache or DAO read path). All caching goes through the `CacheClient` abstraction --
  `ValkeyCacheClient` (production, shared across instances; TWO connections: foreground queue 5000,
  background queue 500 routed by `CacheLane` -- background work sheds early and can never starve the
  request path), `InMemoryCacheClient` (local), `NoopCacheClient` (off), with `NearCacheClient` (in-JVM
  heap for `Cached.YES` reads) decorating the production client. Each DAO uses a typed cache on top
  (`PointCache`, `PartitionCache`, `PartitionScanCache`, `AdjacencyCache`, plus `SearchIndex`/`TripIndex`).
  `TripIndex` is PER ORGANIZATION (`t1:o:{orgId}:idx:*`, one marker, an orgs set): a trip list is read only through
  `DAO.listTrips`/`listTripsForPerson` over an `OrgSet`, never a site-wide list filtered by `getOrgId()`
  (`ArchitectureTest`); `TripDAO.saveTrip` refuses a blank org and a roster that gains a non-member.
  Freshness: every cached value carries its loaded-at stamp (`PointCache` envelope `"<epoch>|<json>"`,
  in-hash `__loaded_at__`, index markers) -- staleness is decided INLINE, and only a stale hit schedules a
  background refresh through the shared `Revalidator` (dedup → `RefreshPermits` → lock → reload; gates
  before spawn, always -- the 2026-08-18 incident was a per-hit probe ahead of the gates). A "not found" is
  cached as an `AbsentMarker`, written only with `putValueIfAbsent` so it can never overwrite a racing
  save's write-through (`docs/caching.md`, "Not found is cached too"). Out-of-band
  writes are made visible by `DAO.invalidate(CacheScope)` (clears + broadcasts on `sys:v1:cache_inval`;
  REST: `POST /api/cache/invalidate`; scripts: `scripts/lib/cache-invalidate.sh`). `AuditDAO` and
  `CredentialsDAO` are deliberately uncached. `DAO.clearAllCaches()` clears the data namespace only --
  never a Valkey FLUSH, never sessions. NB: `NoopCacheClient.tryAcquireLock` grants EVERY lock and remembers
  nothing: before using a cache lock for exclusion (not just stampede damping), write a token and read it back,
  and refuse when it does not round-trip (`ChatDigestRun`), or mail duplicates across servers.
