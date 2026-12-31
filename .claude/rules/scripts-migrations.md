---
paths:
  - "scripts/**"
  - "docs/migrations/**"
  - "trip/src/main/java/org/paulsens/trip/migrate/**"
---

# Scripts & data migrations

The conference import from an older deployment (people, past conferences, registrations, ledger, roles) is the
`org.paulsens.trip.migrate` CLI, run by the private repo's `scripts/conf-import/` -- plan (reads only), rehearse
(in memory), apply, verify, rollback; `docs/migrations/conference-import.md` holds the owner's rules and the checks.

The ledger trip-binding migration is `migrate/LedgerBindingCli` (run by the private repo's `scripts/ledger-bind.sh`):
snapshot, plan, rehearse, apply, verify, rollback; all but apply and rollback run offline on a dump (`--dump`). It
binds every trip-less live ledger row to its trip and writes bindings ONLY, never a transaction row;
`docs/migrations/ledger-trip-binding.md` holds the planning rules and the seven verify checks. Its trip totals are
`action/TripLedgerTotals`, the same rule `TransactionsCommands.getTripLedgerTotals` gives the page.

`scripts/`: `backfill-people-email.sh` (email-index GSI backfill), `migrate-group-tx-membership.sh`
(also `--repair`, for group rows whose stamped membership went stale), `sweep-orphan-tx-bindings.sh`
(deletes bindings left behind by deleted transactions; dry-run by default),
`rotate-password-pepper.sh` (pepper rotation and plaintext-password migration). One-time migration docs are in
`docs/migrations/`. `migrate/NoteElFlattenCli` (run by the private repo's `scripts/flatten-note-el.sh`) replaced
the room EL stored in trip events' private notes with text (`docs/migrations/note-el-flatten.md`); notes are never
evaluated now. `migrate/HtmlCleanCli` (run by the private repo's `scripts/html-clean.sh`) evaluates what
cleaning the stored page HTML would change, one verdict per trip and per page, and migrates the rows under the
owner's per-unit approval rule (`HtmlCleanMigration`: fingerprints, `approve`, `rehearse`, `apply` that stops at the
first unit not cleared, `verify`, `rollback`; rows are read and conditionally rewritten as text through
`dynamo/RawRows`; `docs/migrations/html-clean.md`). `migrate/OrgEditorPrivCli` (run by the private repo's
`scripts/migrate-org-editor-privs.sh`) moves the retired org-scoped `contentAdmin`/`mediaAdmin` holders to `editor` /
`webdev` from an owner-edited CSV, through the audited privilege writes (`docs/migrations/org-editor-privs.md`).
`migrate/ProcessorKeySetsCli` (the private `scripts/migrate-processor-keysets.sh`) moves SANDBOX-mode processor
configs' test keys from the live slot to the test slot; every secret write goes through `ProcessorSecrets.put`
(read-merge-write, refused when the read fails), so it can touch only the config it names
(`docs/migrations/processor-key-sets.md`). `migrate/VersionLinkCli` (the private `scripts/translate/link-versions.sh`)
links language-version rows written before linking to their sources from an owner-built mapping file, adding only
`sourceId`, `sourceHash` and `machineHash` through `dynamo/RawRows` (`docs/migrations/version-links.md`).
`migrate/PersonFinishCli` (the private `scripts/finish-old-deleted.sh`) finishes the removal of every person the old
trash icon soft-deleted, each through `PersonRemovalCommands.remove` as the operator; it cannot be undone. `plan` reads
only and lists what `PersonOrphanReport` counts; `apply` takes a saved plan's ready lines and no other, re-reads each
record before and after, and saves a copy first. It reads every trip once for a run and narrows each removal to the
trips that hold something of that person (`PersonRemovalCommands.onTrips`), then looks at everyone it removed over
every trip again: a per-trip step added to `PersonScan` or `PersonCascade` needs its line in `PersonCascade.TripFacts`
(`PersonSweepTripsTest` catches a new store call that carries the trip's id, not every way to add one). `verify`
looks for anything the running app wrote back from a stale
copy, and `repair` removes event notes and sign-ups that did come back. A record with a profile picture, a chat seat,
a payment record, a refusing check, or a family or organization row the cascade would not reach is left for its page
(`docs/person-delete.md`, "Existing orphans"). The
family-accounts
migration scripts (report/migrate/consistency) live in the private repo's `scripts/` -- see
`docs/family-accounts.md`.

- `rotate-password-pepper.sh` is DRY-RUN unless `--apply`. Rotation adds version N+1 and RETAINS old keys (a
  supplied `--value` must be strict base64; `openssl base64 -d` is too lenient). `--migrate` runs
  `PasswordMigration` (`--parallel N`; idempotent, re-run until `plaintext=0`) from `trip/target/ROOT`, so
  `mvn install` first: a stale ROOT once ran an old argument parser and silently stayed in dry-run.
- A class under `migrate/` ships in the WAR, and `beans.xml` discovers every class. A named concrete class there (or
  anywhere in main code) that extends a class somebody injects is a second bean of that type: Weld finds two
  candidates and the site does not start at all (WELD-001409), which no unit test, checkstyle or SpotBugs run sees
  (2026-12-30: a stand-in for `ProfilePhotoCommands` in `PersonFinishMigration`). Make a stand-in an anonymous class,
  which is no bean. `ArchitectureTest.noNamedClassExtendsAnInjectedBeanClass` checks it; prove a new one with a real
  start (one webtest class, or the container).
