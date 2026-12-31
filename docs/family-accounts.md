# Family accounts

One login owning several full `Person` profiles (passport and all), registered and managed together.
Read this before touching `FamilyCommands`, `Person.managedUsers`, `SupportChatCommands`, the acting-for
subject resolution, the registration party flow, or MAIL templates.

## The model

- **The `family` DynamoDB row is the source of truth**: `Family` = `{id, memberIds, managerIds,
  createdBy, created, version}` as `content` JSON, plus a TOP-LEVEL `version` (N) attribute.
  `FamilyDAO.saveFamily` is an optimistic conditional put (version 0 may only CREATE via
  `attribute_not_exists`; otherwise `#v = :expected`, always expression-aliased). A lost race throws
  `ConditionalCheckFailedException` -- surfaced as "family changed, retry", never retried silently,
  because the caller's deltas were computed against the losing row.
- **`Person.familyId`** (nullable) is the reverse edge -- there is deliberately no scan path and no GSI.
  One person, one family, by construction. It is the ONLY Person field added by this feature, and it is
  setter-populated (the `@Builder` sits on the 17-arg constructor precisely so new fields don't churn
  every caller).
- **`Person.managedUsers` stays the site-wide authorization primitive** (`canAccessUserId`, page auth,
  REST `AccessLevel.MANAGER`). `FamilyCommands` DERIVES each manager's list from the family row with
  surgical deltas -- add/remove specific ids, never wholesale replacement -- so admin-granted visibility
  outside any family survives every family operation (a property test pins this).
  Known accepted collision: revoking a manager removes exactly the family-member ids, which also
  removes an admin grant for a person who later JOINED the family (rare, admin-repairable,
  `family-consistency-check.sh` flags it).

## FamilyCommands (`#{family}`) -- the security boundary

Self-service is **create-and-link only**: `createFamilyMember` builds the new Person itself, so a
non-admin can never link an id they did not just create. Linking an EXISTING person (spouse with their
own login) is `adminLink`, on the Manage People page (the Person-2 compare column, or its "Link Family
Member" search dialog). Admin family operations are gated per SUBJECT since the org migration (2026-08):
`requirePeopleAdminFor` asks `OrgCommands.canAdminPerson` -- site admin, or `peopleAdmin` scoped to an org
the subject belongs to. That profile reach is enough to UNLINK someone or resync a family, which hand
nobody to anybody.

**`adminLink` takes the sign-in rule, not profile reach (2026-11-12).** A link hands people to managers: a
person linked as manager gains every member, and every manager gains the newcomer, whichever way the link
runs. A manager acts for their members everywhere and may set a member's first email address, which decides
who signs in as them. Profile reach follows membership, and an organization can impose membership (an address
its admin adds, a registration for one of its trips), so on that footing one tenant's people admin could link
themselves in as the manager of another tenant's family, or pull another tenant's person into their own.
`adminLink` therefore asks `OrgCommands.canChangeSignInOf` (`docs/org-admin.md`, "Changing how someone signs
in") over BOTH ends **and over every member already in the anchor's family**: a site admin, or an admin who is
also the People Admin of EVERY organization each of them belongs to (People Admin alone links nobody: its holder
can add any account to the organization). The check runs before the family is created or anything is written.
Everything is audited (`AuditAction.FAMILY`).

**A manager role given by an admin outside `adminLink` takes the same rule.** Two more admin paths make someone
the manager of people they did not create: a merge that passes the duplicate's manager role to the person who stays,
and Make manager in the removal drawer (`docs/person-delete.md`, "Who may pass a family's manager role on"). Both
ask `PersonRemovalCommands.callerMayHand`: a site admin, or `canChangeSignInOf` over everyone the new manager comes
to manage. A merge whose keeper joins the duplicate's family hands the keeper to the managers who stay,
so it asks the same rule over the keeper (`docs/person-delete.md`, "Who may put the keeper in a family").

Write order everywhere: person row that must exist → versioned family put → derived `managedUsers`
sync computed from the IN-MEMORY objects just saved (a re-read can be stale in production) → audit.
`resyncFamily` is the idempotent repair: back-pointers + missing manager entries, ADDITIVE-only.

Guard rails:
- `family.maxMembers` (KnownSettings, default 10) caps size; at the limit the family page offers a
  support request instead.
- **A created member joins every organization the anchor belongs to** (`OrgCommands.addCreatedFamilyMember`,
  2026-10-10): a person in no org is invisible to org-scoped reads and `TripsResource.applyPeople`
  silently drops them from a roster, which is how a family-created child could never be seated on a trip.
  The gate is "the anchor is a member of that org"; nobody's existing access moves. Linking an EXISTING
  person (`adminLink`) never changes their orgs.
- **A manager must have their own VALID email** (`EmailAddresses.isValid`, not merely non-blank) --
  managers sign in themselves, and `foo` in an email field is a filled-in field with no mailbox behind
  it. Enforced at all three grant sites (`createFamilyMember`, `setManager`, `adminLink`) with a faces
  message; the family page's action buttons redirect only on success so the refusal actually renders,
  and the add dialog pre-checks the same rule client-side (see below). Legacy data can still hold a
  no-email manager (an email removed after the grant); the unlink rules and the consistency script
  cover that.
- **Sex AND birthdate are required** wherever a person is created (`createFamilyMember`, the add
  dialog, the create-account page) -- passports, rooming, insurance, and age-based pricing need them,
  and a profile created without them just becomes a follow-up later. Existing rows are NOT
  retro-forced. A future birthdate is refused as a typo.
- **Birthdates are typed, not picked**: every birthdate input is a `p:inputMask` (`99-99-9999`,
  MM-DD-YYYY) -- `p:calendar`'s month/year navigator dropdowns only move the calendar view (the input
  text never changes until a day is clicked, which reads as broken), and paging back decades is worse
  than typing 8 digits. Webtests must `pressSequentially` digits into masked fields, never `fill`.
- **Save returns to the linking page**: `person.xhtml` captures `tripUtil.refererPath()` (validated
  same-site path; login pages and the profile page itself are never return targets) on first render,
  and Save redirects there with the saved banner (`tripUtil.withInfo`) -- the fix-missing-info round
  trip from the family page comes back to the family page. No usable referer ⇒ the old
  `/account.jsf` fallback.
- **The profile's Family fieldset** lists the household (name, manager chip, per-member Profile and
  Balance links, up to 5 recent trips via `trip.recentTripsFor`) with a "Manage Family" button --
  rendered for anyone who can view the profile (the page is already auth-gated), the button only for
  viewers IN that family (family.jsf is viewer-scoped), the adminManagePerson link only for admins.
- **The add dialog validates twice on purpose**: `tripCheckAddMember()` (family.xhtml) catches the
  mistakes the browser can see -- required fields, email shape, manager-needs-an-address -- with no round
  trip, and the command re-checks every one of them. The button's ajax MUST render something
  (`update=":form:growl"`): `update="@none"` makes PrimeFaces skip the render phase entirely, growl's
  `autoUpdate` included, so a server-only refusal (a duplicate address) looks like a dead button.
- Managers may DELETE only a member with zero trips (`DAO.listTripsForPerson` over the member's own orgs --
  the registration proxy) and
  zero transactions (soft-deleted ones count). Anything with history needs an admin **unlink**
  (Manage People, type-"remove" challenge validated server-side), blocked when the remaining family
  would keep no manager (2+ members) or no member with a valid email.
- **The delete never reaches somebody with an account of their own** (2026-11-12): a member who has a
  login row of their own (`PassCommands.storedLoginOf`), co-manager or not, is refused with
  `HAS_OWN_ACCOUNT` for managers and site admins alike, and goes to the same admin unlink. The login is
  the test, not the manager flag: a co-manager added with a mistyped address has never signed in, and the
  manager who added them can still take that back. The delete
  exists for a member created by mistake; without this rule one co-manager could delete the other (a
  spouse who signed up and was linked in by an admin, with no trip yet), and that person's own account
  stopped resolving. A member who was given an address but never signed in has no login and stays
  deletable. `deleteBlockReason` carries all three reasons, and the family page and the REST family
  resource both hide Delete on it, so the button and the write cannot disagree.
- **Person-delete is family-aware**: the Manage People delete runs `adminUnlink` first -- a deleted
  person still listed in `memberIds` renders blank everywhere.
- Null emails are legitimate (members without logins); a NON-blank email must be unique across people,
  enforced in `PersonCommands.savePerson` (every writer funnels through it) and answered as 409 by the
  REST people endpoints. Clean existing duplicates first (`report-duplicate-emails.sh`) -- the
  email-index `.findFirst()` makes ownership arbitrary until then.
- **Adding a missing address**: `account/person.xhtml` makes the email field editable only while it is
  EMPTY (changing an existing one renames the sign-in credentials with it -- that stays with an admin).
  The same rule is enforced on the save since 2026-11-12 (`PersonCommands.signInChangeRefusal`, every
  edge): a FIRST address may come from the person themselves, their family manager, or whoever may change
  their sign-in (`OrgCommands.canAddEmailFor`); nobody else who can open the profile. A trip's Editor
  Admin or Finance Viewer arriving with `?trip=` could, and the first address on a profile decides who can
  sign in as that person, because a sign-in code mailed there creates the login. Changing or clearing an
  address that is already set is never a manager's, on the page or over `PUT /api/people/{id}`
  (`docs/org-admin.md`, "Changing how someone signs in").
  Leaving the field runs `PersonCommands.emailConflictName` and, when taken, opens a dialog explaining
  that one address belongs to one account, suggesting they sign in with it instead, and offering
  `SupportChatCommands.fileEmailConflictRequest` (an `@all` post to the support channel) for a merge.
  The conflict answer names the holder only as "First L." and the support message carries no id for
  them: it answers a typo, it is not a directory lookup.
- **Display contact fallback**: `people.contactEmail(person)` / `contactEmailVia(person)` answer a
  no-address member with ALL of their family's mailable managers (creator first while still a manager,
  then manager order, skipping any address that is not valid), rendered as
  `mom@x.com, dad@x.com (via Ken, Trinity)`. Used on the people list and trip contacts. The manager
  list is `people.mailableManagers`, the SAME one `approvalRecipients` addresses the approval email
  with -- what the display shows and what the system sends must never disagree about who receives a
  traveler's mail, with ONE sanctioned exception: a manager who set their email PRIVATE is dropped from
  the display (privacy hides the address from viewers) but still receives the approval email (privacy
  is not an unsubscribe). Still NOT used on reports/exports, where a substituted address would silently
  misattribute in a spreadsheet.
- **Chat notifications reach the household (2026-09-14)**: a member with no mailbox and no phone is
  answered for by their managers route by route -- mention/reply/photo-comment mails go to
  `mailableManagers`, pushes to every manager's phone, the daily digest (only on a CHOSEN digest,
  `ChatNotifyPref.digestChosen`: ticked at registration, or a switch; a member with no row, or a row the system
  wrote with the defaults such as a roster backfill, gets none, since no switch a manager can reach turns it off)
  to the mailable managers -- with copy naming the child. `trip/docs/push-notifications.md` "Family-manager
  fallback"; code in `chat/OnBehalf`, `EmailChatNotifier.deliverToManagers`,
  `PushChatNotifier.alertManagers`, `ChatDigestSender.managerAddresses`.

## Acting-for (the switcher)

`PersonCommands.getSubject(idParam)`: explicit `?id=` (page auth still gates it) → the sticky session selection
`actingFor` (validated on every read; stale entries self-clear) → the signed-in user. The topbar "Viewing: X" chip is
both the indicator and the switcher: rendered for family MANAGERS in a family of 2+ (2026-08-12: non-managers get no
chip -- acting-for is a manager power, `actFor` refuses non-managed targets, and a switcher that never switches reads as
broken; refusals also growl now), showing the current subject (your own name when unswitched), and clicking it drops
down the member list (the Freya `topbar-item` menu behavior), filtered to members the viewer can act for. **Identity
never changes** -- `userId`, the audit actor, chat authorship and payments stay the signed-in user, which is what
separates this from the admin View As swap. `payByCard` stashes the chosen subject in `sessionScope.payFor` because the
PayPal return URL carries no query string. Switching the acting-for subject clears the in-flight flow keys (`payFor`,
the pending-upload and bg-cutout tokens) so an abandoned payment target or staged upload can never attach to the next
member.

**Where a switch lands (2026-11-29).** Back on the page the manager was on, for the same trip:
`tripUtil.switchTarget()`. The switch is a postback, which carries no query string, so every page DECLARES the
parameters that identify it, first thing in `initPage` (`tripUtil.declareReturn("trip,id")`), and the
declaration filters the first load's query string into the view. `id` is dropped on a person switch, because an
explicit `?id=` outranks the switcher and would show the person just switched away from; a page whose `id` is not a
person says so with a second list (`declareReturn("id,kind", "*")`). A page that shows a trip its URL did not name
pins it (`tripUtil.pinReturn("trip", id)`), and one the switch must not come back to names another page
(`tripUtil.declareReturnPage("/")`, the invite landing). Until then every switch went to a bare
`/trip/itinerary.jsf`: for a member on no trip the resolver picked a trip nobody had named and the page redirected
to its registration form, which is how a manager registered his wife for the wrong (and unlisted) trip. Back to
Admin uses the same declaration (`tripUtil.returnTarget()`).

**Chat while switched (2026-10-10).** A post made while "Viewing: Lucy" is still authored by Ken -- the
membership row, mute, rate limit, staged photos and adminship are all Ken's -- but carries
`ChatMessage.onBehalfOfId = Lucy`, and every surface (site, mail, push, digest, the apps) renders the byline
"Ken on behalf of Lucy". `ChatCommands.sendFromUi` stamps `getActingFor()`; the REST send takes `onBehalfOf` in
the body. `ChatOnBehalf.denial` is the rule: never yourself, only a member you manage, only a traveler on that
trip's roster (refused as `on_behalf` / wire `ON_BEHALF_NOT_ALLOWED`). Reply quotes name the author only.

## Admin View As (2026-08-11: snapshot push/pop)

View As no longer mutates `userId`/`userRole` in place (which leaked every session key -- resume
banners, `regDraft:*`, `payFor`, even the one-shot `codeLogin` grant -- between identities).
`Sessions.pushViewAs` snapshots ALL session attributes onto a `viewAsStack`, clears the session, and
seeds the target identity; Back-to-Admin runs `Sessions.popViewAs`, which wipes whatever the
viewed-as browsing accumulated and restores the snapshot. Three things deliberately survive the push:
`aUser` (renders Back-to-Admin), `loginEmail` (audit rows during View As read admin-email acting as
target-id -- attribution stays with the real human), and `dark`. The page hooks are
`#{people.viewAs(id)}` / `#{people.endViewAs()}` (template.xhtml `viewAs` event, topbar
`back2Admin`); the audit `impersonation` record is written BEFORE the push, while the actor is still
the admin. `SessionsTest`/`PersonViewAsTest` pin the contract.

## Subject-aware family page (2026-08-11)

`account/family.jsf` accepts `?id=` (the subject whose family to show) and `?trip=` (where a "Done --
back to registration" button returns to). No params keeps the old my-family behavior. Authorization:
a subject inside the caller's own reach (`canAccessUserId`) passes as before; anything else sets
`reqId` to the subject so `defaultAuth` admits only admins. Edit affordances render on
`family.canManage(family)` (a manager of THAT family, or a site admin -- `deleteFamilyMember` /
`setManager` now anchor on the MEMBER's family so the admin path really works); the support-request
buttons stay on `amRealManager` (a support request files against the REQUESTER's family -- an admin
gets an "Unlink (admin)" link to adminManagePerson instead). Member creation goes through
`FamilyCommands.addFamilyMemberFor(subjectId, ...)`, which anchors `ensureFamilyFor` on the SUBJECT
(access-checked) so an admin's add lands in the viewed family, never their own. joinTrip's
"Add New Family Member(s)" button carries `?trip=` and (when the visit was `?id=`-scoped) `?id=`;
all of family.jsf's self-redirects preserve both.

## Family visibility closures

`TripCommands.canSeeTrip` (the old double-FIXME), `ChatCommands.isTripMember` (full chat membership
for a parent whose member is on the trip; author stays the parent), `myChats` (union of own + managed
members' trips -- channels are lazy, only existing channels list), `everyoneIn`/`rosterJsonForTrip`
(roster ∪ explicit JOINED membership rows: a parent gets `@all` mail once they have interacted with
the chat; no reverse who-manages-whom lookup exists or is needed), todo page, `TripsResource.canActFor`.

## Family registration

`RegistrationCommands.registerParty(trip, selected, regs, digests)` writes one ORDINARY
`(tripId, userId)` PENDING row per selected traveler -- the admin approve flow, rosters, exports, and
the future mir2026 pricing layer see nothing new. Family linkage rides in `Registration.options` under
reserved underscore keys (`OPT_REGISTERED_BY`, `OPT_PARTY` -- the mir2026 convention). Per-traveler
daily-digest answers are parked on the registration before saving (approval applies them, unchanged).
Per-person approval is the only status -- no party-level status, by decision.

**One merged view (2026-08-11).** The old single-traveler page (dynamic option components, its own Register/Save button)
is GONE: `joinTrip` always renders the "Who's going?" party view -- ANY member of a 2+ family without `?id=` sees the
whole household listed (2026-08-11: the old manager-only listing gate hid a member's own family from them); every `?id=`
deep link stays a party of one. WHO may actually be registered is gated per row: the checkbox is enabled only when
`RegistrationCommands.canRegister(traveler)` -- self, a managed user, or a site admin -- the SAME method
`registerParty`/`saveResponseEdits` enforce on save, so the UI can never enable what the write refuses (site admins were
added to both sides together). Non-registrable rows show a "(a family manager can register them)" hint. The option
questions render as the app-wide property-sheet (hand-written `td.propSheetLabel`/`td.propSheetValue` rows -- a
`ui:repeat` is one child to `p:panelGrid`, so the grid cannot pair label/value cells across repeated rows). A traveler
already ON the trip roster bypasses `canJoin` in `registerParty` (people are added to rosters by hand; filing their row
afterwards must keep working -- the old single page never checked `canJoin`). An already-registered traveler keeps their
row: a checked-but-disabled checkbox for visual consistency (nobody unregisters themselves here), collapsed by default,
expanding on a row click; while `reg.allowEdits` (KnownSettings, default ON) permits, their option answers -- and, while
still Pending, the parked digest choice -- stay editable, saved by the same submit through `saveResponseEdits`:
config-gated, applied onto the freshly-read STORED row (never the draft object wholesale -- its status can be behind an
admin's approval), only the form's own fields, no-op submits write nothing. "Add New Family Member(s)" (a
`process="@form"` button, bottom-left of the fieldset) is the path into family registration for everyone, replacing the
old famHint banner.

**The session draft (2026-08-10).** The form's working copy -- per-member `Registration` (typed option
answers), selection, digest choice -- is a `RegistrationDraft` held in SESSION under
`regDraft:{tripId}`, not in viewScope: registering routinely detours to the family page to add a
member, and a view-scoped copy lost every typed answer. `RegistrationCommands.loadDraft` reconciles a
returning draft against the store -- an entry survives only while the store and the draft agree on
STATUS (so a stale draft can never resurrect or overwrite a registration that moved on, while an
in-progress re-EDIT of a registered row still survives the detour), members outside the current list
are carried (an `?id=` visit must not wipe the rest of the party), and new members get defaults. The
page binds inputs to the draft's own maps, so any postback persists them; the add-member button is
`process="@form"` so the detour itself saves the form.
Per-member options stay COLLAPSED until that traveler's checkbox is checked (`p:ajax process="@form"
update=":form:famReg"` -- processing first so a reveal never drops another member's typing). The
daily-digest toggle defaults **ON** for an unanswered registration (`digestChoiceOrDefault`;
`digestChoice` stays strict for the approval path). The toggle is shown, and the draft holds an answer, only
for a member with an address of their own: one with none holds NO answer, never a default nobody saw, or
approval would store it as a choice and summarize them to their managers (`ChatNotifyPref.digestChosen`).

**The login deep link.** An anonymous Register click stashes `afterLoginURL` in session AND carries
it as `?to=` on the login URL, and the stateless login pages (`login`, `login-pass`, `login-code`)
carry it through their own POSTs in a hidden `tripUtil.returnPath` field -- a session lost mid-login
(redeploy, or a user parked on the login screen past the timeout) used to strand the deep link and
land them on the home page after account creation. `normalizeReturnPath` accepts only same-site
absolute paths, so the user-controlled field cannot become an open redirect.

## Registrant emails (MAIL templates)

`TemplateKind.MAIL` content templates are runtime-editable email copy (`admin/templates.xhtml`, raw
HTML mode): body + NAME-as-subject with `{{token}}` substitution -- tokens filled by JAVA only
(`MailCommands.renderManagedTemplate` / `sendManagedTemplate`; String values escaped, `Raw` verbatim,
domain objects are a loud error). **Never EL** -- runtime-editable EL would be code execution. No
instances, never offered by content pickers, excluded from page render. Shipped templates:
`registration-received` (to the submitting owner), `registration-approved` (see below),
`support-request` (to support-channel admins).
A missing template logs and SKIPS the mail; it never blocks the flow that wanted to send it.
From/reply-to/base-URL: `reg.mail.*` settings.

**The approval email is admin-confirmed.** The admin registrations page's Approve button opens a
confirm dialog with a send-email checkbox (checked by default) whose text names the recipient(s), plus
a "preview" link that renders the actual `registration-approved` template for that traveler in a
scrollable dialog (capped at 80% of the viewport). Recipients come from
`RegistrationCommands.approvalRecipients`: the person's own valid address, else **all** of their
family's mailable managers (comma-joined), else nobody -- in which case the checkbox is disabled and
the text says no email can be sent, and the approval itself still goes through. This replaced the
registered-by fallback (2026-08-12): the family row, not the registration stamp, decides who answers
for a traveler without a mailbox. The checkbox text is built by `approvalEmailLabel` (one method so
the page, the unit tests, and the browser tests agree on the words); the preview renders through
`MailCommands.renderManagedSubject`/`renderManagedBody`.

## The support channel

`support:main` (`ChatChannel.Kind.SUPPORT`) follows the photo-channel precedent: its own command class
(`SupportChatCommands`) carrying its own authorization over the untouched chat tables. Explicit JOINED
membership rows ARE the admin list (picked on the Settings page, `configAdmin`-gated); global
`chatAdmin` always reads. Requesters post WITHOUT joining (`fileRemovalRequest` validates the family
relationship itself; `fileLimitRequest` validates the limit) -- marker first lines
(`[support:family-removal]`, `[support:family-limit]`) drive a 24h one-open-request guard. Email
fan-out is membership-row based behind `support.mail.enabled` (deliberately NOT the chat-mail master
switch, which ships off). The admin UI is the dedicated `admin/support.xhtml` (membership-gated, not
role-gated) -- NOT chat.xhtml: `ChatResource`'s ~15 endpoints hard-gate on `trip:` ids on purpose.

## REST (`/api/family`, 2026-09 -- the native client's family page)

`FamilyResource` is the family page for a client without a page: the same bean, the same rules, no second
implementation. The bean's write methods gained `*Outcome` siblings (`addFamilyMemberForOutcome`,
`setManagerOutcome`, `deleteFamilyMemberOutcome`) that RETURN a `FamilyResult` -- a code, the page's own
headline and explanation, and the member/family after the write -- and the page-facing methods now delegate
to them and growl the result. A refusal therefore reads identically on both edges, and a new rule is written
once.

| Endpoint | Auth | Answer |
|---|---|---|
| `GET /api/family[?personId=]` | self; or a manager of / site admin over `personId` (403 else, 404 unknown) | `FamilyDto` -- `id` null when there is no family yet (`members` = the subject alone); `canManage` is the caller's reach over THIS family; each member carries `manager`, `missingProfileFields`, `deleteBlockReason` (managers only) and their `PersonDto` redacted for the caller |
| `POST /api/family/members` | a family manager, or a site admin; `forPersonId` grows that person's family | `{member, family}` -- create-and-link, the one self-service way in |
| `PUT /api/family/members/{id}/manager` `{manager}` | manager / site admin of the MEMBER's family | the family after the change |
| `DELETE /api/family/members/{id}` | manager / site admin; only while the member has no history, is not a manager, and has no login of their own | `{deleted, family}` |

Refusal codes travel as the wire `error` when a client's remedy depends on them -- `NOT_MANAGER` (403),
`EMAIL_IN_USE` and `FAMILY_CHANGED` (409), and the 422 family: `NAME_REQUIRED`, `SEX_REQUIRED`,
`BIRTHDATE_REQUIRED`, `BIRTHDATE_FUTURE`, `MANAGER_NEEDS_EMAIL`, `FAMILY_FULL`, `LAST_MANAGER`,
`CANNOT_DELETE_SELF`, `HAS_HISTORY`, `HAS_OWN_ACCOUNT`. The generic ones map onto the API's generic codes
(`NOT_AUTHENTICATED`,
`FORBIDDEN`, `NOT_FOUND`, `STORE_FAILED`). Admin linking of EXISTING people (`adminLink`) is deliberately not
exposed -- it is the one write that accepts an arbitrary person id.

**Acting-for over REST (2026-10-10).** The app's "acting as" is the switcher without a session: there is no
act-as header and no token change, because identity never changes. The client names the SUBJECT on each
request -- `?personId=` on `GET /api/trips?filter=mine`, `GET /api/trips/{id}`, `.../events`,
`.../events/{eid}`, `.../events/{eid}/lodging` and the two itinerary PUTs; the path id on registrations,
transactions, people and `GET /api/family` -- and the resources authorize it with the one shared rule,
`BaseResource.actsFor(subject)` (self, or `canAccessUserId`; site admin is never implied, a resource that admits
admins says so). `TripsResource.canRead` admits a manager of a roster member (the website's `canSeeTrip`), so a
parent reads the child's trip without a seat of their own. Chat posts made while acting carry `onBehalfOf`
(see "Chat while switched" above).

Party registration has the same shape: `RegistrationCommands.registerPartyOutcome` returns a `PartyOutcome`
(registered, updated, refused-with-code per traveler), `registerParty` delegates and growls, and
`POST /api/trips/{id}/registrations/party` reports it per traveler with a 200 -- one refused traveler never
blocks the rest of the family. The two registration mails (office note + registrant receipt) moved out of
`joinTrip.xhtml`'s EL into `RegistrationCommands.sendRegistrationMail`, which both edges call.

## Migration (one-time, user-run; scripts in `medjugorje/scripts/`)

1. `report-duplicate-emails.sh` -- clean duplicates by hand first.
2. `family-report.sh` -- clusters legacy `managedUsers` into a PROPOSED-families file. Review it:
   delete staff-visibility grants that are not families, and read the `adds` lines (merging two
   managers means each gains the other's people, including each other).
3. `family-migrate.sh --in <file> --apply` -- family rows + back-pointers + additive sync. Run at a
   quiet time (person rows are read-modify-written whole); clear caches from Settings afterwards.
4. `family-consistency-check.sh` -- the invariant checker, also the ongoing ops check.

Local mode seeds one family through the real commands (`FakeData.addFakeFamily`): Ken (user2) +
Trinity (user4) as managers + "Lucy", a created member with no email.

**The two seeded managers hold real addresses** (`user2@example.com`, `user4@example.com`) because a
manager must be mailable -- with bare personas the seed could not be built at all once that rule
tightened. Everyone else keeps their bare persona (`user3`, `admin`, …) ON PURPOSE: production holds
both shapes, so the rules that turn on a valid address stay exercised in both directions. Signing in is
unchanged -- `user2` / `user` still works, because `PersonDAO.getPersonByEmail` falls back to
`<persona>@example.com` **in local mode only** (every path that resolves a typed login to a person goes
through there: `setPass`, `createCreds`, the fake credential store). Production never reaches it.
