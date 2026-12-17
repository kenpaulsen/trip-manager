---
paths:
  - "trip/src/main/java/**"
---

# Threading model

Blocking-first on virtual threads (the model `../medjugorje/.claude/rules/docker.md` points at). Requests run one
virtual thread each (Tomcat's `StandardVirtualThreadExecutor`, thread prefix `peace-`; the webtest `EmbeddedApp` wires
the same executor), and every DAO, cache and AWS call **blocks its calling thread** -- sync AWS clients, no reactive
layer. The ONLY `CompletableFuture` in the main tree is Lettuce's, consumed inside `ValkeyCacheClient`'s single
interruptible await point; `ArchitectureTest` greps these invariants into the build (no CF import elsewhere, no future
`join()`, no cached platform pools). There is deliberately no `maxThreads`-style cap: admission control lives where load
lands -- the DynamoDB connection pool (200), the two Lettuce request queues (5000 foreground / 500 background via
`CacheLane`), `RefreshPermits`, and per-feature gates (e.g. `DecodeBudget` for image work).

- Fan-out uses `StructuredTaskScope` (a preview API -- `--enable-preview` is set in the compiler args, the
  surefire argLine, the container's `CATALINA_OPTS` AND `ci/buildspec-integtest.yml`): trip-event resolve,
  mail-merge sends, trip-reminder sends (`ReminderSender`, the mail merge's bound), password migration
  (semaphore-bounded), the people search's row resolve (`PersonDAO.resolvePeople`: forks per id so Lettuce
  pipelines the cache reads, DynamoDB misses bounded at 16). Forks inherit ScopedValues. A fan-out that hits a
  pooled client (SES, the SDK's connection pool) needs a Semaphore (`MailCommands.MERGE_PARALLELISM`): unbounded
  forks fail as nulls = silently skipped recipients.
- Fire-and-forget background work spawns via `TripThreads.start`/`startAs` (named virtual threads, bound to
  the background cache lane). Plain spawns do NOT inherit ScopedValues -- work that outlives its request
  re-binds identity via `startAs` (`RequestContext`/`AuditActor`); the job ticker binds
  `RequestContext.system()` for every job. Mail nobody waits on goes through `MailCommands.sendLater` /
  `sendManagedTemplateForOrgLater` (registration, new-account and store mails, 2026-12-17): everything is
  composed and the actor resolved on the caller, and only the SES send runs on the `startAs` thread. The sign-in
  code stays a blocking send (its page reports a failure); a send in flight when the task stops is lost unrecorded.
- Never run caller code on a Lettuce/Netty event loop (pub/sub listeners hand off to a fresh virtual thread)
  and never block a request on delivery backends: the audit sinks queue to dedicated daemon writer threads.
- The few remaining platform threads are ones we cannot make virtual: Lettuce's Netty event loops, the AWS
  SDK's Apache client internals, the shutdown hook, and the two image threads. Native (JNI) or long CPU-bound work
  never runs on a request virtual thread: JNI pins its carrier, the scheduler does not compensate, and a 1-vCPU
  container may have ONE carrier, so one ONNX inference (the server-side background remover, moved into the browser
  2026-11-29) froze every request. Image decode and encode (libheif's HEIC under JNI, the JPEG and PNG codecs) run on
  `media/ImageWork`'s fixed pool of two daemon platform threads (`trip-image-N`), reached only through
  `DecodeBudget.run`: the request waits for the budget on its own thread, then for the result (`Future.get`, bounded,
  never a CF); work submitted from an image thread runs inline. With one carrier, ten photos at once used to stall a
  5 ms poll for 1.6 s; on the image threads, 3 ms. The audit-sink
  writers and the job ticker's threads (`schedule/JobTicker`: the `trip-jobs` timer and a `trip-job-<n>` thread per
  running job, plain virtual threads on the FOREGROUND lane on purpose, `docs/scheduler.md`) are virtual, as is
  the metrics publisher (`TripMetrics`, our own minute-aligned scheduler on `TripThreads.factory()`, so its
  once-a-minute Valkey writes ride the BACKGROUND lane; Micrometer's own `start()` is never called;
  `docs/metrics.md`). The AWS SDK's `PoolMetricPublisher` runs inside every DynamoDB call on the CALLER's thread:
  it never reads a setting, touches the cache or throws.
- `AuditActor.current()` reads the `RequestContext` ScopedValue, bound per request by `SessionRecoveryFilter`
  and inherited by `StructuredTaskScope` forks. A plain `TripThreads.start` spawn does NOT inherit it -- use
  `startAs(actor, ...)` for work that outlives its request (`CompletableFuture` is banned by `ArchitectureTest`).
- A `java.net.http.HttpClient` is built ONCE and shared, with
  `.executor(Executors.newVirtualThreadPerTaskExecutor())`: the default executor is a platform cached pool, and
  each client owns a SelectorManager platform thread (a per-call client leaked one per click).
