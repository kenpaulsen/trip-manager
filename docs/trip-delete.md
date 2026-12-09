# Deleting a trip (destructive)

The "Delete Pilgrimage" button on `/trip/edit.jsf` permanently deletes a trip and every row that references
it. There is no soft-delete variant and no other caller: `TripDeleteCommands` (`#{tripDelete}`) owns the
authorization, the blocking conditions, and the cascade. Feature landed 2026-08-22.

## Who may delete

The trip's **Editor Admin** (`tripMgr`, which a site admin holds implicitly via `Caller.has`) who is **also
an admin of the organization that owns the trip** (`OrgCommands.canManageOrg`; site admins pass).
Org admins live on `Organization.adminIds` -- roster-style membership, deliberately NOT a privilege row, so
they do not appear on `admin/editPrivs.xhtml`. A trip with no `orgId` falls back to site admins only
(`canManageOrg` refuses blank org ids for everyone, by design).

## What blocks a delete

The button renders in a lighter red while any condition holds; clicking it explains each reason via growl
instead of deleting. The server re-checks everything inside `deleteTrip` against fresh `Cached.NO` reads, so
a stale page cannot slip a delete through.

1. **People on the trip** (`Trip.people` non-empty).
2. **Approved registrations** (`Registration.Status.CONFIRMED`). Unapproved rows do not block -- they are
   deleted with the trip, and the confirm dialog says how many.
3. **Payments not in a terminal state** -- any payment row for the trip whose status is not `CANCELLED` or
   `FAILED`.
4. **Live transactions** -- any trip-bound transaction (via `bindings`, `5_{tripId}` → `TRANSACTION`) whose
   `deleted` stamp is null.

**Financial history is never destroyed** (user decision 2026-08-22): once every bound transaction is
soft-deleted and every payment terminal, the delete proceeds and deliberately LEAVES the transaction rows,
payment rows, and their `bindings` links dangling as the record of money that once moved.

## The confirm dialog

Its own non-global `p:dialog` (`delTripDlg` -- the page's `global="true"` confirmDialog belongs to the
trip-event delete). Type-`delete` challenge in the `adminManagePerson` style: the Delete button is
JS-disabled until the word is typed, and the server validates the challenge again. If the trip's chat still
holds messages or photos, the dialog says so in red -- that is the "purge everything or cancel" decision
point (user decision: prompt, don't block).

## Cascade order (and why)

Rows that can only be FOUND through something else go while that something still exists; the trip row goes
LAST so a crash mid-cascade leaves a findable trip, and a re-run finishes the job (every step is idempotent).

1. **Chat** -- `ChatCommands.purgeTripChat`: invite rows (`chat_invites`, which `purgeChannel` does not
   touch), the channel/messages/reactions/members purge, guests' `person:{id}` reverse-index rows in
   `chat_members` (captured from the member list BEFORE the purge deletes it), then
   `ChatPhotos.deleteAllForTrip`: album rows in slot `tripChat-{tripId}`, each photo's `photo:{s3Key}`
   comment channel, and a store sweep of everything under `chat/{tripId}/` (S3 prefix listing + one wildcard
   CDN invalidation; the local-mode object map in local mode).
2. **Registrations** -- every row in the `tripId` partition, including rows the read path filters out.
3. **Todos + person_data** -- todo rows first (their dataIds key the per-person `TodoStatus` rows), then a
   `person_data` sweep for those dataIds plus `room{tripId}`: candidates (roster + registrants + privilege
   holders, captured before their rows went) via the cached read path, then one raw table scan for anyone
   else -- room rows are created lazily by mere page READS, so no roster predicts who has one.
   Since the lodging feature (2026-09) a mere READ of a room no longer creates a `room{tripId}` row (the
   page value is transient until `saveRoom`), so the sweep only meets rows an admin actually wrote.
4. **Trip-scoped privilege rows** (`tripMgr{id}`, `tripView{id}`, `tripFinAdmin{id}`, `tripFinView{id}`,
   `chatMgr{id}`) -- deleted outright via `PrivilegesDAO.deletePrivilege` (the tripId is fused into their
   partition key; a deleted trip would strand them forever).
5. **Trip events** -- before the trip row: `trip_events` rows carry NO tripId, so `Trip.getTripEventIds()`
   is the only handle on them.
6. **Badge images** -- `BadgePhotoCommands.deleteAllForTrip`: every key on `Trip.badgeImages` plus a store
   sweep of `badgeImages/{tripId}/` (superseded versions, never-saved uploads).
   **Trip pictures** (issue 154) the same way: `TripPictureCommands.deleteAllForTrip` removes all three renditions
   of every picture on `Trip.pictures`, then sweeps `tripPictures/{tripId}/` (an upload whose row save failed).
7. **Lodging** -- every `ReservationOffer` and `Reservation` in the trip's two partitions
   (`DAO.deleteLodgingForTrip`, raw reads so rows the cache never saw go too). Their lodging Bill rows are
   transactions and follow the transaction rule: never destroyed, soft-deleted by the blocker before the
   delete could start. See `docs/lodging.md`. The trip's planning budget (`trip_budgets`, one row) goes with
   them (`DAO.deleteTripBudget`); see `docs/budget.md`. The trip's EXPENSE REPORT and its receipts do NOT:
   they are the record of money actually spent, so they stay, like the transaction rows
   (`docs/expense-report.md`). The trip's required-document pins live on the trip row and go with it; the SIGNATURES
   (`waiver_acceptances`) stay, write-once records nothing deletes (`docs/waivers.md`). The trip's scheduled
   messages AND their send history (`trip_reminders`, the whole partition) go with the trip
   (`DAO.deleteRemindersForTrip`): no mail can follow a deleted trip, and the record of who was mailed is not
   kept past it (`docs/reminders.md`).
8. **The trip row** -- `TripDAO.deleteTrip`: the item, its point-cache entry, and its org's two `TripIndex`
   sorted sets (`t1:o:{orgId}:idx:trips` and `:idx:person_trips`, the `removed` branch of `TripIndex.update`;
   the org leaves the orgs set with its last trip, `docs/caching.md`).

Audited as `AuditAction.TRIP_DELETE` (success with a per-table tally; refusals and failures as FAILURE).
The `audit` rows targeting the trip are the one reference that stays -- append-only by IAM and by design,
they are the permanent record of the deletion itself.

## Known edges

- A concurrent `TripEditDrafts` draft held by another admin can re-create the trip row if they press Save
  after the delete (drafts are heap-only working copies). Accepted: rare, visible, and re-deletable.
- `chatContentSummary` counts raw message rows (tombstones and system notices included) up to a cap of
  1000, shown as `1000+`.
- The payment blocker check is a `payments` table scan (`getAllPayments` -- the table is uncached and has no
  trip index). Blockers are memoized per request, and the page only computes them for users who can delete.
- A store product that names the trip (`StoreProduct.tripIds`, `docs/store.md`) keeps the deleted trip's id: the
  cascade does not touch the store. A `TRAVELERS` product whose trips are all gone is then visible to no buyer,
  the sales-by-trip report keeps the trip's row with a blank title, and making the product ACTIVE is refused ("A
  product can name only this organization's own trips") while the id is there. A Save from the product editor
  takes it out: its trip checkboxes offer only trips that still exist (`StoreProductCommands.setTripIds` for a
  Java caller). Past orders are untouched: their lines hold the trip ids as sold.

## Tests

- `TripDeleteCommandsTest` -- authorization matrix, every blocker, the cascade, failure/re-run.
- `TripChatPurgeTest` -- the chat cascade incl. invites and guest reverse rows.
- `TripDeleteDaoTest` -- the raw-table (production) enumeration shapes the in-memory store cannot exercise.
- `BadgePhotoCommandsTest` -- listed + stray badge sweeps, local and remote.
- `TripPictureCommandsTest` -- the same for trip pictures.
- `TripDeletePwIT` (webtest) -- the page wiring: soft button + explanation, dialog, typed challenge, gone.
