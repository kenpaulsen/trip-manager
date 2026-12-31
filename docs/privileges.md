# Privileges: the one reference

Every privilege the application knows: its id, the name people see, its scope, what it opens, what carries what,
when a grant does nothing, and who may grant it. The rules behind the tables are in `docs/org-admin.md` ("What a
grant does", "The per-org allow-list", "Opt-in features"); this file is the inventory, and it is kept true by a
test (below).

## How a privilege is stored and asked about

- A privilege is a row named `id + scope id` (`model/Privilege`). No scope id is the SITE-WIDE row; otherwise the
  scope is an organization, a trip or a hotel, and the id decides which kind: the row does not record it. The
  lists on `action/PrivilegeCommands` are the authority: `GLOBAL_BASES`, `ORG_SCOPED_BASES`, `TRIP_SCOPED_BASES`,
  `ACCOMMODATION_SCOPED_BASES`.
- A stored id never changes. What people read is a display name and a one-line description, both in the message
  bundles in every language (`OrgPrivNames`, `PrivilegeSummaries.GLOBAL_NAMES`, `feedback.privDesc.<id>`, and
  `feedback.privDescSite.<id>` where the site-wide form of an id does more).
- A gate asks `PrivilegeCommands.check` (pages: `priv.check`; beans and REST: `Caller.has`): the person holds the
  row, or the row of a stronger privilege that carries it, and the grant is not inert. `holds` is the raw row:
  what a page lists and what a revoke removes.
- A row is created only under a known id at its scope (`PrivilegeCommands.isKnown`). There is no way to type a
  name of one's own, on the privilege editor pages or over REST. A stored row of any other name still lists in
  the editor, where it can be deleted, and where a Save only takes holders away
  (`PrivilegeCommands.saveKeepingKnown` refuses one that adds a holder).
- `isKnown` cannot tell a trip's id from an organization's: for a scoped id, any scope id passes. What keeps a
  trip role from being stored under an organization's id is the editor page, which offers each kind of scope
  its own ids; such a row would match no gate.
- A trip role asked about with NO trip is held by nobody (`PrivilegeCommands.check`), whatever row is stored.
- User-facing text says "role" for a trip's and "privilege" for an organization's or the site's.

## Roles that are not privilege rows

| Role | What it is | How it is given |
|---|---|---|
| Site administrator | Passes every privilege check, in every organization. Alone edits privilege rows directly (the privilege editor pages and `/api/privileges`), sets each organization's allow-list, turns its add-ons on, and opens the site-wide pages (below). | The sign-in's role is `admin`. Viewing as somebody drops it for the duration. |
| Organization admin | Runs one organization. What that includes with no grant is listed under "What an organization admin holds". | The admin checkbox on the organization's People page (`Organization.adminIds`), ticked by one of its admins or a site administrator. |
| Organization member | Nothing by itself. Only a member can be given an organization privilege or a trip role in that organization. | Joining on the organization's site, registering for one of its trips, or being added. |

## Site-wide privileges

No scope. Granted by a site administrator on the Global Privileges page (`admin/editPrivs.jsf`), or with
`PUT /api/privileges/{id}`. An organization's admins can never grant one, and none is ever inert.

| Id | Shown as | Opens |
|---|---|---|
| `configAdmin` | Settings Admin | Site settings (`admin/settings.jsf`, `/api/config`), clearing caches, choosing who reads the support channel. |
| `auditAdmin` | Audit Viewer | Read and export of ONE organization's audit trail at a time (`AuditViewCommands.canView`): on an organization's own site that organization's trail and no other (`admin/audit.jsf`, the Admin menu's Audit Trail there; `/api/audit`); on a host that is no organization's any one organization's trail, only by naming it (`admin/audit.jsf?orgId=`, `/api/audit?org=`; no menu entry there). Read-only. Not the site trail, from any host. Also an organization privilege, below. |
| `siteDeployer` | Site Deployer | Starting and watching a production deploy and the full browser-test run (`admin/deploy.jsf`, `/api/deploy`). |
| `contentAdmin` | Site Content Editor | Page content and page templates on the shared site and on every organization's site (`ContentCommands.mayEdit`, `TemplateCommands`). Not script in a template. |
| `mediaAdmin` | Site Media Editor | Managing the media items of the site being visited where a page offers them (the landing page's "Upload to library", the Documents container and the pickers; an organization's library, page and API, on its host), any trip's photo album, deleting photo comments. Not the site library: neither its page nor, on a host that is no organization's, `/api/media` as a library (`docs/org-admin.md`, "Site-wide pages", lists the paths). |
| `lodgingAdmin` | Hotel Directory Admin | Every hotel in the shared directory, and lodging on every trip. The same id per organization is "Lodging Admin", below. |
| `jsWebDev` | JS Web Dev | Saving script in a template the person may already edit (`content/TemplateScript`). Opens nothing alone. |
| `chatAdmin` | Chat Admin | Moderating any trip's chat (`ChatCommands.canAdminister`: remove any message or photo, hide or turn a photo, mute, remove or add a member, make an invite link, post where only admins may) and its photo comments (`PhotoChatCommands.canModerate`); reading and answering the support channel (`SupportChatCommands.canReadSupport`). It is no standing in a chat (`ChatStanding`): reading one, and its export, still take the roster, Trip Viewer or Chat Moderator. Not the chat's Admin Settings page (its settings, the list of invite links and revoking one), which is the trip's Chat Moderator's. Not the same as a trip's Chat Moderator. |

The sign-in answer (`GET /api/auth/me`) carries a flag for `configAdmin`, `auditAdmin` and `siteDeployer`; a
flag a client knows and the answer does not carry reads as false.

**Site-wide pages.** The people search over every organization (`admin/people.jsf`), the site media library
(`admin/media.jsf`, the rows with no organization) and the site audit trail (`admin/audit.jsf`, the records of
no organization with a site) are a site administrator's alone, from any host: no row in this table opens one
(`SiteWidePages`; `docs/org-admin.md`, "Site-wide pages").

## Organization privileges

Scoped to one organization. Granted to its MEMBERS on its People page, by one of its admins or a site
administrator (`OrgCommands.grantOrgPrivilege`), and only while the organization may grant it. A grant in one
organization opens nothing of another's.

| Id | Shown as | Opens, for that organization | In the allow-list |
|---|---|---|---|
| `peopleAdmin` | People Admin | Its People page; opening and editing its people's records; creating a person in it. Balances and transaction amounts take Org Finance Viewer. | yes |
| `addTrip` | Trip Creator | Creating its trips (page and `POST /api/trips`) and its Trips page. The creator becomes Trip Manager, Trip Viewer and Registration Admin of the new trip. | yes |
| `addConference` | Conference Creator | Creating its conferences, and turning a trip into a conference or back. | no: the Conferences add-on |
| `emailAdmin` | Email Admin | Mail merges to its members and its trips' travelers; its email templates. | yes |
| `paymentsAdmin` | Payments Admin | Its payment processors (not removing one); a trip's Payment Settings row in the trip editor; sandbox payments; payment lookup; its Trips page. | yes |
| `editor` | Org Editor | Its site: page text, the media library, trip photo albums, the Editable Pages list. | yes |
| `webdev` | Org Web Dev | Everything Org Editor has, plus its page templates, stylesheets and the site's own settings tabs. Carries `editor`. | yes |
| `docAdmin` | Documents Admin | Its Administrative Documents: trip documents and its additions to Privacy, Terms and Support. | yes |
| `auditAdmin` | Audit Viewer | Its own audit trail. Read-only. | yes |
| `lodgingAdmin` | Lodging Admin | Lodging offers and reservations on its trips; adding a hotel to the shared directory. | yes |
| `viewFinances` | Org Finance Viewer | The money of every one of its trips, read-only (`TripFinanceGate.seesMoney`), and its Trips page. | yes |
| `storeAdmin` | Store Admin | Its store: settings, tax, policies, orders, refunds, reports and products. Carries `storeItems`. | no: the Store add-on |
| `storeItems` | Store Catalog Editor | The store's products and their pictures. | no: the Store add-on |

Every one of them opens the organization's Dashboard, where each card is gated by itself.

## Trip roles

Scoped to one trip. Granted on the trip editor's Trip roles panel to members of the trip's organization, by an
admin of that organization or a site administrator (`OrgCommands.setTripRole`), and only while the organization
may grant it. All seven are in the allow-list.

| Id | Shown as | Opens, for that trip |
|---|---|---|
| `tripMgr` | Trip Manager | Editing the trip: details, events, itineraries, budget and expenses, lodging and rooms, reminders, required documents, check-in, the photo album. Carries `tripView`, and does what Check-in Staff does. |
| `tripFinAdmin` | Trip Finance Admin | Recording and editing its transactions, its budget and expenses. Carries `tripFinView`. |
| `tripFinView` | Trip Finance Viewer | Its ledger, money reports, budget and travelers' balances. |
| `tripView` | Trip Viewer | Its Overview, People, Photos and Reports (passport details in the roster reports included), its chat, chat invites. |
| `chatMgr` | Chat Moderator | Moderating its chat, and the chat switch in the trip editor. |
| `registrationAdmin` | Registration Admin | Its Registrations page, and in the trip editor its registration options, pricing and required documents. |
| `checkinStaff` | Check-in Staff | Checking people in: registrants, tickets, counts, badges. |

The trip editor (`trip/edit.jsf`) opens for whoever owns one of its rows (`action/TripEditorDoor`).

## Hotel privilege

| Id | Shown as | Opens |
|---|---|---|
| `accommodationAdmin` | Hotel Operator | One hotel: its details, rooms, blocks, and the room board of every trip staying there, in any organization. Never a price or a bill. Given to the hotel's creator and its contact, and on the hotel page's operators list by one of its operators or a Hotel Directory Admin (`docs/lodging.md`, "Roles"). |

## What carries what

| Holding | Also answers for | Written in |
|---|---|---|
| `tripMgr` | `tripView` | `PrivilegeRules.IMPLIED_BY` |
| `tripFinAdmin` | `tripFinView` | `PrivilegeRules.IMPLIED_BY` |
| `tripMgr` | what `checkinStaff` does | the check-in gates |
| `webdev` | `editor` | `PrivilegeCommands.ORG_EDITOR_BASES` |
| `storeAdmin` | `storeItems` | `StoreAccess` |

Nothing else is carried. A carried privilege needs no row of its own, and the stronger row can still be granted
to somebody who holds the weaker one.

## When a grant is inert

A row whose organization may not grant its id stays where it is and does nothing, for everybody, until the
organization may grant it again (`PrivilegeRules.inert`, `Organization.mayGrant`):

- an organization privilege or a trip role whose box in the organization's allow-list is unticked;
- `addConference` while the Conferences add-on is off, `storeAdmin` and `storeItems` while the Store add-on is;
- any scoped grant while the organization's row cannot be read.

An inert grant is shown struck out with "Not in effect" and can always be removed. A site-wide grant, a hotel's,
and a trip with no organization have no allow-list and are never inert. Granting is refused for an id the
organization may not grant, a site administrator's grant included.

## What an organization admin holds

An admin of an organization (`OrgCommands.canManageOrg`) holds no privilege by being one. The whole list of what
being an admin opens (`docs/org-admin.md`, "What an org admin holds"):

- membership (with People Admin: `OrgCommands.canManageMembers`), the admin checkbox, and granting or revoking
  the organization's privileges and its trips' roles within the allow-list;
- the Dashboard, the organization's Trips list and the People page's list of members;
- on the settings page (`OrgSettingsDoor`): the Trips and money tab, the Privileges tab, and on the Profile tab
  the Shared sites box and the trip partners;
- in the trip editor: the Trip roles panel, and the Organization row for an admin of both organizations
  (`TripEditorDoor.mayMove`); and deleting a trip they also manage (`docs/trip-delete.md`).

Everything else takes the grant that owns it, for an admin as for any member: settings, branding, stylesheets
and Editable Pages (Org Web Dev, Org Editor); a trip's own rows, events and pages (the trip roles); creating a
trip (Trip Creator) or a conference (Conference Creator); the documents library (Documents Admin); lodging
contacts (Lodging Admin); payment processors and a trip's Payment Settings (Payments Admin); balances, ledgers
and spend categories (Org Finance Viewer, the trip finance roles); Org Messages, the sending address and
delivery problems (Email Admin). An admin may grant any of these to themselves, when the organization may grant
it. `OrgAdminHoldsNothingTest` holds the table of gates.

## Access that comes from a relationship

Being on a trip's roster, managing a family member, a chat invite, being a trip's facilitator, a support
reader, a hotel's creator or contact, and a page's own "Who can see it" setting each open something without a
privilege row. They are described where they live: `docs/chat-invites.md`, `docs/family-accounts.md`,
`docs/reminders.md`, `docs/lodging.md`, `docs/org-admin.md` ("Editable Pages").

A content section's **Editors** setting (a container's `editorPrivileges`, set by a site administrator) names
site-wide privileges whose holders may edit that section's items. Only an id in `GLOBAL_BASES` names anybody. A
stored name that is not one names NOBODY: the section is then edited by those who may edit its page, and by no
one else (`ContentCommands.isEditorsName`). That is the safe reading of a name whose privilege is gone, and a
site administrator's next save of the section drops it.

## Retired ids

`privilegeAdmin`, `eventAdmin` and `lodgingManager` are not privileges. No constant, list, page or gate names
them, and a row under one of those names is read by no gate: it cannot be created, and it can be deleted from
the privilege editor. Site-wide rows of `peopleAdmin`, `addTrip`, `paymentsAdmin` and `viewFinances` open
nothing either, since those ids are an organization's and their gates ask with the organization's id; the same
goes for an organization-scoped `contentAdmin` or `mediaAdmin`. A site-wide row of a trip role (`tripView`,
`tripMgr` and the others) opens nothing either: a page with no trip to name asks with a blank id
(`trip/tripMedia.jsf`, `trip/tripContacts.jsf`), and `PrivilegeCommands.check` answers that with no. A site-wide
`emailAdmin` row opens nothing either: the templates page of an organization's site asks for that
organization's row (`OrgSiteRoles.emailAdminHere`). One thing still reads a leftover SITE-WIDE row:

- whatever its name, nobody but a site administrator may change the sign-in of somebody who holds one
  (`OrgCommands.canChangeSignInOf`), nor remove or merge that account when it has a login. Without such a row
  that falls to an admin of, and People Admin in, every organization the person belongs to, who also manages
  every organization the person administers.

So such rows are worth deleting.

## REST

`/api/privileges` (list, get, a holder check, save, add a holder, remove a holder) is a site administrator's,
every route; `?trip=` is the scope id, whatever kind of scope it is. Save and add refuse an id unknown at that
scope (422), and add refuses a grant its organization may not make (409). "Known at that scope" is site-wide
or scoped and no finer: a scoped id passes with any scope id, a trip role with an organization's included.
Reading and removing work on a row of any name. Everything else an app needs is asked of the feature's own
resource, which applies the same `Caller.has` as the page.

## Keeping this true

`PrivilegeCatalogTest` fails when an id in a known list lacks a display name or a description in any language,
when an id constant is in no list, or when a main source hands a gate an id as a string literal or as a
constant of its own file that holds one. The pages are
held to the same ids by the pages repo's `PrivilegeIdPolicyIT`, which reads them from `PrivilegeCommands`. A new
privilege is therefore: a constant, its list, a name key, a description key in every language, and a row in
this file.
