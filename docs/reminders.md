# Trip reminders and the Communications page

A trip's **Communications** page (`admin/reports/communications.jsf?trip=`, a card on the trip's Reports
dashboard) shows a facilitator everything the trip says to its travelers and when:

1. **Messages**: what the facilitator words, previews, tests and approves, each a row that opens onto the
   people it touches and where each person's copy stands ("Sent to 56 / 57 people").
2. **Sender**: the From and Reply-To those messages carry.
3. **Sent automatically**: the transactional email the trip already sends (read-only).
4. **Earlier sends**: sends that sit under no message any more (a deleted message, a date a message was moved
   from). Empty for most trips.

Issue: medjugorje#44. An organization's own messages (the "Can we help you?" email of medjugorje#125, and the
suggested messages its new trips start from) are on its Messages page: "Organization messages" below.

## The rule: nothing unapproved is ever sent

This is the reason the feature has the shape it has. A message a facilitator has not seen must never reach a
traveler, whether because it is wrong or simply because the facilitator did not know it was going out.

- A new trip has **no** scheduled messages. "Add suggested messages" adds them as **drafts**. A draft is never
  sent.
- Approving a message records `approvedBy`, `approvedAt` and an **approval hash** over the subject, body, push
  text, audience, schedule AND the date that schedule resolves to on the trip
  (`TripReminder.approvalHash`).
- The send gate is `TripReminder.isApprovedFor(trip)`: status `APPROVED` **and** the hash recomputed now equals
  the stored one. `ReminderSender.sendAll` checks it itself, so no caller can forget to.
- So an edit through any path stops the send without anyone resetting a status, and so does **moving the
  trip's start date or balance due date**: the message would go out on a day nobody approved. The page shows
  such a row as "Changed, approve again".
- Approve is tied to what was SHOWN: the review dialog carries the approval hash of the message it rendered,
  and `ReminderCommands.approve(tripId, id, shownHash)` refuses when the stored message no longer hashes to it
  (someone edited it, or the trip's date moved, while the dialog was open). There is no approve without a hash.
- Saving a message in the dialog always stores a draft (`ReminderCommands.save`). The name is the one field
  outside the hash: it is the facilitator's label and travelers never see it.
- The wording is a **snapshot on the trip**. Suggested messages COPY the organization's starter template; a
  later edit of that template never changes a trip's message.
- An approved message whose date passed unsent (beyond the one-day catch-up) is **Missed**. It is not sent
  late by itself; the facilitator may use Send now.
- A message with no date (below, "When a message goes") is approved as a RULE, once (owner, 2026-12-14): its
  hash holds the rule ("25 hours before their first flight") and not a date, so a flight that moves or a person
  who registers later needs no new approval. A dated message keeps the rule above, unchanged.
- On top of all that there is a site switch, `reminders.enabled`, which ships **off**
  (`KnownSettings.REMINDERS_ENABLED`). With it off nothing is sent on a schedule: not a dated message, not a
  flight message, not a triggered message with a wait. Send now still works, and so does a message sent
  **right away** when someone does something: it needs no schedule, so the switch is not about it (owner,
  2026-12-15), and the page never shows it as switched off.

## When a message goes

Three shapes, told apart by `TripReminder.Anchor`:

| Shape | Anchor | Goes to | When |
|-------|--------|---------|------|
| dated | `BALANCE_DUE_DATE`, `TRIP_START`, `TRIP_END`, `FIXED_DATE` | its audience, on one day | `offsetDays` from the anchor (or `fixedDate`), at `sendTime` in `zone` |
| per traveler | `FIRST_FLIGHT` | its audience, each at their own time | `offsetHours` or `offsetDays` before each traveler's first flight |
| triggered | `ACTION` + `action` | the one person something happened to | at once, or `offsetHours` / `offsetDays` later |

- **A dated message's time of day** is its own: `sendTime` in `zone`, the author's browser's zone when it was
  written (the page shows every time on the reader's own clock). A message stored before 2026-12 has neither
  and goes at `reminders.hour` in `reminders.zone`, exactly as before; its approval hash is byte for byte what
  it was (`TripReminderTest` pins two). The zone arrives from a browser, so it is input: one that is not a zone
  is replaced by the site's.
- **Flight times.** An event's start is a clock time with no zone. A flight's is read at its departure airport,
  in that airport's zone from the airport list (`docs/airports.md`, since 2026-12-16: a person chose it once,
  when the airport was added), else in a zone stored on the flight (`TripEvent.Detail.FROM_ZONE`, which the
  editor asked for directly before the list). There is no guessing: a flight with neither has no moment, and its
  travelers are listed under the message as "No flight time" instead of being written to hours early or late.
  `FlightTimes` is the one reading of this, asked by the sweep and by the page. A traveler's first flight is
  their earliest by its own clock; a first flight with no zone is never replaced by a later one that has one.
- **A flight message's window** opens at the flight plus the offset and stays open 24 hours
  (`FlightTimes.LATE_WINDOW`), never past the flight itself. A sweep inside the window sends; after it the
  traveler is "Missed" and only a facilitator sends. A flight that moves moves the send; one that moves after
  the send never sends again (the ledger slot is the traveler, not a date).
- **Triggered messages** answer `TripReminder.Action`: `REGISTERED` (a registration is submitted, by its form or
  at checkout) and `APPROVED` (a registration is approved). `TripTriggers.fire` is called where those happen
  (`RegistrationCommands.sendRegistrationMail` and `afterConfirmed`, `CheckoutCommands.finalizeParty`), runs on
  a background thread and never throws into the caller. A status set through the staff REST API does not fire
  it. Right away sends at once; a wait is ONE job of the generic scheduler per person and message
  (`reminder.triggered`, id `trip-message:<reminder>:<person>:<action>`, so firing twice schedules once). When
  the wait is over (`TripTriggers.sendWaiting`) the message goes only if the person still holds (nobody who
  canceled is written to), the switch is on and the message is still approved as it stands; otherwise a
  `MISSED` ledger row is written, so the page shows the person instead of silently skipping them. An offered
  action must have a tested hook: payment received or failed and document signed are not offered yet.

## Model and storage

`trip_reminders` (PK `tripId`, SK `sk`), one partition per trip, **uncached** (`ReminderDAO`: the plan decides
whether mail may go out, so a stale approval must never be read). The one thing the cache is told is that a
trip has nothing to send, for the sweep alone ("The sweep's reads", under Deploying):

| Item | `sk` | What |
|------|------|------|
| `TripReminderPlan` | `PLAN` | The trip's `TripReminder`s inline, plus `mailFrom` and `replyTo`. One versioned conditional put per save (the `BudgetDAO` shape): a lost race is refused as "saved by someone else". |
| `ReminderSend` | `SEND#<reminderId>#<slot>#<personId>` | One row per traveler, reminder and slot. Written with `attribute_not_exists` BEFORE the mail goes out. |

The slot is the send date for a dated message (so the key of every row stored before 2026-12 is unchanged),
`each` for a flight message (`ReminderSend.EACH`: once per traveler, whenever their flight is) and the action's
name for a triggered one.

The `ReminderSend` row does two jobs. It is the **claim** that makes a send happen at most once across servers,
restarts, and a Send now racing the scheduler; and, read back, it is what the page lists under a message. It
captures the reminder's name, the subject and the address, so it reads correctly after an edit or a delete. A
run that matched nobody leaves one row with no traveler (`Outcome.NOBODY`), so an on-time run with an empty
audience is "Sent to 0 people", not "Missed".

Outcomes: `CLAIMED` (being sent, or a send that died mid-way), `SENT`, `FAILED`, `NO_ADDRESS`, `NOBODY`, and two
that are OPEN (`Outcome.isOpen`), meaning a send by hand may take the row over: `MISSED` (a waiting send whose
time came while it could not go) and `CLEARED` (a failed send a facilitator released). A take-over is a
conditional put on the row's exact stored content (`ReminderDAO.takeOverSend`), so two clicks, or a click racing
a sweep, still send once. A row is never deleted to be sent again.

A trip delete removes the whole partition (`TripDeleteCommands`). An ACCOUNT deletion keeps the rows (so "this
reminder already ran" still holds) but erases the person from them: `DAO.scrubReminderSends` rewrites their rows
with the name "Deleted Account" and no address, and blanks the address on any row that mailed theirs (a family
manager's address sits on a dependent's row). `AccountDeletionCommands.leaveTrips` calls it for every trip.

`TripReminder`: `kind` (`BALANCE_DUE`, `WAIVER_UNSIGNED`, `PASSPORT`, `COUNTDOWN`, `CUSTOM`), `anchor` +
`offsetDays` / `offsetHours` (negative = before) or `fixedDate`, `sendTime` and `zone`, `action`, `audience`,
`subject`, `body` (cleaned HTML), `pushText` (blank = email only), and the approval fields. A built-in kind
FIXES its audience (the constructor enforces it); only `CUSTOM` chooses one, and only `CUSTOM` can be triggered
(a triggered message goes to one person, not to an audience). A dated reminder whose anchor date is missing on
the trip (no balance due date, no start date) has no send date and can be neither approved nor sent. A send
date later than `TripReminder.MAX_DAYS_AFTER_END` (365) days after the trip ends is refused at save and at
approve: the sweep reads trips that ended within that window, so a later date would be approved and never
reached. The fields added in 2026-12 are declared LAST, in the constructor's order: Lombok's `@With` calls the
all-args constructor by field order.

## Who receives a message

`ReminderRecipients.targets(trip, reminder, today)` is the ONE implementation, asked by the page's review
dialog, by the preview, and by the send, so the list a facilitator looked at is produced by the code that
mails it. The audience is evaluated **on the day it is asked**, never frozen at approval: someone who paid
yesterday is not reminded today. Every read is fresh (`Cached.NO`).

| Audience | Who |
|----------|-----|
| `ALL_CONFIRMED` | every CONFIRMED registration |
| `WITH_BALANCE` | CONFIRMED and `CheckinCommands.balanceOf(trip, person).dueCents() > 0` (the trip ledger, never the person's whole ledger) |
| `UNSIGNED_DOCUMENTS` | CONFIRMED and `WaiverCommands.pendingFor` is not empty |
| `PASSPORT_ISSUE` | CONFIRMED and no passport on file, no expiration date, or one expiring less than 6 months after the trip ends |
| `PENDING` | registrations awaiting approval |

A traveler with no usable address is reached through `PersonCommands.mailableManagers` (their family
managers): the message greets the manager (`{{firstName}}`) and names the traveler (`{{travelerName}}`). With
no manager either, the send is recorded as "No email address".

### What a viewer of the page may see

Being let into the page (below, "Access") is not being shown everything. Owner decision 2026-11-15: redact
only the values a viewer may not see, and keep the rest of the message as it is. `ReminderGate.sight(tripId)`
answers per caller, by the rules the rest of the site already keeps:

| Value | Shown to | Otherwise |
|-------|----------|-----------|
| an amount owed (`{{balanceDue}}`, "Owes $250.00") | whoever may see the trip's money (`TripFinanceGate.canView`) | "(amount not shown)", reason "Owes a balance" |
| a passport fact (`{{passportIssue}}`) | a site admin or the trip's `tripMgr` (`AccessLevel.TRIP_ADMIN`) | "(passport details not shown)", reason "Passport needs attention" |
| an email address (recipient list, sent history) | the same trip-admin rule | "(address not shown)" |

`Target.seenBy(sight)` applies it, and only to what is SHOWN: the review dialog, the preview and the test email
(which carries exactly what its sender was shown). The real send always uses the real values. Words that imply
a balance or a passport problem are deliberately kept: that a traveler is in the audience is what the page is
for. The approval hash is the same whoever looks, so what is approved does not depend on the viewer.

There is no email opt-out on `Person` today; these are operational messages about a trip the person is on.
Push honors the person's own push settings.

## Wording

`ReminderText` holds the `{{token}}` vocabulary, the unknown-token check and the substitution (the engine, `TokenText`,
is shared with the mail merge's `MergeText` since 2026-11, when the merge stopped using EL). It is Java-only
substitution with no EL, like the managed MAIL templates, so a facilitator's text can never evaluate anything and it
renders on the scheduler's thread. A message with an unknown token is refused at save. The body is HTML-escaped per
value (`render`); the subject and the push text are plain text (`renderPlain`).

The mail merge's body (`MailMerge`) goes through the same cleaner since 2026-11-23 (until then it was mailed as
typed): one allowlist for everything the site mails, so a scheduled message and a merge carry the same things, and
what the merge leaves out is said on its preview (`feedback.mailMerge.formattingRemoved`) and again, in the past
tense, on its send (`feedback.mailMerge.formattingRemovedSent`); its fields are checked on the cleaned body, the one
that is filled, never on the text as typed (cleaning can join a field split by a comment or an unlisted tag); a body
over the scheduled message's raw limit, or a paste too large to read, is refused there too.

The body is cleaned by `RichTextHtml.clean`, an ALLOWLIST: a facilitator (who may hold no privilege) writes it, and
it is rendered unescaped to every reviewer, admins included, and mailed to travelers. Only the tags the editor
writes are kept, each rebuilt with no attributes except a link's checked address (`http://`, `https://`, `mailto:`,
`tel:`, `sms:` or exactly one `{{...Link}}` placeholder; since 2026-11-23 a mail address holding any other brace is
refused, since fields are filled into addresses too and a field inside an image's address would send each
recipient's value to its host; a stored message that loses such a link says so when it is opened, and its send logs
it), a list item's `data-list` kind, the few Quill layout classes that rows Quill wrote still hold (never
`ql-hidden` or `ql-clipboard`, which Quill's stylesheet hides: the reviewer's page has that stylesheet and a mail
client does not), and since 2026-11-23 (the owner's call: mail keeps what mail clients show and the mail editors
offer, so a scheduled message carries what a mail merge does) a style only as a plain color, background color, size,
weight, alignment, indent or width, a table (rows, cells, a cell's span), and an image by `http(s)://` address with
at most its alt text and size. An image in mail is fetched by each reader's mail client, so its sender could see who
opened the message; the owner accepted that. A video, a frame and every unknown tag are dropped, and the page's
toolbar offers only what is kept. A paste can still bring something the cleaner refuses (a scheme-less `example.com`
leaves an `<a>` that goes nowhere), so the save still stores the draft but then warns
`feedback.reminderCommands.formattingRemoved`, which names what mail cannot carry from `cannotCarry` (the list is not
copied here, so it cannot drift). The cleaner itself reports the drop
(`RichTextHtml.cleanNoting`, the same single pass that produces the stored body, noting each tag, style, class or
address it refuses); a string comparison would fire on every body, since cleaning always rewrites a link's
`rel`/`target`, escapes and trims.
A remote image is kept, but a
pasted image whose tag runs past `MAX_TAG` (any data address of real size) is refused outright: the cleaner could
only write it out as that much visible text (`RichTextHtml.hasUnreadableTag`; "Something pasted into this message
(usually an image) is too large to send").
Quill 2 (the editor before 2026-11-23, whose rows are stored) wrote every list as `<ol>` and marked bullets with
`data-list`; the cleaner writes a bullet list as `<ul>` so a mail client shows bullets.

It runs when a message is saved and again at EVERY place the stored body is written out: the editor
(`formFor`), `ReminderText.renderBody` (the clean-then-merge helper behind the preview and the test email), and
the send, which cleans the body once in `ReminderSender.sendAll` and merges it per traveler with
`ReminderText.render`. The raw body is refused above `MAX_RAW_BODY` before it is cleaned, and a save is refused
when any tag runs past `RichTextHtml.MAX_TAG` (a link's, an address of about 1,950 characters or more, gets its own
message): the cleaner would otherwise write that tag out as visible text. "Add suggested messages" never copies
such a tag either: an org starter template holding one falls back to the built-in text. Never clean this body with
a blocklist: the waiver's former one (removed 2026-11-23) passed three bodies unchanged in the first review
(`RichTextHtmlTest` pins them). A blank body is refused by the check the mail merge shares
(`ReminderCommands.mailable`, the one sequence a scheduled message, the mail merge and the REST send all run): a
body that was only a video cleans to nothing; a picture alone is a message. Each warning that the cleaner dropped
something names what mail cannot carry from ONE key, `feedback.reminderCommands.cannotCarry`, so a new cleaner rule
is named everywhere at once.

The automatic mails' preview on the Communications page shows each managed MAIL template through
`RichTextHtml.cleanTemplatePreview`: mail's list, plus a link or image whose address is one whole field
(`{{tripUrl}}`), which the real send fills and the preview does not.

Tokens: `firstName`, `travelerName`, `tripTitle`, `tripDates`, `daysUntilDeparture`, `balanceDue`,
`balanceDueOn`, `documentList`, `passportIssue`, `orgName`, `tripLink`, `paymentLink`, `documentsLink`,
`itineraryLink`, `profileLink`. Links are built on the trip's owning organization's site (`SiteUrls`).
`tripDates` and `balanceDueOn` are written in the trip's language, the one its messages are written in
(`Formats.dateSpan` / `Formats.date`; a one-day trip names its day once); `passportIssue` is still an English
sentence.

The four starter texts (`content/ReminderDefaults`) are also MAIL starter templates (`reminder-balance-due`,
`reminder-waiver`, `reminder-passport`, `reminder-countdown`), so an organization can reword its own starting
text on the Templates page. A trip copies the org's copy when it is installed and uses only known tokens, else
the built-in text, so "Add suggested messages" works before `install-starter-templates.sh` has been rerun.

## Sending

`ReminderSender.sendAll(trip, plan, reminder, sendDate, today, manual, who)` is the single path to a mailbox:

1. refuse unless `isApprovedFor(trip)` and `sendDate` is the reminder's own send date;
2. refuse without a From (`effectiveFrom`: the plan's own while the trip's organization may still send from
   it, else what the trip's payment mail inherits);
3. per traveler, under a semaphore of 8 inside a `StructuredTaskScope` (the mail merge's shape): **claim**,
   then mail each addressee, then push when the reminder has push text, then record the outcome.

`sendAll` is the dated message's entry; `sendEach` (the travelers whose own moment has come) and `sendToOne`
(one person: a triggered message, or a facilitator's send to one traveler) are the other two, over the same
claim-then-mail path.

A failed send stays recorded as failed. It is never retried silently: missing a reminder beats sending it
twice. The facilitator sees it under the message ("Needs attention") and may "Allow resend", which marks that
one row `CLEARED` (the person stays listed, as "Not sent"); "Send now" beside their name, or the message's
"Send to anyone missed", then takes the row over. A run in which every send failed shows as "Failed", not
"Sent".

**Resend** (owner, 2026-12-15): a person who already has a message may be sent it again, one person at a time,
from their line under the message, after a confirmation that names them. It is the one deliberate exception to
"at most once": a take-over of their `SENT` row, marked `again`, audited as a second copy. It is offered only
while the message is approved as it stands, never happens by itself, and "Sent to x / y" still counts the
person once.

`reminder/ReminderSweep` is a recurring job of the generic scheduler (`docs/scheduler.md`, required reading
before touching it), every quarter of an hour: the scheduler owns the timer, the retry after a failure and the
give-up, and binds the system identity; this class owns what one sweep sends. "Now" is when the occurrence was
SCHEDULED (`job.getRunAt()`), never when an attempt starts, so a retry is the same occurrence. A failed sweep
RELEASES its lock before it rethrows, or the retry would be turned away by the sweep's own lock; and a lock
refused by a cache that cannot even store a value means the cache is down, not that someone holds the sweep, so
it goes ahead. It is registered in `ChatLifecycleListener` (the listener order lives in the deployed
`web.xml`). The scheduler's delivery is at-least-once, so "once" is still this feature's own: the DynamoDB
ledger. The cache lock only saves a second runner the same reads, and a cache that grants every lock
(`NoopCacheClient`) still sends once.

What one sweep sends:

- **A dated message** whose moment has come and whose date is not more than one day behind
  (`ReminderClock.CATCH_UP_DAYS`), when the moment falls in this occurrence's own quarter hour (on time: a retry
  of the occurrence finishes a half-sent message) or when its date never ran at all (no ledger row: the ticker
  was down, or the message was approved late). Once a date has run, a later occurrence sends nothing: it would
  mail people who joined the audience since, late and unannounced. The scheduler skips occurrences it missed
  rather than replaying them, which is why "never ran" is the catch-up rule and not a count of sweeps.
- **A flight message** to each traveler whose window is open and who has no ledger row. A trip none of whose
  flights is near is not read past its (cached) events.

`ReminderClock` is the one reading of the site's hour and zone, of a dated message's moment and of "past
catching up", shared by the sweep and the page; a bad setting falls back to its default.

Push: kind `trip.reminder` (`PushPayload.KIND_TRIP_REMINDER`), through `PushNotifications.tripReminder` and
`PushSender.sendAlert` (so `push.enabled`, the person's switch and quiet hours all apply). A balance reminder
opens the trip's payments (`unitetrip://trip/<id>/payments`), every other kind the trip
(`unitetrip://trip/<id>`).

## Access

`ReminderGate.canManage`: a site admin, an admin of the trip's organization (`OrgCommands.canManageOrg`),
`tripMgr@trip`, or a person in `Trip.facilitatorIds`. One rule for seeing, writing, approving and sending:
whoever can see what goes out is whoever answers for it, so there is no read-only tier. Finance roles do not
get in. The Reports tab and the dashboard's admission union both include it, so a facilitator who holds no
privilege still reaches the card. Every change and every send is audited (`AuditAction.REMINDER`).

## The page

`#{reminder}` is `ReminderCommands`. The page follows `budget.xhtml`: the trip id pinned in the view, the
request's reading of the trip in `requestScope` (`reminder.board(tripId)`, a `ReminderBoard`) rebuilt every
request and after every write, row commands carrying their id in an `f:param`, and the message dialog's scalar
form (`ReminderViews.Form`) in the view with refusals shown inside the dialog.

**Messages** is one table in two groups, "Each person at their own time" (flight and triggered messages) and
"Everyone on one day". A click anywhere on a row opens it onto its people; the ids of the open rows are a
string in the view (`viewScope.cmOpen`), so the people exist again when a click under one is decoded. A row's
status column says "Sent to x / y people". The people of a message (`ReminderBoard.people`) are worked out only
when the page asks, once per message and one roster per audience per request, from CACHED reads
(`ReminderRecipients.audienceShown`): they are for showing, and the send always decides again, fresh. A dated
message that has run is counted from the ledger alone, so someone who joined the audience afterwards is not
listed as owed a copy; before that it is today's audience. Each person's line has at most one button (Resend,
Allow resend, or Send now), decided at render and checked again by the bean (`ReminderCommands.personAction`).
A long list shows its first people until "Show all"; the groups (All, Needs attention, Still to come, ...)
filter in the browser.

With scheduled sending off, a message that waits (a dated one that has not gone, a flight message, a triggered
one with a wait) is shown "Switched off", with "Would send:" before its time and "Sending is off" for its
people. It stays fully editable and approvable. A right-away message is never shown that way.

The **message dialog**'s "Sends" is the trip's own line: the trip's dates, its other messages, and this
message's day, which can be dragged, pressed onto the line, typed in the Day box or stepped a day at a time.
All of those are ONE choice (`dayChosen` / `dayPicked`): the day is tied to the closest trip date, so the
message keeps moving with the trip, and "Keep it tied to" changes what it is counted from without moving it.
The Day box wins over the stored fields at save (`dayProblem`). Two lanes under the line move the message off
the calendar: "Around each traveler's flight" and "When someone does something" (custom messages only).
`resources/trip-js/commMessages.js` draws the line and fills a new message's zone from the browser; without it
the Day box does everything.

The **review dialog** is where approval happens: it shows the message as one real recipient would read it
(the first person it would go to today; sample values when nobody would), the app notification text, and the
names it would go to today with the reason each is in the audience. "Send test email" mails that rendering to
an address the facilitator types (prefilled with their own, editable); a test writes nothing to the ledger
and approves nothing, goes through `ReminderSender`'s mail seam, and is capped at 20 per person per hour so the
button is not a way to mail strangers from the organization's address.

"Sent automatically" lists registration received, registration approved, checkout confirmation (when the
trip takes checkout) and the payment confirmation, payment failed and bank verification mail (when the trip is
payable), in the order the mail catalog (`mail/MailCatalog`, `docs/content-templates.md`) declares them, each
with the wording in force for the trip's organization, placeholders left as written. They stay automatic: each
is a reply to something the traveler just did.

## Organization messages

An organization's **Messages** page (`admin/orgMessages.jsf?orgId=`, a card on the organization hub, `#{orgMessages}`
= `action/OrgMessageCommands`) holds two things. Its gate is the organization's own admins
(`OrgCommands.canManageOrg`): whoever answers for what the organization mails decides both.

**The "Can we help you?" email** (medjugorje#125, owner decisions 2026-12-16). ONE per organization
(`model/OrgOutreach`): a wait (1 to 90 days after joining), a subject and a body. It goes once to a person who:

- joined the organization (`org_members.joined`, read as UTC) AFTER the email was approved: approving never mails
  a backlog of old members (owner). Re-approving after an edit moves that moment to the new approval;
- is due: their day (joined plus the wait) has come and is less than `OrgOutreachSender.CATCH_UP` (2 days) old. A
  day the sweep never reached in that window is not mailed late, and nothing is recorded for it;
- holds no registration (pending or confirmed) on any of the organization's trips the sweep reads (current, or
  ended within `ReminderSweep.ENDED_WITHIN_DAYS`), and is not a family manager whose member holds one;
- has an address of their own (a created family member with no login has none, so never gets it), and
- has not stopped these emails.

It keeps the trip messages' rule. Save stores a DRAFT. Approve covers what the review dialog showed: the button
carries the stored email's `approvalHash` (the wait and the words), and an email changed since is refused. The
sender (`action/OrgOutreachSender`) asks the approval and the From again itself. It is sent from the
organization's own address (`OrgSendingAddress.sendingAddress`); an organization with none can neither approve
nor send. The words come from their own small vocabulary (`OrgOutreachSender.TOKENS`: first name, name,
organization, a link to its site); trip words are refused at save. The test goes to the admin's OWN address only,
never a typed one, and writes no ledger row.

It rides the trip-message sweep: the same quarter hours, the same `reminders.enabled` switch, the same trip read
(`ReminderSweep.sweepAt` hands its trips to `OrgOutreachSender.sweep`). "Once per person per organization" is
the same write-once ledger: a `ReminderSend` row in the ORGANIZATION's partition (below), under the fixed reminder
id `outreach`, so a deleted and rewritten email still never mails anyone twice.

**Stopping it.** Under every email the sender adds a line the author cannot remove: "You are getting this email
because you joined ...", with a "Stop these emails" link to `/account/stopEmails.jsf?org=&p=&c=`. The code is a random
one per person and organization, written (`OutreachStop`, never replaced) just before their first email, so the link
needs no signing key. The page is anonymous and stateless and only ASKS (a mail scanner that opens every link stops
nothing); its button posts straight to the `/outreach-stop` servlet (`web/OutreachStopServlet`, `formaction`, never a
JSF postback, which would make a session), which stops when the code matches and redirects to a constant address,
`done=1` or `bad=1` (no request value, so the "done" page names no organization). A stop is for that organization's
outreach only: trip messages and account mail are unaffected. There is no `List-Unsubscribe` header: the send path has
no raw headers today.

**Suggested messages for new trips.** The organization's own list of what "Add suggested messages" puts on its
trips (as drafts, as before). Stored as a `TripReminderPlan` in the organization's partition: drafts that are
never sent from there. While the list is empty, new trips get the built-in six (`ReminderDefaults.SUGGESTIONS`);
"Change these" copies those in to edit. A suggestion counts days before or after the trip start, the trip end or
the balance due date (no fixed date, no flight, no action). A built-in kind saved with no subject and no body
takes its kind's starter template in the TRIP's language at copy time (`ReminderCommands.addSuggested`,
`OrgMessageCommands.usesStandardWording`), so one list serves trips in every language; one with words of its own
is copied as written.

**Storage.** An organization's partition of `trip_reminders` is `org:<orgId>` (`TripReminderPlan.orgKey`; a trip
id is a UUID, so the two never meet): `PLAN` (the suggested list), `OUTREACH` (the email, a versioned put
answering false on a lost race), `SEND#outreach#each#<personId>` (the ledger) and `STOP#<personId>`. The sweep
never reads it as a trip: trips are listed through the trip index, never by scanning this table. An account
deletion (`PersonCascade.leaveOutreach`) scrubs the person's ledger rows in EVERY organization's partition and
deletes their stop rows there: not only the organizations they still belong to, since one they were removed from
still holds the row it mailed them.

## Deploying

- The `trip_reminders` table is in the CDK (`TripApp`); `cdk deploy` is owner-run, and PITR is enabled by
  hand after the first deploy. The sweep and the waiting sends also need the scheduler's `scheduled_jobs`
  table (`docs/scheduler.md`, "Deploying").
- The sweep's one row is `recurring:reminder.sweep`; a waiting triggered send is a `reminder.triggered` row
  owned by its trip (`trip:<id>`).
- The ticker never touches a job whose type its own task has no handler for (`JobTicker`). So the row of the
  daily run this replaced (`recurring:reminder.daily`) is simply left: it is not run, not failed and, never
  finishing, never expires. It is harmless and may be deleted by hand once the old task is gone. The same rule
  is why a task still on the old image leaves the sweep's and the waiting sends' rows alone during a deploy.
- A message's new fields and the two new ledger outcomes are read by the new code only: during a blue/green
  deploy, do not create a flight or triggered message until the old task is gone.
- **Roll forward only, once a new row exists (2026-12).** The build before this one cannot read the new
  `Anchor` values (`FIRST_FLIGHT`, `ACTION`) inside a trip's PLAN row, nor the new outcomes (`MISSED`,
  `CLEARED`) in its SEND rows, and an unreadable row reads as no row. Rolled back after a flight or triggered
  message was saved, that trip shows no messages at all and none of its dated messages is sent; every dated
  message saved with its own time and zone hashes differently there and reads "Changed, approve again". No error
  says why. Fix forward instead. The next time a stored enum grows, ship enum-tolerant reading one release
  ahead.
- **The sweep's reads.** Every quarter hour the sweep asks for the plan of every trip that ended within
  `ENDED_WITHIN_DAYS`. Until 2026-12-24 each was a read of the table: about 29,000 one-item reads a day for 300
  such trips, a few cents a month, accepted on 2026-12-15 and then fixed at the owner's word. Now a trip found
  with NOTHING to send (no row, or a row with no message) is remembered in the cache for an hour
  (`ReminderDAO.getPlanToSend`, key `t1:reminder:noplan:<tripId>`), so it costs one cache read a quarter hour
  and one table read an hour. Only that answer is remembered: a plan that holds a message is read from the
  table every time, drafts and approvals included, and every other reader (the page, a send by hand, a waiting
  send) still reads the row.
  - A save writes its own value OVER the remembered one (`savePlan`, the only writer of the row), and the sweep
    writes "nothing" only where the key is absent, so an answer read just before a save cannot land after it. A
    message saved after its trip was found empty is sent by the next sweep.
  - The hour is the backstop for a save that could not say so: the cache refused that one write, or a task of
    the release before this one made the save during the deploy that brings this in. Such a message is first
    seen up to an hour late, inside a dated message's one day of catch-up and a flight message's 24-hour
    window: late, never lost. A cache that is down or remembers nothing means every read goes to the table.
  - A row written around `ReminderDAO.savePlan` (a script, a restore) is not seen for up to that hour either;
    clear the caches after one (`docs/caching.md`, "Invalidating from a script").
- Rerun `install-starter-templates.sh` to install the four starter texts (optional, see above).
- Turn on `reminders.enabled` under Settings, "Scheduled trip messages", when ready.

## Tests

`TripReminderTest` (the approval rule, and that a stored message's hash never changes), `ReminderDAOTest`,
`ReminderTextTest`, `ReminderCommandsTest` (gate, drafts, audiences, sending and the ledger, against the
in-memory store with a fixed clock), `ReminderBoardTest` (the rows, the people under them, the per-person
sends, the dialog's day), `ReminderSweepTest` (each kind fires once on its date, a draft never fires, two
servers send once, catch-up, a message's own time and zone, flights), `TripTriggersTest` (right away with the
switch off, waits, missed), `FlightTimesTest`, and the browser test `CommunicationsPwIT` in the medjugorje
repo. Organization messages: `OrgOutreachTest`, `OrgOutreachSenderTest` (who is due, once, who is kept out, the
stop link), `OrgMessageCommandsTest` (the gate, draft, approve-what-was-shown, the suggested list and its copy
onto a trip), `ReminderDAOOrgTest`, `OutreachStopServletTest`, the outreach case of `ReminderSweepTest`, and the
browser test `OrgMessagesPwIT`.
