# Removing a person, and merging a duplicate

An admin removes a person, or merges a duplicate into the person who stays, on the Manage People page
(`admin/adminManagePerson.xhtml` in the pages repo, the "Person hub"). Both start from one inventory of every
kind of data that names the person, so the admin sees what will happen before anything changes. Owner decisions
2026-12-19; the self-service account deletion (`docs/moderation.md`, "Account deletion") runs the same cascade.

Read this before touching `action/PersonRemovalCommands`, `PersonScan`, `PersonMerge`, `PersonCascade`,
`PersonInventory`, `PersonRemovalPage`, `PersonDataStore`, or adding a table or a person-id field anywhere.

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
| `PersonRemovalCommands` (`#{personRemoval}`) | Reach, `remove`, `merge`, `makeManager`, balances, field values. |
| `PersonScan` | Builds one inventory: walks every store, and raises the findings and the checks. |
| `PersonMerge` | Applies a merge's choices to the keeper; the duplicate is then removed by the cascade. |
| `PersonMergeItems` | What each count in a merge's inventory is made of, and what the keeper has of it. |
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
| Profile row | Scrubbed to "Deleted Account", every personal detail blanked (sex too), then soft-deleted (money and audit rows still point at the id) |
| Registrations, roster and staff seats, event sign-ups and notes | Deleted, on every trip |
| Room occupancy | The person leaves every room; the reservation stays |
| Chat messages, photos, comments, reactions | Kept, author "Deleted Account" (self-service erases them) |
| Chat memberships, drafts, guest-channel rows, support seat | Deleted (memberships marked LEFT) |
| Person data (to-dos, notes, block list) | Deleted; the person also leaves other people's block lists. A to-do on someone else's list that names this person as its owner (`Status.owner`, set only by staff over REST) keeps the old id: only an admin can then change it |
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
   one (`makeManager`; a member without an email cannot manage). Making a manager hands the family's other members
   to them, so it takes the rule a merge's manager role takes ("Who may pass a family's manager role on", below);
   for a caller it refuses, the member's button is off and the line beside it says to ask a site admin.
4. **Sole admin** of an organization. Fix: the organization's admins.
5. **Reach:** a site admin, or `peopleAdmin` in EVERY organization the person belongs to, plus the sign-in rule when
   the person signs in (so then an admin of each of those organizations too: People Admin alone removes only people
   who have no login), and management of every organization the person administers, login or not
   (`OrgCommands.canRemovePerson`). Never yourself: your own record shows its own refusal (no check, so no "Ask a
   site admin": a site admin cannot remove themselves either) and lists everything.
   Without it the inventory holds this one finding and nothing else, so nothing from an organization the admin does
   not manage is listed; the page points the admin to a site admin. Someone the admin cannot reach at all
   (`canAdminPerson`) has no inventory, in a removal or on either side of a merge: the ids are request parameters.
   The removal drawer and the merge sheet then say only that the person is not available, in the same words they use
   when an admin of limited reach opens someone already removed, so they never tell whether the id is someone in another
   organization. A merge's balance lines name only the duplicate's organizations that the caller administers.

When the person has chat messages, photos or comments, the removal drawer suggests a merge instead. The count reads a
trip's chat, and the comment threads of every photo in it or in its album, only where the person could have written: a
chat membership row in any state, a roster or staff place or event sign-up, a registration, or a read cursor. Walking
every trip's whole chat on each render was thousands of reads in a large organization. The threads are read eight at a
time (`PersonCascade.photoThreads`), and which photos count is one list (`PersonCascade.photoKeys`) for the count, the
merge and the self-service erase. One who wrote with none of these (a family member or a `tripView` holder who never
opened the chat, or a signed-in stranger commenting on a visible album photo) is not counted, but their words still
move: the merge walks every trip's chat unless the plan keeps the chat as a record.

## Merge

`mergeInventory(duplicate, keeper)` lists the same findings with the admin's CHOICES (the default first):

| Kind | Choices |
|---|---|
| Upcoming trip only the duplicate is on | Move to the keeper; Cancel it (a coordinator seat that will not pass is noted) |
| Upcoming trip both are registered for (marked Both) | Drop the duplicate's, keep the keeper's; Use the duplicate's instead (the keeper's registration is deleted first) |
| Upcoming trip both are on, only the duplicate registered (marked Both) | Move to the keeper; Cancel it |
| Upcoming trip both are on, the duplicate not registered (marked Both) | Drop the duplicate's place; Move to the keeper (roster place and event sign-ups; the keeper's registration stays). Move comes first instead when the keeper has no roster place and no live registration there and the move would give them something |
| Past trips | Move to the keeper; Do not move. Asked only when a move would give the keeper something on an ended trip (`keeperGains`: a registration, a roster place, an event sign-up or note they lack); otherwise one fixed line says nothing moves. The keeper's own registration always stays, and a second one for the same trip is deleted, never moved |
| Upcoming room | Give the bed to the keeper; Free the bed (the only choice when each of the duplicate's stays there shares a night with one of the keeper's; when only some do, both choices stand and those beds are freed either way) |
| Payments and charges | Re-file under the keeper; Leave under "Deleted Account" |
| Store orders | Move to the keeper; Leave |
| Chat messages, album photos, comments | Move to the keeper; Keep as record (album photos, and comments on anyone's album photo, count even when their messages have expired) |
| Chat memberships | Add the keeper to the chats they have no row in (a chat they left or were removed from stands), with the duplicate's own row (role, mute, preferences, invite, read cursor). A trip's chat only where the keeper takes part in it in their own right after the merge (`ChatStanding.own`: a roster place, `tripView`, or family on the trip, the duplicate not counted; never the caller's admin role): a plain row, with the duplicate's join date, or from a guest's row floored at the chat's creation and no longer a guest's. Or where the keeper has no such standing and the duplicate was a guest with no place on the trip: the guest row as it was. Otherwise none; Drop. Whatever is chosen, a moderator's REMOVAL of the duplicate from a chat passes to a keeper who has no row there, as a removal of the row they would have been given (guest mark, mute and preferences kept, since an add-back only flips the state): no row would mean JOINED for anyone with standing on the trip |
| Privileges | Give to the keeper; Drop (a site admin only: for anyone else they go with the duplicate) |
| Pictures and reservations created (chat-album photos are the chat choice's) | Credit to the keeper; Keep as record |
| Named on block lists | Block the keeper instead; Take off the list |
| To-dos, notes, block list | Combine with the keeper's (never the duplicate's push devices; a to-do the duplicate owned names the keeper as its owner, since only its owner or an admin may change it; a to-do the keeper already holds that names the duplicate as owner is put right too, whatever is chosen: `ownTodos`); Drop. Not covered: a to-do on a THIRD person's list that names the duplicate as owner keeps the old id, and only an admin can then change it |
| Family manager, organization admin seats, memberships, past rooms | Fixed: the keeper takes the place (an organization admin is merged away only by someone who manages each organization they administer, so the seat always passes; a family's manager role passes only for a caller who may hand its people over, and otherwise the line refuses: "Who may pass a family's manager role on") |
| Login, devices, picture, mail problem, profile, waivers, message history | Fixed: as for a removal |

In a merge, Registered and a balance owed are choices, not refusals (owner, 2026-12-19); a payment in flight, reach over
the duplicate and any decision in an organization out of the caller's reach (next section) still refuse, and so do two
different families (unlink one first) and a shared or batch charge both people are in (re-filing would give the keeper
two shares; staff take one off the charge). Two lodging rows of one stay are not a refusal when the keeper sleeps in it:
the duplicate's bill is that bed billed twice, so the merge closes it (soft-deleted, noted) instead of re-filing it, and
its line says so; the room's split follows on its next lodging recompute, and the bill is closed whatever is chosen for
the rest of the ledger. The bill for a bed the merge frees is closed the same way, so the keeper owes for exactly the
beds they sleep in. That is decided for each STAY, never for the trip, since a person may have several on one
(`keeperSleepsElsewhere`): a stay that shares a night with one of the keeper's is always freed, and its bill has a
line of its own (`BED_FREED`); any other stay goes by the room's choice on an upcoming trip
(`PersonInventory.closesBill`), and moves with its bill on an ended one. `theKeeperOwesForExactlyTheBedsTheySleepIn`
checks the rule over every combination. A bill for a stay the keeper is billed for but not in refuses with the lodging
page (put the keeper in it; the bill then closes the same way); a cancellation credit or a canceled stay, with Payments.
Reach over the keeper's other organizations is not required: their rows there are only added to. The keeper joins the
duplicate's organizations before any trip moves, since a roster takes members only. The duplicate's family-manager seat
passes to the keeper (one with a working address, below), whether the keeper joins the family or was in it already;
managers' `managedUsers` follow the family row, as `FamilyCommands` keeps them (Make manager does the same).

**Who may pass a family's manager role on.** A family manager acts for every member, and may give a member their
first email address, which decides who signs in as that member (`docs/family-accounts.md`). So the role, and the
people it manages, pass to the keeper only when the caller is a site admin or may change the sign-in of EVERYONE the
keeper would come to manage (`OrgCommands.canChangeSignInOf`, `docs/org-admin.md`, "Changing how someone signs in":
an admin who is also the People Admin of every organization that person belongs to, and the rest of that rule). That
is every other member of the family, and anyone else on the duplicate's own `managedUsers` list, which the merge
copies whole (`PersonRemovalCommands.handedTo`, `callerMayHand`). Reach over the duplicate is not enough: People
Admin alone passes no manager role, and neither does an organization's admin when one member also belongs to an
organization the caller does not run. A member in no organization is a site admin's only. Otherwise the FAMILY line
refuses with "Ask a site admin", and nothing of the family changes. The sheet's answer is not trusted when the merge
runs: `PersonMerge` asks the rule again before its first write and where the role is written, and stops the merge
instead of joining the keeper without the role. A role that would hand nobody over (a family of the manager alone)
passes for anyone who may merge. Make manager asks the same rule over every member but the new manager
(`FamilyManagerHandOverTest`). A keeper who is a manager of the family already is asked for only over the people
they do not manage yet (`PersonRemovalCommands.mergeHands`, `rolePasses`): two managers whose lists agree hand nobody
over, and the FAMILY line says nothing moves; a keeper who is on the family row as a manager and manages nobody (a
merge that stopped after the row was saved, run again) is handed everyone, the line still moves, and the rule is
asked as on the first run. The family is the merge's first step (`PersonMerge.run`), straight behind that question,
so a refusal where the row is written leaves no chat, organization or money moved.

**Who may put the keeper in a family.** A keeper who is not in the duplicate's family takes the duplicate's place in
it, and every manager who stays comes to manage the keeper (`PersonMerge.managersGain`). That hands the keeper to
those managers, so it takes the same rule over the KEEPER: a site admin, or a caller who may change the keeper's
sign-in (`callerMayHand` over the keeper alone; People Admin alone joins nobody, and neither does an admin when the
keeper also belongs to an organization the caller does not run). Otherwise the FAMILY line refuses with "Ask a site
admin" and nothing of the family changes; `PersonMerge` asks again before its first write and where the membership
is written. The rule is asked only where somebody gains the keeper (`PersonRemovalCommands.gainingManagers`): a
keeper already in the family, and a family whose only manager is the duplicate, join for anyone who may merge. A
keeper whom a stopped merge left on the family row, with their own row naming no family, is still joining: run again,
the managers who do not manage them yet gain them, and the rule is asked as on the first run
(`FamilyManagerHandOverTest`).

The person who stays comes first in the two cards, the Values columns and the tables behind a line. Whatever names one
of the two (a button, a column heading, a note under a choice) uses their email: two records of one person often carry
the same name, or names a letter apart (owner, 2026-12-23 for the two buttons that name the duplicate, 2026-12-28 for
the rest). It falls back to the full name when the address is blank, is not an address, or is held by BOTH: no two live
people share one, but a record the old trash icon deleted keeps its address, and the same person may have signed up
with it again (`PersonRemovalCommands.sheetName`). So a column heading leads with the role (Stays, Goes away), which
tells the two apart whatever follows.

**Past trips ask only where there is something to decide** (owner, 2026-12-28). On an ended trip the keeper's own
registration always stays; the duplicate's is moved only where the keeper has none, and is otherwise deleted with the
duplicate. Where the keeper already has everything the duplicate has on every ended trip, Move and Drop ended the same
way, and asked about a trip marked Both the owner could not tell whether the registration that stays was at stake. So
the line is then fixed and says nothing moves; when it does ask, each answer carries a note saying what happens to each
person, and the row behind it marks each registration ("stays as it is", "deleted, not moved") and counts a
person's private event notes, never showing them: a note the keeper lacks is deleted unless the place moves. A
director or facilitator seat is not part of the answer: it passes to the keeper either way (for a caller who manages
the trip's organization), and the line says so. A past place in an
organization out of the caller's reach always keeps the question: it then refuses as every such decision does (next
section), and reads the same whether or not the keeper is on that trip too. In a merge, a private event note the keeper
does not have counts as a place on a trip though the person is otherwise not on it (`PersonScan.notesToGain`): the
note is deleted unless it moves, so a line is there to say so, and out of reach it refuses like any other. On an ended
trip that is the past trips' line. An upcoming trip gets a line of its own, "Event notes: (trip)", with Move to (the
default) and Do not move (`upcomingNotes`): it is no registration, and never a line both have, since with the keeper on
the trip that line's default drops the duplicate's side, here the only copy of the note. Moving it writes the note; it
never registers the keeper or adds a roster place (a canceled registration row of the duplicate's, which no line shows,
is carried along as on any move). A plain removal lists no line for it. A canceled or never finished
registration is not a reason to ask, though a move carries it along: no line shows it. On an ended trip out of the
caller's reach it is left where it is (`PersonMerge.trips`), since nothing else can be there once the line has not
refused. Reach is asked again as the merge runs and answers no on any doubt, so an ended trip the move leaves out is
checked: if the keeper was to gain something there, the merge stops before the duplicate is removed and can be run
again (`movesEnded`). A private event note that was cleared is stored empty and is no note (`eventNote`).

A director or facilitator role passes whatever is chosen, on an upcoming trip as on a past one ("Cancel it" included),
so a line that asks says "Whatever you choose"; where one passes and another goes with the duplicate, a single sentence
says both (`seatNotes`). The pages say "role", never "seat" (owner, 2026-12-28: on a trip, a seat is a place on a
plane). The inventory notes the trips where a role passes (`roleTrips`): whether the caller may pass it on is asked
again as the merge runs and is no on any doubt, so a role the sheet promised that can no longer pass stops the merge
before the duplicate is removed, instead of being dropped under a report of success. It is asked once per trip and
before the first write for that trip (`passesRoles`): stopped after the registration had moved, a re-run would find
both people registered, no longer offer the move, and leave the keeper registered with no roster place. For the same
reason a trip's registration moves last, after its roster, roles and events are saved (`moveRegistration`). And where
the duplicate has no live registration, an upcoming trip's line defaults to the move when the keeper has no roster
place and no live registration there and would gain something (`tripChoices`, `keeperGains`): an event sign-up saved
before a later save that failed puts the keeper "on the trip" with nothing else, and Drop first would lose the rest. A
keeper with a registration of their own keeps Drop first: on the roster while still Pending they could not be approved
(`Trip.canJoin`).

Every answer on an upcoming trip's line carries a note saying what it does to each person (owner, 2026-12-28), as the
past trips' answers do.

The sheet masks nothing (owner decision 2026-12-23), whatever either person's privacy settings say: choosing between two
records means reading both. It opens only for an admin of both people, who could reveal each value anyway.

A line that would change nothing is not drawn (owner, 2026-12-23): an organization both people are in is not listed, and
neither is the duplicate's profile, whose values the Values step has just shown wherever they differ. The keeper takes
an admin seat whether or not there is a membership line. An organization out of the caller's reach is counted either
way.

The sheet has two steps, Values and Activity (owner, 2026-12-23): a third, Review, only listed the Activity choices
again. What it added is at the foot of Activity: the balances, the typed word and the merge button. Each line says what
the option picked does, a payments or room choice works the balances out again, and Check again (there while something
blocks) and a refused merge draw the sheet again with every choice kept.

### The items behind a count

On the Activity step a line opens to its items (`PersonInventory.Item`, `PersonMergeItems`): the trips, rooms,
organizations, chats, payments, privileges and so on. What both people may have (a trip, a room, a chat, a signature, a
privilege) is a table with the Values step's columns, the keeper's first: "Confirmed (stays as it is)" beside "Pending".
What only the duplicate can have is a plain list. An upcoming trip both are on opens by itself, since the admin is
choosing between the two. A cell says what the merge DOES, so a change to `PersonMerge` changes it too. The scan records
an item as it reads the row, so nothing of the duplicate's is read twice, and the page opens a line in the browser: no
request redraws the step and loses a choice. A plain removal has no items.

An item names its trip or organization, so it is shown only to a caller who administers that organization's people
(`callerReachesOrg`); the rest are one line saying how many. An AMOUNT is a second question (`callerReadsMoney`: Org
Finance Viewer in that organization, `PeopleReach.ofMoney`): a People Admin without it gets every line, check and
choice as a finance viewer does, in a merge and in a removal, with "the amount takes Org Finance Viewer" where the
amount would be (a ledger row, a store order's total, a balance owed, a card payment in progress, the balances at the
foot of Activity, which then say neither owed nor credit). It refuses nothing: that is reach's alone. The rest of the
inventory follows the same rule: a trip or room of an organization the duplicate has left is "a trip you do not have
access to", and the balance lines leave that organization out. Your own record names everything.

**A decision out of the caller's reach refuses** (owner decision 2026-12-22), with "Ask a site admin": the caller cannot
see what they would be choosing, and the organization is not theirs to choose for. In a merge that is any finding with
choices that counts something of such an organization (its trips, ledger rows, store orders, chats, reservations:
`PersonMergeItems.attach`), and any bed there, on a past trip too. In a removal it is a trip, room, balance or open
payment there that a check refuses for (`addWithheld`). The refusal says only that there is something: no amount, no
link, and never whether the keeper is there too. What belongs to no organization (the support chat, a site-level
picture) refuses nothing. Every trip and ledger row has one; a row that somehow had none would be a site admin's only,
as in the ledger.

Never listed: what a chat message says (a count per chat), the content of a private note, whom the duplicate blocks, and
who blocks the duplicate (that line has no items, and a failed write says "another person's block list", since its
message reaches the log and the audit trail).

Standing moves only with a caller who could give it: a trip's coordinator seats (director, facilitator) pass to the
keeper only when the caller manages the trip's organization (a site admin does; otherwise the trip's finding says the
seat stays behind), whatever is chosen for the duplicate's registration there, and a
family's manager role only from a caller who may hand its people over (above) and only to a keeper with a working
email address, as `FamilyCommands` requires. A keeper without
one joins as a plain member while another manager with an address stays; with none left the merge refuses ("Family
manager seat needs an email address"), and making another member a manager clears it. Every write the merge makes is
checked, and a failed one stops it before the duplicate is removed: a re-pointed message is read again when the write
answers empty (gone, or a failed put), and a block is let go only when the person blocked no longer exists.

The only live registration of the two is never dropped by default, and never offered for replacement. A registration
that moves does so unless the keeper has a live one for that trip. A canceled or never finished registration is a stored
row too (`NOT_REGISTERED`), and counts as none: the duplicate's real one replaces it.

Field values: the merge copies the fields the admin picked (names, cell, address, birthdate, known traveler
number, passport, emergency contact, notes). The sign-in email is not one of them: it decides how the keeper
signs in, so it is changed on the profile, under the sign-in rule.

**Re-filing money** (owner decision 2026-12-19, option b): each live transaction gets a NEW row under the keeper with
the same id (a per-person id that ends in the duplicate's id, such as a lodging bill or a checkout bill, ends in the
keeper's instead, so the billers find it as the keeper's own; a keeper already holding that id refuses, except the
lodging bill of a stay the keeper sleeps in, which closes as above), type, date, amount, organization and store order;
its trip and event bindings move to the new key; a shared row's other members (each holds a row of its own, tied by the
group id) have the duplicate replaced by the keeper in their row's member list; then the old row is soft-deleted with a
note naming where it went. Nothing is destroyed, but this is the one place a money row changes owner. Processor
`payments` rows keep their payer id (they are the processor's record). The foot of the Activity step shows the keeper's
balance per organization after the merge; a credit (both paid for the same trip) is refunded or applied by staff on the
Payments page afterwards.

The merge refuses when the challenge word is wrong, when either person is gone, when anything still refuses, or
when the posted choices are not exactly the inventory's (a finding gone, or one with choices the admin never saw,
such as a payment recorded since the sheet opened): the sheet is drawn again with
the choices kept and the new line in it. It applies the choices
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

**Finishing one (owner decision 2026-12-26).** No lookup finds a soft-deleted row (`PersonDAO.getPerson` hides it,
and the cache and the search index drop it), so the removal and the merge could not open one at all. For a SITE
ADMIN only, `PersonRemovalCommands.leaving` falls back to the stored row (`DAO.getStoredPerson`, always read from the
table): `inventory`/`remove` finish the removal, and `mergeInventory`/`merge` take the record as the DUPLICATE. The
person who stays is always live. A site admin only, because such a row may no longer say which organizations it
was in, so nobody else's reach over it can be judged.

Nothing else needed changing, because the cascade never finds a person's data through the person: it walks every
trip of every organization for rosters, registrations, event sign-ups, rooms and privileges, and reads logins,
passkeys, person data and money by the person's id. Only the membership rows and the family come from the row
itself (`orgIds`, `familyId`), which an old row still holds when it has any. The login step is owner-checked, so an
address that now belongs to the live record's login is left alone.

The row then keeps who it was: its names become "Deleted (Ana)" and "Deleted (Silva)", everything else on it is
blanked, and the day it was deleted stands (`PersonCascade.scrubAndSoftDelete(person, oldRecord)`, `keptName`).
`runCascade` says which kind it is, read before any step touches the row: a family member's delete marks the row
deleted first and scrubs it afterwards, so the row itself cannot tell. Every other removal still ends as "Deleted
Account". The removal sheet says so for an old record (`profileWhyOld`, `fate.scrubOld`).

Once the cascade has been through a row it is closed for good (`PersonCascade.finished`: both names read as the
scrub leaves them): a finished old record is no longer an old record, exactly as someone a removal took away is
not. A merge posted twice finds nobody the second time, and what was kept under the record (its words, its money)
is not for a later merge to hand on. The orphan report reads the marked names as scrubbed.

**An address a live person holds now.** A soft delete frees the address, so the usual duplicate is a live record
with the SAME address, which two live people never have. `PersonCascade.ownAddress` answers the address only
while no other live person holds it; otherwise the reminders mailed to it, its delivery problem and the uploads
stamped with it are that person's and stay, the login is theirs by its owner check, and the sheet lists neither
the sign-in nor the delivery problem as going.

**Finishing all of them (owner decision 2026-12-30).** The owner looked through what the old records still held
and decided none of it is kept. `migrate/PersonFinishMigration` (its CLI `PersonFinishCli`, launched by the pages
repo's script) finishes them in one run, script-only and reachable from no page. Each record goes through
`PersonRemovalCommands.remove` as a site admin, exactly the page's "Finish the removal": the same checks, the same
cascade, one `PERSON_DELETE (admin)` audit row each, under the operator's own name (`--actor`, who must be a site
admin). Who that is is the owner's choice and nobody else's: the audit log will say that person removed the records.
Only that call is bound to the operator. Everything around it (the plan, each count before and after, the saved copy,
`verify`, `repair`) runs as the system actor, because those scans list every organization's trips and
`OrgSet.background()` hands a run bound to a person none, without an error. A run that sees no trip or no organization
stops before it does anything.
It CANNOT BE UNDONE: a finished record opens for nobody again. So what each record holds is saved to a file first,
in a folder that holds personal data and is deleted once the run is checked. Saved in full: the stored row, its person
data, its registrations, its event sign-ups and private notes. Saved as ids only (which trip, which organization):
rosters, director and facilitator roles, rooms, privileges, memberships, families, passkeys, other people's managed
lists. Not saved: the login (a password hash), passkey keys, the push-device row (tokens), sign-in tokens and the
mail-problem row.

- `plan` reads only and writes the plan the owner reads, never over an earlier one. One line per record whose removal
  is not finished: its id, the day it was deleted, and what still names it, store by store, as `PersonOrphanReport`
  counts it with loud whole-list reads. That is more than the removal's own inventory shows for a plain removal: a
  registration of ANY state and a private event note are listed, because the cascade deletes both, and the money a
  removal keeps is shown with its sum. It is not everything: the plan's header repeats the report's "Not checked"
  sentence (sign-in tokens, chat drafts, block lists, reminder rows, and what a removal keeps on purpose). Never a
  name or an address.
- `apply` finishes ONLY the records a saved plan lists as ready, in its order. The plan's line is the record's
  fingerprint: right before its removal the stored row is read again, and a record that is no old record any more (a
  live person above all) or whose line no longer reads as the plan's is left. A refusal or any error stops the run;
  every line is printed as it happens. A run again with the same plan passes over what is finished. The record a run
  FAILED on is the exception: it may be half done, so it no longer reads as its plan line and the same plan leaves
  it; once the cause is fixed it needs a new plan (which lists what is left) or its page. `--limit 1` first is how
  the rest is trusted.
- **A run reads every trip once, not once for each record** (owner decision 2026-12-30). The page's removal walks
  every trip several times, one question after another; from an operator's machine that is minutes for each record.
  So `apply` reads every trip with all it holds at its start (`PersonRemovalCommands.readEveryTrip`), finds each
  record's trips in that from memory (`tripsNaming`), and runs the removal inside `onTrips`, where the inventory and
  the cascade visit those trips and no other, each read again by its id. The owner's word stands behind the one
  read: nothing puts an old deleted record on another trip while a run goes. Only an admin's removal is ever
  narrowed, and only by this run: a page's removal, every merge and a self-service deletion walk every trip
  (`PersonCascade.tripsToSweep` against `everyTrip`).
- **Two checks stand under the search, and neither sees everything.** Before each removal the orphan report's own
  reading of every trip, made by other code, must name no trip the search missed, or nothing of that record is
  removed. The report reads the stores it counts; a trip that holds only a reminder row, a message waiting to be
  sent, a signed document or a reservation the person made for others is the search's word alone. When the run's
  removals are done, every record whose removal was started is looked at again over every trip, read anew: the
  report counts what its stores still hold, and the removal's own reading says whether a reminder row or a waiting
  message of theirs is left (`tripsOwing`). Only then is a record printed as FINISHED. A record that still holds
  something there is removed all the same: it is in no new plan and opens on no page, so its line says to clear
  the caches, run `verify` and `repair`, and leaves anything else to the owner. A chat draft and a read mark of
  somebody with no chat row live in the app's cache alone; a run from outside the app neither sees nor removes
  them, with or without the narrowing.
- **Whoever adds a per-trip step to the inventory or the cascade** adds what it reads to `PersonCascade.TripFacts`
  and its line to `names`, or a narrowed removal never visits a trip that holds only that.
  `PersonSweepTripsTest.everythingASweepReadsOfATripIsAccountedFor` fails on a store call about a trip, one of its
  events or one of its reservations that it does not know. It is a help, not a proof: it sees only calls made
  through the removal's own store handle (the chat commands and the scheduler use the store's singleton), and only
  calls that carry one of those ids.
- A record is LEFT, for its page, when one of the removal's checks refuses, when it has a profile picture, a chat
  seat, or any payment record, and when a family, a manager or an organization names it in a way the cascade would
  not reach (the cascade follows the person's own family id and organization list; finished, such a record would hold
  that row for good). A picture lives in the media bucket and in the running app's own index of it (`ProfilePhotos`);
  both commands require the bucket's key list, and one with no key is refused. The page's reads for a payment in
  flight and a chat seat answer "none" when the store fails, which here would close a record for good, so this run
  reads whole lists and leaves those records to the app.
- **The app's cache is the hazard.** This process is not the app: its writes never reach the shared cache. Until that
  is cleared the app shows the deleted rows, and a save of a trip writes every event of that trip back from the
  cached copies, a deleted private note or sign-up included, under a record that can no longer be opened. Going
  through `remove` does not prevent that from outside the app. So the launcher runs in a quiet window, refuses an
  apply without the means to clear the app's caches, clears them once before anything is removed (which proves the
  sign-in), works one record at a time with a clear after each, and then runs `verify`, which counts the finished
  records again in one scan and stops the run on anything that came back.
- **An open trip editor is not reached by a cache clear.** `TripEditDrafts` keeps a trip that is being edited in the
  app's memory for two hours after its last use, and Save writes all of that trip's events back. So one more `verify`
  is required after the run, once every trip editor is closed or more than two hours after the last record.
- `repair` is for what did come back: under the plan's FINISHED records, and no other, it removes event notes and
  sign-ups (the two things a stale save writes back), counted before and after, each changed event audited under the
  operator's name. An event is changed as the text it is stored as and written only while the row still holds what
  was read (`RawRows`, as the note repair does), so an edit saved in between is never lost; an event saved twice in
  between stops the run. Anything else a finished record holds again is said and left: a one-off change by hand that
  the owner decides on.

On the Person hub a site admin opens such a record by its id (`admin/adminManagePerson.jsf?id=...`; the orphan
report lists the ids): there is no hub to draw, only a card with "Merge into a live record" and "Finish the
removal". The merge sheet then shows the day it was deleted and offers no "Keep ... instead". Local mode seeds one
such person (`FakeData.OLD_DELETED_PERSON_ID`) and stores people rows in its in-memory table, so the row can be
read back.

## Tests

`PersonRemovalCommandsTest` (removal, every check, reach, merge with re-filing and bindings, `use`),
`PersonMergeTest` (family, organizations, rooms, chats, block lists, person data, the page bean),
`PersonMergeRulesTest` (the choices besides the defaults, beds and bills both hold, the manager seat, a failed write,
a re-run, album comments, your own record),
`PersonMergeItemsTest` (the items behind each count, and what an admin of limited reach is not shown),
`FamilyManagerHandOverTest` (who may pass a family's manager role on, in a merge and in Make manager),
`PersonRemovalPageTest` (the fields a merge offers, and what its buttons call a person),
`PersonOldDeleteTest` (a record the old trash icon deleted: merged, finished, refused to anyone but a site admin),
`PersonDataRegistryTest` (the ratchet), `AccountDeletionCommandsTest` (self-service, unchanged, plus the stores the
trip walk missed), `PersonSweepTripsTest` (a removal narrowed to the trips that hold something of the person), and
the pages repo's `PersonRemovePwIT`, `PersonMergePwIT` and `PersonOldDeletePwIT`.
