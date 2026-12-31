---
paths:
  - "trip/src/test/**"
  - "pom.xml"
  - "trip/pom.xml"
  - "jsft/pom.xml"
---

# Testing notes

`CLAUDE.md` carries the two that apply everywhere (TestNG only, and the whole suite runs in local mode). The rest:

- **Seeded fixtures carry fixed, canonical UUIDs** -- `FakeData` exposes one constant per seed
  (`FAKE_TRIP_ID`, `PUB_EN_1_TRIP_ID`, `ADMIN_PERSON_ID`, …); reference those, never a literal id. Trips,
  people and events are UUIDs in production, and a privilege scoped to anything else parses back as GLOBAL,
  so `Privilege.requireStorableScope` refuses it: the readable ids the seeds once used ("faketrip") made
  every trip-role write on a demo trip throw. The browser tests keep a mirrored copy in
  `../medjugorje/webtest/.../pw/SeededIds.java`, guarded against drift by `SeededFixturesPwIT`.
- Valkey integration tests auto-skip unless `TRIP_VALKEY_URI` is set (see the Testing section of
  `../medjugorje/setup-instructions.txt`). Pointing tests at a *configured* cache in local mode additionally
  requires `trip.cache.local.useConfigured`, a system property with NO env fallback on purpose: inferring it from
  `TRIP_VALKEY_URI` would point `mvn test` at a live cache for anyone who sourced a production shell environment.
- Seeded demo dates are fixed: the demo stay is `FakeData.fakeStayStart()`/`fakeStayEnd()` (day 48 15:00 to day
  60 10:00), and the lodging event, option and flights derive from it. A `TripEvent` with a null end lands three
  hours after its start, so an arrival flight must take off ~2h+ before check-in to arrive with the group.
- **A test that fails only on CI is usually TestNG CLASS ORDER**: surefire's `runOrder=filesystem` is readdir
  order (APFS vs Linux). Reproduce with `mvn -B test -pl trip -Dsurefire.runOrder=reversealphabetical
  -Djacoco.skip=true`. The suite shares ONE `DAO` and cache. Since 2026-12-26 the fake HAS a people table: a
  person some test saved stays in it for the life of the shared `DAO`, reloads after `clearAllCaches()`, and turns
  up in the people scan (so in search) of every later class. Tables the fake still lacks (registrations, trip
  events, person data, transactions) live only in the cache, so a class that needs the seeds still re-seeds in
  `@BeforeClass`: `FakeData.reseed()` for fresh lists, `FakeData.addFakeData()` to keep the ids it has. Never
  spell the pair `initFakeData(); addFakeData();` in a test: `reseed()` holds the seed lock (`DAO.class`) across
  both, so it waits for a seed another thread is running (the audit writer can be the JVM's first `DAO` caller)
  instead of seeding beside it, where the second conditional write is refused (`FakeDataReseedTest`).
  `-Dtest='A,B'` re-alphabetizes, so it cannot force an order; drive the victim after `clearAllCaches()` in a
  scratch test.
- A test that flips `LocalMode`'s `resolved` off (`MailSendSesPathTest`) MUST call `DAO.getInstance()` BEFORE the
  flip: the singleton picks its `Persistence` once, so the first touch afterwards (the audit sink's writer) builds
  the REAL DynamoDB persistence for the rest of the JVM -- order-dependent, so it bites when the class runs alone.
  Assert the persistence type before and after. `MailProblems.getInstance()` is latched beside it for the same
  reason: built after the flip it holds the live suppression client (`SesSuppression$Live`) for every later class.
  Do not "fix" it with `trip.audit.dynamo=false`: the audit sink
  being on is how the audit page is tested.
- Coverage figures depend on `lombok.config`'s `addLombokGeneratedAnnotation` (without it every `@Data`/`@Builder`
  method counts as uncovered). Per-class gate exemptions live in `trip/pom.xml`'s `coverage-gate` execution, each
  with its reason.
- Policy tests in `org.paulsens.trip` scan the sources and docs instead of running code: `ArchitectureTest` (threading
  and `trimToNull` invariants), `NoEmDashLiteralTest`, `DocsLineLengthTest` (docs, `CLAUDE.md`, `.claude/rules`),
  `SourceTextHygieneTest` (no review-report ids, no raw invisible spaces), `LoopbackPortsPolicyTest` (a test
  picks its ports on loopback, below), `ShippedLicensesTest` (the WAR's license rule, `dependencies.md`) and
  `DuplicationTest` (CPD at 100 tokens against the ratchet `src/test/resources/policy/cpd-baseline.txt`: a new
  copy is extracted, or listed there under a `#` reason; a listed copy that is gone is deleted from it).
- New tests go in `trip/src/test/java/`; useful harnesses: `dynamo/DynamoLocal` (real DynamoDB engine),
  `cache/LocalRedisCluster`, `cache/LoopbackRedis` (a mock Valkey; never jedis-mock's own
  `RedisServer.newRedisServer()`), `api/ResourceTestSupport`. Every port a test picks is picked on loopback,
  `new ServerSocket(0, 1, InetAddress.getLoopbackAddress())`, and dialed at `127.0.0.1`: a wildcard pick can
  hand back a port another process holds on 127.0.0.1 (macOS shares it), and the test then talks to that
  process. `LoopbackPortsPolicyTest` refuses the wildcard forms.
- Shared fixtures, public so any package can use them; reach for these before writing a private helper:
  `util/TestPeople` (saved people; refuses an `admin*`/`user*` tag, a local-mode sign-in persona's address),
  `util/TestWaits` (`awaitTrue`, `captureStdout`), `util/CountingLoaders` (a cache loader that counts its calls),
  `util/LogCapture` (what one class logged, for asserting a log line),
  `action/TestCallers` (site admin, plain person, scoped grant),
  `action/TenancyFixtures` (organizations, members, org-owned trips; `orgSetting` sets or clears one
  organization's override of a setting; `onSite` runs a body as a request to a site, with a `Locale` for a reader's
  language, `runOnSite` when the body returns nothing, and `siteOf` is an organization's own site: never write
  `ScopedValue.where(RequestContext.SCOPE, RequestContext.of(null, null, site))` in a test),
  `action/LodgingFixtures` (hotels, offers, `savedGuest`; ONE JVM-wide counter, because hotel discovery refuses
  a duplicate detail), `action/TestMail` (accepting mail mock), `action/ChatTrips` (a saved chat trip),
  `web/CapturedResponse` (servlet status and body), `web/FakeSessions` (map-backed `HttpSession`).
