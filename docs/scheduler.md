# The scheduler (`org.paulsens.trip.schedule`)

One generic way to do something at a time: a table of jobs, a registry of handlers, and a ticker. It knows
nothing about mail. Read this before adding anything that runs on a timer, and before touching
`schedule/`, `dynamo/JobDAO` or a `JobHandler`.

Since 2026-12-15 (phase 1 of the email management plan). Its tenants: the daily chat digest
(`chat/ChatDigestRun`) and the trip messages' daily run, which each used to carry a copy of the same timer loop;
since phase 2 that daily run is a quarter-hour sweep (`reminder/ReminderSweep`), and each trip message that
waits after something a person did is a job of its own (`reminder/TriggeredSend`). Since phase 3 the bank
verification email is two jobs per payment (`action/BankVerifyMail`, `docs/payments.md`).

## Why it exists, and what it must stay

- **Generic.** `schedule/` imports nothing from `mail`, `reminder`, `chat` or `action`
  (`ArchitectureTest.theSchedulerKnowsNothingAboutWhatItRuns`). A job is a type key plus a payload of ids; the
  feature's logic lives in its handler, in the feature's own package. Handlers depend on the scheduler, never
  the other way round.
- **No second copy of the schedule.** The table is the schedule. EventBridge Scheduler was rejected for that
  reason (two copies of the state to keep in sync), and DynamoDB TTL is never a trigger (a TTL delete can be
  days late); `expires` only cleans up finished rows.

## The pieces

| Piece | What it is |
|-------|------------|
| `Job` | One row: what (`type`, `payload`), when (`runAt`, `notAfter`, `dueAt`), and where it stands |
| `JobHandler` | The code behind one `type`: `run(Job)` answers done / retry / again-at / failed |
| `RecurringJobHandler` | A handler that comes round again: it also answers `nextRun(after)` and `startWithin()` |
| `JobHandlers` | The registry, filled by hand at startup (`chat/ChatLifecycleListener`) |
| `Scheduler` | Puts work on the schedule: `schedule`, `ensureRecurring`, `cancel`, `listFor(owner)` |
| `JobTicker` | Takes work off it: once a minute, claim what is due, run it, record the outcome |
| `DailyTime` | "Every day at this hour in this zone", for any once-a-day handler |
| `dynamo/JobDAO` | The `scheduled_jobs` table; uncached |

## The table: `scheduled_jobs` (PK `jobId`)

The job is stored as JSON in `content`, with the attributes the indexes and the TTL read beside it:

| Attribute | Type | Meaning |
|-----------|------|---------|
| `jobId` | S | The caller's own DETERMINISTIC key. Scheduling the same id twice schedules once |
| `version` | N | Bumped by every write; every write is conditional on it |
| `owner` | S | `trip:<id>`, `org:<id>` or `site` |
| `runAt` | S | When this occurrence was meant to run. Fixed-width UTC, so it sorts as a string |
| `due` | S | The constant `1`, present ONLY while the job is PENDING or RUNNING |
| `dueAt` | S | When the ticker should next look at the job; same format as `runAt` |
| `expires` | N | Epoch seconds, on finished rows only: the TTL attribute (30 days after the end) |

Two indexes, both projecting ALL (rows are small and the ticker wants the whole job):

- **`due`** (PK `due`, SK `dueAt`), sparse. "What is due now" is one Query on it, never a Scan.
- **`by-owner`** (PK `owner`, SK `runAt`): one trip's or one organization's jobs, for "upcoming" lists.

The three times are kept apart on purpose:

- `runAt` does NOT move when a run is retried. A handler derives "which day is this run for" from it, so a
  retry that crosses midnight is still the same day's run. (The digest's run id hangs every one of its cache
  keys off that day: a retry under tomorrow's id would mail everyone twice.)
- `notAfter` is the latest a run may START.
- `dueAt` is `runAt` at first, the retry time after a failed attempt, and the END OF THE LEASE while a job is
  RUNNING. That last one is why the index is keyed on `dueAt` and not `runAt`: the same query that finds due
  jobs also finds a job whose runner died, with no second read.

## How a job runs

1. Each minute, on the minute, `JobTicker.tick` queries `due` for `dueAt` at or before now.
2. A job whose type has no handler in this task is **left alone**. That is ordinary during a rolling deploy.
3. Past `notAfter` a job is never started: it becomes SKIPPED if it never ran, FAILED if it ran and never
   finished, each with the reason in `lastError`. **A job is never run late and never dropped silently.**
4. Otherwise the ticker **claims** it: a put conditional on `version` that sets RUNNING and moves `dueAt` to
   now plus the lease (15 minutes). Two tasks cannot both win. This is what gives "one runner per attempt"
   across the blue and green tasks of a deploy; the Valkey lock is not involved.
5. The handler runs on its own virtual thread with `RequestContext.system()` bound. At most 4 jobs run at
   once per task; a due job with no slot waits a minute. A long job never holds up the next tick.
6. The outcome is recorded, again conditional on `version`:
   - **done**: DONE (or, for a recurring job, re-armed).
   - **retry**, or the handler threw: back to PENDING in 5 minutes plus up to 2 minutes of jitter, the same
     occurrence. When the next retry would land past `notAfter` the job is given up as FAILED.
   - **again-at**: a new occurrence at that time, with the same start window.
   - **failed**: FAILED, not retried.

A **recurring** job is one row for good, id `recurring:<type>`. When an occurrence ends, however it ends, the
ticker asks the handler for `nextRun(now)` and re-arms the row, keeping the reason the last one did not
finish. The ticker makes sure each recurring handler has its row on EVERY tick (one small read each; never
at startup, which reads no table and so cannot fail). A waiting row is moved then only to an EARLIER time:
the hour or zone setting changed and the handler's next time now comes before the one the row waits for, so
an hour moved earlier takes effect within a minute. A row is never moved LATER, because that can drop a day:
with the hour at 9, setting it to 8 at 8:30 names tomorrow's 8:00, and moving the row there would skip
today's run. It stays; today runs at 9:00 and the new hour starts with the next occurrence. A row that is
due, running or mid-retry is never moved.

## What a handler must do

Delivery is **at least once**. A runner can die after doing the work and before recording it; a run that
outlives its lease can be started again by another task; during a deploy a task of the previous release may
do the same work its own way. So:

- **Be safe to run twice.** "Once" is the handler's own guarantee, never the scheduler's. The trip-message
  run has the `ReminderSend` claim ledger in DynamoDB; the digest has its Valkey lock, progress hash and
  completion flag, and refuses to send without a working cache.
- **Re-check your conditions when you run** (still approved, still unpaid, still wanted). Never trust what
  was true when the job was scheduled.
- **Derive the occurrence from `job.getRunAt()`**, never from the clock at the time of the attempt.
- **Keep the payload to ids and scalars**, and take the organization from the entity you load, never from a
  session: there is none.
- **Never rename a `type`.** It is stored in every row.
- A cache lock a handler takes should have a TTL shorter than the 15-minute lease, or a run taken over from a
  dead runner is turned away by the dead runner's own lock.

## Adding a job

```java
// At startup, in ChatLifecycleListener:
new JobHandlers().register(ChatDigestRun.create()).register(ReminderSweep.create()).register(new MyHandler());

// Where the work is decided. The id is built from what the job is ABOUT, so doing this twice schedules once.
new Scheduler().schedule(Job.builder()
        .jobId("registration.close:" + tripId)
        .type(MyHandler.TYPE)
        .payload(Map.of("tripId", tripId))
        .runAt(closesAt)
        .notAfter(closesAt.plus(Duration.ofHours(6)))
        .orgId(trip.getOrgId())
        .owner("trip:" + tripId)
        .build());
```

A release that RETIRES a handler type must cancel that type's waiting rows first: a row with no handler is
left alone forever, and stays in every tick's query.

## What changed for the two daily runs (2026-12-15)

The timer, the retry and the give-up moved into the scheduler; everything that decides what is sent, and that
it is sent once, stayed where it was. Four differences are visible, all deliberate:

- **A restart shortly after the hour.** A task that starts at 9:10 now runs the 9:00 run (it is still inside
  its two hours). Before, each task's timer waited for tomorrow and the day depended on the reminders'
  one-day catch-up; the digest for that day was simply not sent.
- **One task runs an attempt**, where before every task woke at the hour and all but one stood down at the
  cache lock. The locks are still taken: they are what protects a deploy in which the previous release's task
  is running its own timer.
- **A send hour moved earlier** takes effect within a minute. Before, the timer was already armed for the old
  time, so the change waited for the next run or a restart. An hour moved LATER behaves as it always did: the
  run already waiting happens, then the new hour applies (which can mean a second run the same day; it sends
  nothing twice, the ledger and the digest's completion flag see to that).
- **Thread names.** `chat-digest` and `trip-reminders` are gone; the timer thread is `trip-jobs` and each run
  is on a `trip-job-<n>` thread. They are plain virtual threads on the FOREGROUND cache lane, as before (not
  `TripThreads`, whose background lane sheds early: the digest depends on the cache to send once).

## Deploying

- **The table must exist before the app that uses it.** `scheduled_jobs`, its two indexes and the task role's
  grant are in the CDK (`TripApp`); `cdk deploy` is owner-run and comes FIRST. Without them the app starts and
  serves normally, but nothing scheduled runs (no digest, no trip messages), and the ticker says so in one
  ERROR line every minute ("The scheduled_jobs table is missing, lacks an index, or is not granted to this
  task") until the deploy lands. It then recovers by itself; no restart is needed.
- PITR, deletion protection and the TTL on `expires` are declared in the CDK, so there is no step to remember
  afterwards. The steps and the checks are in `../medjugorje/setup-instructions.txt`, "Scheduler".
- Cost: one small on-demand table, about 43,000 small queries a month and two one-row reads a minute. Cents.

## Tests

`JobTickerTest` (due, not early, never late, retry on the same occurrence, give up, a dead runner's lease,
eight tickers and one run, the recurring round, a missing table), `SchedulerTest`, `JobTest`,
`JobHandlersTest`, `JobDAOTest` (the versioned put that is the claim, the sparse index, fixed-width times), and
the two handlers' own `ReminderSweepTest` and `ChatDigestRunTest`, which are the old scheduler tests ported
test for test. `schedule/TestTicker` is the shared fixture: a ticker a test drives by hand, with `isolated()`
to run a real handler under a type of the test's own.

No unit test proves the production wiring (the real table, its indexes, the task role's grant). After the
first deploy, read the `Job ticker started` and `Recurring job ... created` log lines, and the two
`recurring:*` rows in the table. After that each run leaves one INFO line, `Recurring job ... DONE for ...;
next run ...`: the sign from the log that the scheduler is alive.
