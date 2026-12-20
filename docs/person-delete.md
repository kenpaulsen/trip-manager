# Removing a person, and merging a duplicate

An admin removes a person, or merges a duplicate into the person who stays, on the Manage People page
(`admin/adminManagePerson.xhtml` in the pages repo, the "Person hub"). Both start from one inventory of every
kind of data that names the person, so the admin sees what will happen before anything changes. Owner decisions
2026-12-19; the self-service account deletion (`docs/moderation.md`, "Account deletion") runs the same cascade.

Read this before touching `action/PersonRemovalCommands`, `PersonMerge`, `PersonCascade`, `PersonInventory`,
`PersonRemovalPage`, `PersonDataStore`, or adding a table or a person-id field anywhere.

## Why it exists

The old trash icon only soft-deleted the `people` row: the name, email, passport and the rest stayed on it; the
login went last and survived when it was not a plain user login; and every other table that named the person
(memberships, rosters, registrations, privileges, chat memberships, rooms, block lists, mail problems) kept the
id. The self-service cascade (`AccountDeletionCommands`) did much more, but the admin page never called it, and
tables added since had been handled by neither path.

## The pieces

| Piece | Role |
|---|---|
| `PersonCascade` | The removal steps, shared with self-service deletion. Each step is idempotent. |
| `PersonRemovalCommands` (`#{personRemoval}`) | Inventory, checks, `remove`, `merge`, `makeManager`, reach. |
| `PersonMerge` | Applies a merge's choices to the keeper; the duplicate is then removed by the cascade. |
| `PersonInventory` | What the inventory answers: findings, fates, checks, choices, field differences. |
| `PersonRemovalPage` (`#{removalPage}`) | The page's request-scoped entry: memoized inventories, posted choices. |
| `PersonDataStore` | The registry: every table and what removal does to it (below). |
| `FamilyCommands.deleteFamilyMember` | A manager's delete of a created member (no login, no trips, no money): it runs the cascade's organization, person-data, mail-problem and scrub steps. |

## The registry (the anti-drift piece)

`PersonDataStore` lists EVERY DynamoDB table with its fate on removal (DELETE, SCRUB, KEEP, or NONE with the
reason it holds no person's data). `PersonDataRegistryTest` reads every `*_TABLE` constant in `dynamo/` and fails
when one is not registered, so a new table cannot ship without someone deciding what removing a person does to
its rows. It cannot see a new person-id FIELD on an existing table; the pre-push review checklist carries that
line ("a new field that holds a person id or email has an entry in `PersonDataStore`, and the cascade handles it").

## What happens to each kind of data (a removal)

| Data | Fate |
|---|---|
| Login, passkeys, tokens, remember-me, push devices | Deleted, first: nobody signs in mid-way |
| Profile row | Scrubbed to "Deleted Account", then soft-deleted (money and audit rows still point at the id) |
| Registrations, roster and staff seats, event sign-ups and notes | Deleted, on every trip |
| Room occupancy | The person leaves every room; the reservation stays |
| Chat messages, photos, comments, reactions | Kept, author "Deleted Account" (self-service erases them) |
| Chat memberships, drafts, guest-channel rows, support seat | Deleted (memberships marked LEFT) |
| Person data (to-dos, notes, block list) | Deleted; the person also leaves other people's block lists |
| Organization memberships and admin seats, privileges | Deleted; privileges on EVERY trip and organization |
| Family | The person leaves it; an admin removal never takes dependents along |
| Transactions, payments, store orders, signed waivers, audit | Kept |
| Scheduled message history | Scrubbed (name and address); messages still waiting to go are canceled |
| Pictures and reservations they created | Kept; listed so the admin sees them |
| Mail delivery problem for their address | Deleted, unless another live person uses the address |

Not itemized (kept, editor or creator stamps): pages, templates, organization documents, budgets, expense
reports, chat channels and invite links.

## The checks (owner decision: every one refuses until fixed)

1. **Registered** on, or rostered for, a trip that has not ended; or assigned a room on one. Fix: the trip's
   registrations, or its lodging page.
2. **Payment:** a payment still in flight, or a balance owed in any organization. Fix: Payments.
3. **Sole manager** of a family with other members. The finding lists the members; "Make manager" promotes
   one (`makeManager`; a member without an email cannot manage).
4. **Sole admin** of an organization. Fix: the organization's admins.
5. **Reach:** a site admin, or `peopleAdmin` in EVERY organization the person belongs to, plus the sign-in rule when
   the person signs in, and management of every organization the person administers, login or not
   (`OrgCommands.canRemovePerson`). Never yourself: your own record shows its own refusal and lists everything.
   Without it the inventory holds this one finding and nothing else, so nothing from an organization the admin does
   not manage is listed; the page points the admin to a site admin. Someone the admin cannot reach at all
   (`canAdminPerson`) has no inventory, in a removal or on either side of a merge: the ids are request parameters. A
   merge's balance lines name only the duplicate's organizations.

When the person has chat messages, photos or comments, the removal drawer suggests a merge instead.

## Merge

`mergeInventory(duplicate, keeper)` lists the same findings with the admin's CHOICES (the default first):

| Kind | Choices |
|---|---|
| Upcoming trip only the duplicate is on | Move to the keeper; Cancel it |
| Upcoming trip both are on (marked Both) | Drop the duplicate's, keep the keeper's; Use the duplicate's instead (the keeper's registration is deleted first) |
| Past trips | Move to the keeper; Drop |
| Upcoming room | Give the bed to the keeper; Free the bed (the only choice when the keeper already sleeps elsewhere on one of those nights) |
| Payments and charges | Re-file under the keeper; Leave under "Deleted Account" |
| Store orders | Move to the keeper; Leave |
| Chat messages, album photos, comments | Move to the keeper; Keep as record (album photos count even when their messages have expired) |
| Chat memberships | Add the keeper to the chats they have no row in (a chat they left or were removed from stands); Drop |
| Privileges | Give to the keeper; Drop (a site admin only: for anyone else they go with the duplicate) |
| Pictures and reservations created (chat-album photos are the chat choice's) | Credit to the keeper; Keep as record |
| Named on block lists | Block the keeper instead; Take off the list |
| To-dos, notes, block list | Combine with the keeper's (never the duplicate's push devices); Drop |
| Family manager, organization admin seats, memberships, past rooms | Fixed: the keeper takes the place (an organization admin is merged away only by someone who manages each organization they administer, so the seat always passes) |
| Login, devices, picture, mail problem, profile, waivers, message history | Fixed: as for a removal |

In a merge, Registered and a balance owed are choices, not refusals (owner, 2026-12-19); a payment in flight
and reach over the duplicate still refuse, and so do two different families (unlink one first) and a shared or
batch charge both people are in (re-filing would give the keeper two shares; staff take one off the charge).
Reach over the keeper's other organizations is not required: their rows there are only added to. The keeper
joins the duplicate's organizations before any trip moves, since a roster takes members only. The duplicate's
family-manager seat passes to the keeper, whether the keeper joins the family or was in it already; managers'
`managedUsers` follow the family row, as `FamilyCommands` keeps them (Make manager does the same).

Standing moves only with a caller who could give it: a trip's coordinator seats (director, facilitator) pass to the
keeper only when the caller manages the trip's organization (a site admin does), and a family's manager seat only to
a keeper with a working email address (otherwise the merge refuses, as `FamilyCommands` does). Every write the merge
makes is checked; a failed one stops it before the duplicate is removed.

Field values: the merge copies the fields the admin picked (names, cell, address, birthdate, known traveler
number, passport, emergency contact, notes). The sign-in email is not one of them: it decides how the keeper
signs in, so it is changed on the profile, under the sign-in rule.

**Re-filing money** (owner decision 2026-12-19, option b): each live transaction gets a NEW row under the keeper
with the same id (a per-person id that ends in the duplicate's id, such as a lodging bill or a checkout bill, ends
in the keeper's instead, so the billers find it as the keeper's own; a keeper already holding that id refuses),
type, date, amount, organization and store order; its trip and event bindings move to the new key; a shared row's
other members (each holds a row of its own, tied by the group id) have the duplicate replaced by the keeper in their
row's member list; then the old row is soft-deleted with a note naming where it went. Nothing is destroyed, but this
is the one place a money row changes owner. Processor `payments` rows keep their payer id (they are the processor's
record). The Review step shows the keeper's balance per organization before and after; a credit (both paid for the
same trip) is refunded or applied by staff on the Payments page afterwards.

The merge refuses when the challenge word is wrong, when either person is gone, when anything still refuses, or
when the posted choices are not exactly the inventory's (a finding gone, or one with choices the admin never saw,
such as a payment recorded since the sheet opened): the admin reviews again. It applies the choices
(`PersonMerge`, which only adds to the keeper or re-points rows at them), saves the keeper, then removes the
duplicate with the admin cascade.

## Running it

`remove(subject, challenge, actor)` and `merge(...)` check the typed word on the server (`delete`, `merge`),
rebuild the inventory with `Cached.NO` reads, and refuse if anything blocks. The cascade order is access first,
then presence (chat, guest rows, support seat, profile pictures, person data, block lists, privileges), trips
(registrations, seats, events, rooms, waiting sends, message history, outreach), family, organizations, the mail
problem, and the person row LAST, so a stop part way leaves a findable person and a re-run finishes.

No email is sent by an admin removal or merge. The audit trail records `PERSON` with `PERSON_DELETE (admin): ...`
or `PERSON_MERGE: ...` (both ids, the fields taken, every choice, a per-finding tally); a failure writes an
`ALARM`, and the page says running it again finishes the job.

## Existing orphans

People deleted by the old trash icon still have leftovers. `migrate/PersonOrphanReport` (launched by the pages
repo's script, `docs/ops-scripts.md` there) REPORTS them, read-only; the owner decides per finding whether to
fix, file an issue, or ignore.

## Tests

`PersonRemovalCommandsTest` (removal, every check, reach, merge with re-filing and bindings, `use`),
`PersonMergeTest` (family, organizations, rooms, chats, block lists, person data, the page bean),
`PersonDataRegistryTest` (the ratchet), `AccountDeletionCommandsTest` (self-service, unchanged, plus the stores the
trip walk missed), and the pages repo's `PersonRemovePwIT` and `PersonMergePwIT`.
