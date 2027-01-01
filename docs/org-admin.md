# The Org Admin Area (org migration, 2026-08)

Organizations are the tenancy boundary; this doc covers the self-service surface an org's own staff use and
the privilege model behind it. Payments-side org details (processor configs, the payment-config ladder) are
in `payments.md`; family-admin gating is in `family-accounts.md`.

## The hub and its pages

`admin/orgSettings.jsf?orgId=…` is a dashboard of cards and the org area's **only** navigation (user
decision 2026-09-02: cards, not tabs -- `WEB-INF/orgTabs.xhtml` is deleted). Every sub-page carries one
control back: a **Done** `p:linkButton` (`id="orgDone"` on every page, the templates and lodging pages
included, a plain GET) top-right of its heading. All of them follow the self-gating pattern -- org authority
has no role or privilege row, so these pages gate themselves in `initPage`, NOT via defaultAuth:

| Page | View gate (`OrgCommands`) | Mutations |
|------|---------------------------|-----------|
| `orgSettings.jsf` (hub) | `canViewOrgHub` -- admin OR any org-scoped privilege here | -- (cards render per-permission) |
| `orgConfig.jsf` (Organization Settings, tabbed) | `orgDoor.mayOpen` -- whoever owns one of its tabs ("The settings page's door"): an Org Web Dev, an Email Admin, an admin | per tab: `saveOrgProfile` (Profile; **the name included**; its contact name and phone go through `saveOrgSettings`), `saveOrgMailDomains` (Email), `saveOrgSettings` (Home page, Trips & money, Chat, Appearance), `setGrantablePrivileges` (Privileges, site admins only) |
| `orgTrips.jsf` | `canViewOrgTrips` -- admin OR `addTrip@org` OR `addConference@org` (Conferences add-on on) OR `paymentsAdmin@org` OR `viewFinances@org` | New Trip: `canCreateTripFor` (`addTrip@org` alone); New Conference: `canCreateConferenceFor` |
| `orgPeople.jsf` | `canViewOrgPeople` -- admin OR `peopleAdmin@org` | adding, inviting and removing members: both (`canManageMembers`); the admin checkbox and the privilege grants: **org admins only** |
| `orgProcessors.jsf` | `procSetup.mayManage` -- `paymentsAdmin@org` | the same rule on every read and write (`ProcessorSetupCommands.mayManage`); removing a config is a site admin's |
| `orgWaivers.jsf` (Administrative Documents) | `waiver.canManage` -- `docAdmin@org` | the org's trip documents ("waivers") and its additions to the Privacy, Terms and Support pages: create, publish the next version, retire (`docs/waivers.md`) |
| `orgMessages.jsf` (Messages) | `orgMessages.canManage` -- `emailAdmin@org` | the "Can we help you?" email and the suggested messages for new trips (`docs/reminders.md`, "Organization messages") |
| `orgPages.jsf` (Editable Pages) | `siteRoles.canEditSitePages` -- Org Editor | the menu list (`OrgSaveScope.SITE_PAGES`) |

### What an org admin holds

An organization's admin holds NOTHING by being one. An admin manages who belongs to the organization and grants
its privileges and trip roles, to other people and to themselves, within what the organization may grant; every
other power is a grant somebody holds. A site admin holds everything. What being an admin does open:

| An admin's own | Where | Rule |
|----------------|-------|------|
| the Dashboard, the Trips page's list, the People page's member list | the hub | `canViewOrgHub`, `canViewOrgTrips`, `canViewOrgPeople` |
| adding, inviting and removing members (also a People Admin's) | People | `OrgCommands.canManageMembers` |
| the admin checkbox, org privileges, trip roles | People, the trip editor's Trip roles panel | `setOrgAdmin`, `grantOrgPrivilege`, `setTripRole` (`canManageOrg`) |
| Trips & money, Privileges, the Shared sites box, the trip partners | Organization Settings | `OrgSettingsDoor`, `OrgSaveScope.SHARED_SITES` / `TRIP_PARTNERS` |
| moving a trip to another organization (an admin of both) | the trip editor's Organization row | `TripEditorDoor.mayMove`, `TripCommands.mayMoveBetweenOrgs` |
| deleting a trip, together with its Trip Manager role | the trip editor | `TripDeleteCommands` (`docs/trip-delete.md`) |

Everything else takes the privilege that names it: the site's settings, look and stylesheets Org Web Dev; the
Editable Pages and their words Org Editor; the documents library Documents Admin; Org Messages, the sending
address and the delivery problems Email Admin; people's records People Admin and their balances Org Finance
Viewer; creating a trip Trip Creator; lodging contacts Lodging Admin; payment processors Payments Admin; a
trip's rows, People page, pictures, albums and messages Trip Manager (Trip Viewer to read); its spend
categories Trip Finance Admin. `OrgAdminHoldsNothingTest` asks every one of these gates of an admin holding no
grant, a holder, and another organization's admin holding the grant there.

### The settings page's door

`action/OrgSettingsDoor` (`#{orgDoor}`) is the one rule for `admin/orgConfig.jsf`, built like the trip editor's
door: each tab answers to whoever owns what is on it, and the page opens for whoever owns a tab.

| Tab | Owner | What a viewer who is not its other owner sees |
|-----|-------|-----------------------------------------------|
| Profile | Org Web Dev; the admins for Shared sites and the trip partners | an admin who is no web dev gets the fields read-only, and Save stores the Shared sites box alone |
| Appearance, Home page, Chat | Org Web Dev | not built |
| Email | Org Web Dev (the default sending domain); Email Admin (the sending address) | the other half read-only; Save writes only the caller's half |
| Trips & money, Privileges | the admins | not built |

A tab is BUILT only for a viewer it answers to (`orgDoor.shows`, a `c:if`), and `?tab=` is counted among the
tabs shown (`orgDoor.tabIndex`). The Email tab is the Email Admin's route to the sending address: one composer
host and one set of fields, where a page of its own would have been a second copy of both. The saves follow the
same owners: `OrgSaveScope` carries each role's fields onto a fresh read (`SITE_CONFIG`, `SITE_PAGES`,
`SHARED_SITES`, `TRIP_PARTNERS`, `SENDING_ADDRESS`), the whole row is a site admin's
(`OrgCommands.saveOrganization`), and a setting override is written by the owner of its tab
(`OrgSettingsDoor.mayWrite`: a web dev its tabs' keys, an admin the Trips & money keys).

**The hub is two labeled groups (2026-10-29).** "Run this organization": Trips, People, Trip Documents, Messages,
Lodging, Media (`canViewOrgMedia`: site admins, global `mediaAdmin` or the org's Org Editors -- NOT org admins as
such; links to `{site.hostFor(org)}/admin/media.jsf`, the library being host-scoped) and Audit Trail
(`auditView.canView(org)`; `audit.jsf?orgId=`, org-keyed so it reads from any host) and Metrics (site admins,
`metrics.hubUrl`: the org site's `metrics` Editable Page, `docs/metrics.md`), and, for an organization whose store a
site administrator has turned on, Store (`storeAccess.canManageItems`; "Opt-in features"). "Set up this organization":
**Organization Settings** (`orgConfig.jsf`, one card for every setting), Payment Processors (the card follows its
page's gate, `procSetup.mayManage`: the holders of its `paymentsAdmin`) and Content Templates
(`templates.jsf?orgId=`). An admin who lacks one of the cards' grants gets ONE note above them (`hubGrantNote`):
each area takes its own privilege, and the admin gives privileges, to themselves too, on the People page
(linked). The note asks about the organization the hub shows, never about the site of the request, so it goes
once the admin holds each card's grant there, on the shared site too.
The Content Templates card is gated exactly as the page is, `siteRoles.webDevHere() or
siteRoles.emailAdminHere()` (template bodies are raw HTML, so an org admin is NOT admitted as such; grant Org Web
Dev, or Email Admin for the email templates, on People). The Profile, Appearance and site-admin Privileges cards are
gone,
folded into the settings page. There is no "Organization Site" card: the site's own address is a link on the Profile
tab, beside the subdomain field that decides it.

**One settings page, tabbed by topic (2026-10-29).** The old pages split settings by where they are STORED
(the org row, the override map, the Branding defs), so contact email sat on Profile while contact name and
phone sat on Appearance, and the org's name was editable twice. `orgConfig.jsf` is now one `p:tabView`
(`id="orgTabs"`), with `?tab=` naming the tab to open (run-once into viewScope, the `admin/lodging.xhtml`
pattern; absent opens the first):

| `?tab=` | Tab | What is on it |
|---------|-----|---------------|
| `profile` | Profile | name, abbreviation, contact email, contact name and phone, subdomain + the live-site link and the custom domain (both site-admin only), "Shared sites", and the shared-site Register target (below) |
| `appearance` | Appearance | palette, dark mode, layout, logo, favicon, background, link preview image, footer; with the uploads and the server-rendered preview ("The Appearance page and its live preview") |
| `home` | Home page | `home.photos.windowDays`, `home.photos.minCount`, `home.countdown.soonDays`, `site.pages.sidebar`, `site.sidebar.title`, `site.donate.url`, `site.donate.title`, `site.donate.text`, `site.donate.paypalImage`, `site.analytics.id`, and a link to Editable Pages |
| `trips` | Trips & money | `reg.allowEdits`, `lodging.bills.autoRecompute`, `finance.treasurer.email`, `payment.notify.email` |
| `chat` | Chat | `chat.background.colors`, `chat.background.image`, `chat.reactions.palette` (each trip's chat can still override them in its own settings) |
| `email` | Email | the sending address (the Email Admin's), sending domains (site-admin only; the choices are the shared domains plus the org's own custom domain, "Sending domains"), default domain (the web dev's), a link to the org's email templates, the delivery problems (Email Admin; a People Admin has the same panel on the People page) |
| `privileges` | Privileges | the allow-list ("The per-org allow-list"), the Add-ons switches a site administrator turns the Store and Conferences on with ("Opt-in features"), who holds which org-scoped privilege, pointers to where trip roles and Hotel Operators are granted, and for site admins a link (`toOrgPrivs`) to the raw row editor |

Each tab has its own Save (`saveProfile`, `saveHome`, `saveTrips`, `saveChat`, `saveEmail`,
`saveGrantable`; Appearance keeps its preview banner's Save/Reset) that processes that tab alone, so an edit
left unsaved on one tab never rides another tab's Save; `saveOrgSettings` writes only the keys it is
handed. **Save stays on the tab** with a growl; the old Save Profile redirect to the hub (`&info=`) is gone.
The retired URLs `orgProfile.jsf?orgId=` and `orgAppearance.jsf?orgId=` redirect to `tab=profile` /
`tab=appearance` (bookmarks, docs, old mail). Which setting is on which tab is one Java table, so a new
org-overridable setting cannot land on no tab (see "Per-org settings").

**A page's multi-select value goes through `OrgCommands.asStringList`, never `util.asList`.** A rendered
`selectManyCheckbox` decodes to an `Object[]`, but a **disabled** one never decodes at all, so its binding
is still the `List` that `initPage` seeded -- which is exactly what a web dev's Save Profile posts, the
sending-domain allow-list being site-admin-only. `util.asList` declares one `Object[]` parameter, and the EL
`MethodNotFoundException` aborted the whole ajax command handler: the 2026-09-02 report of an Abbreviation
edit that saved silently with no effect and no error was every org admin's profile save, dead.

The menu's per-org entries come from `org.menuOrgs()` -- `visibleOrgs()` (admins ∪ holders of any org-scoped
privilege), minus a SITE admin on a shared host, who would get an entry per tenant and uses the
Organizations page instead. They are labeled **`Dashboard`** (user decision 2026-09-02, replacing
`Manage {name}`), or `{full name} Dashboard` when the person has several so the entries can be told
apart, and are the FIRST items of the Admin submenu, inserted before the static ones by
`jsftComp.insertUIComponentBefore` because `addUIComponent` can only append. On an organization's own site
`visibleOrgs()` is that org alone, site admins included, so `acme.unitetrip.com` leads that menu with one
plain "Dashboard".

On an organization's own site the Admin menu's **People** entry (renamed from "Manage People") opens the
org People page (`orgPeople.jsf?orgId=`, gated by `canViewOrgPeople`); on a shared host it is the
site-wide manager. An organization's own **Media** and **Audit Trail** are cards on its Dashboard (below), so
every org-level page is reached from one place.

### Site-wide pages

Three pages show what belongs to no single organization, and each is a **site administrator's alone, from any
host** (`action/SiteWidePages`, EL `siteWide`; `SiteWidePages.admits` is the one rule the pages, the beans and
the REST API ask). No privilege row opens one, a site-wide grant included, and neither does being an
organization's admin:

| Page | What it shows | How a site administrator reaches it | Gate |
|------|---------------|-------------------------------------|------|
| `admin/people.jsf` | the people search over every organization | the Admin menu's People on a shared host, "People (all organizations)" on an organization's site | the page asks `siteWide.isOpen()` |
| `admin/media.jsf` as the SITE library | the media rows with no organization | the Admin menu's Media; on an organization's host `?library=site` ("Media (no organization)") | `MediaCommands.openLibrary` / `openSiteLibrary` |
| `admin/audit.jsf` as the SITE trail | the audit records of no organization with a site of its own | the Admin menu's Audit Trail; from any host `?orgId=site` ("Audit Trail (no organization)"), REST `org=site` | `AuditViewCommands.canView` / `isSiteTrail` |

On an organization's site the two entries are named "(no organization)" so that neither reads as that
organization's own Media or Audit Trail.

- **People.** An organization's People Admin works on that organization's own People page
  (`orgPeople.jsf?orgId=`, from its Dashboard) and on a person's record (`person.jsf`,
  `adminManagePerson.jsf`, gated per subject by `canAdminPerson`); the search across organizations is not
  theirs. So a person's record sends its reader back to the People list that reader may open
  (`action/PeoplePages`, EL `peoplePages`): the search for a site administrator; for anybody else the People
  page of an organization in which they hold People Admin for that person, else of the organization whose
  site this is, else (on a host that is no organization's) of the first organization whose people they may
  view, and never an organization the site does not serve. A person out of reach lands there with the reason
  (`feedback.peoplePages.outOfReach`); a removal reads its way back before it removes, while the person's
  organizations can still be read. Somebody with no People page to open gets the signed-in refusal
  (`TripUtilCommands.notAllowedUrl`), except after a removal that succeeded: that goes home
  (`/index.jsf`, a view a navigation outcome can name) with no error.
- **Media.** One page, two libraries. On a host that is no organization's the page IS the site library. On an
  organization's host it is that organization's library for its Org Editors, and `?library=site` asks for the
  site library instead: the page keeps that choice as a scalar in its view and calls `media.openLibrary` on
  every request, which for the site library marks the REQUEST (never the view or the session) so that
  `MediaCommands.discoverable` shows the rows with no organization for the rest of it. A refused ask marks
  nothing. The site library is shown INSTEAD of the organization's, never mixed with it, an upload made there
  belongs to no organization, and another organization's rows stay out of reach from any host. Off a page
  request (the REST API, the upload servlet) nothing is ever opened: those keep the host's own library, so
  from an organization's host they never reach a row with no organization.

  On a host that is no organization's the host's own library IS the site library, and there the rule is asked
  per path. **Closed to everybody but a site administrator** (`MediaResource.libraryAdminHere` /
  `mayAdminister`): `GET /api/media` (the listing), `POST /api/media/upload-url` and `POST /api/media` (an
  upload), `POST /api/media/refresh`, the hidden rows of a library slot in `GET /api/media/slots/{slot}`, and
  for a row with no organization that is not a trip's album photo: `PUT` and `DELETE /api/media/{id}` and its
  hidden view in `GET /api/media/{id}` (the row reads as absent). **Still open to a site-wide `mediaAdmin`**,
  because each is a page that USES such rows and not the library:
  - the landing page's "Upload to library" (`POST /media-upload`, `MediaUploadServlet`: one allow-listed slot,
    `home-docs`, always under `downloads/`), since the landing page's edit mode is theirs and has no other way
    to bring a document in. It is not only an add: a file name that an existing `downloads/` row of the site
    library already holds is accepted (`MediaCommands.claimRefusal` admits a key whose row the caller
    `mayManage`), so the upload REPLACES that row's stored file, and records a further row for the same key;
  - "Choose from Albums" (`AlbumLibrary.copy`, gate `AlbumLibrary.mayAdd`): a copy of an album photo becomes a
    new row with no organization under `album-photos/`. The same gate also admits a site-wide `contentAdmin`;
  - "Choose a Photo" from a device (`POST /org-photo-upload`, `OrgPhotoUploadServlet`, the same
    `AlbumLibrary.mayAdd` through `OrgPhotos.mayUpload`): a new row with no organization under `org-photos/`,
    in the `org-photos` slot, which `GET /api/media/slots/{slot}` never lists;
  - the pickers and the Documents container of a page they edit (`MediaCommands.mayManage`, `assignToSlot`,
    `setHidden`: placing, hiding and removing a document where the page shows it);
  - a trip's album from any host (`managesAlbum`; `PUT`/`DELETE /api/media/{id}` on an album photo, which is
    its trip's whatever organization it carries);
  - an organization's own library on that organization's host, page and API alike.

  These stay as they are until the second release. Tests: `MediaResourceTest` (real grants: a site-wide
  `mediaAdmin`, an Org Editor and another organization's admin are refused; a site administrator is not),
  `MediaUploadServletTest`.
- **Audit.** With no organization named, a host that is no organization's reads the site trail, so there the
  rule is the same without the name. An organization's host with no organization named reads that
  organization's own trail, for its Audit Viewers. A site-wide `auditAdmin` reads exactly this
  (`AuditViewCommands.canView`): on an organization's own site that organization's trail, named or not, and
  no other organization's; on a host that is no organization's any ONE organization's trail, and only by
  naming it (`?orgId=`, `org=`). Never the site trail, from any host. The Admin menu gives them one entry,
  "Audit Trail" on an organization's site (that organization's trail); on a host that is no organization's
  there is no organization to name, so there is no entry and a trail is reached by its address.

The Admin menu is drawn only when one of its entries is: its `rendered` is the OR of its items' own terms
(`WEB-INF/menu/admin.xhtml`), so a grant that opens no entry on a host (a site-wide `mediaAdmin` on a shared
host) gets no empty menu.

Tests: `SiteWidePagesTest` (every site-wide grant's holder, an organization's admin with its own grants, an
Org Editor and another organization's Web Dev are each refused), `AuditViewCommandsTest`.

The Admin menu's **Content Templates** entry is the SITE-WIDE manager and is gated on the GLOBAL grant
(`priv.check('contentAdmin', null, …)`) plus `showAll`; an org's own templates are reached from its hub
card. The separate "Email Templates" entry is gone -- it was the same page with `?kind=MAIL`.

## Privilege names and descriptions (2026-12-30)

**The inventory is `docs/privileges.md`**: every id, its display name, scope, what it opens, what carries what,
when it is inert, who grants it, and what an organization's admin holds. This file keeps the rules and their
history; where the two could say the same thing, the inventory says it.

Stored ids never change; what people read does. The display names are message keys (`OrgPrivNames` for what an
organization grants, `PrivilegeSummaries.GLOBAL_NAMES` for the site-wide ones), and what each privilege lets its
holder do is one verb phrase per base in the bundles (`feedback.privDesc.<base>`, read through `PrivilegeText`;
`feedback.privDescSite.<base>` where the site-wide form of a base does something wider). The pages show that
sentence as TEXT under the name, never as hover text: the People page's chips and "Add privilege" list, the
allow-list's boxes (two groups, "Per trip" and "Organization-wide", `PrivilegeCommands.ticks` / `ticked`) and the
trip editor's Trip roles panel. A new row is stamped with the English sentence (`stampedDescription`; a GLOBAL
row of `auditAdmin` or `lodgingAdmin` with its site-wide one). The pages people use never show a stored
description; only the site admin's raw privilege editor does (`privEditor.xhtml`, its Description column).
Names in older sections of this file predate the renames:

| Id | Shown as (was) |
|---|---|
| `tripMgr` | Trip Manager (Editor Admin) |
| `tripFinAdmin`, `tripFinView` | Trip Finance Admin, Trip Finance Viewer (Finance Admin, Finance Viewer) |
| `tripView` | Trip Viewer (Viewer) |
| `chatMgr` | Chat Moderator (Chat Admin) |
| `viewFinances` | Org Finance Viewer (Finance Viewer) |
| `addTrip`, `addConference` | Trip Creator, Conference Creator (Create Trips, Create Conferences) |
| `storeItems` | Store Catalog Editor (Store Items) |
| `contentAdmin`, `mediaAdmin`, `jsWebDev` | Site Content Editor, Site Media Editor, JS Web Dev (raw ids) |
| `lodgingAdmin`, site-wide | Hotel Directory Admin (Lodging Admin; the org-scoped one keeps that name) |
| `chatAdmin` | Chat Admin (raw id, in no list) |

User-facing text says "role" for a trip's and "privilege" for an organization's or the site's.


## What a grant does: implication, inert grants, the editor's door (2026-12-30)

Owner decisions of 2026-12-30, the second step of the privileges cleanup. The rules are in ONE class,
`action/PrivilegeRules`, and `PrivilegeCommands.check` applies them, so every page (`priv.check`), every bean
(`Caller.has`) and the REST API agree.

- **A stronger role carries the weaker one.** Trip Manager carries Trip Viewer; Trip Finance Admin carries Trip
  Finance Viewer (`PrivilegeRules.IMPLIED_BY`). So a manager opens the trip's Overview with no second
  grant. Nothing else is implied: an org admin holds no privilege by being one.
- **A grant the organization may not make is INERT.** `check` answers no for a base the scope's organization does
  not offer (`Organization.mayGrant`: its allow-list, or an add-on that is off), whoever granted it and however
  long ago. The row is not deleted and works again when the offer returns. Unticking a box stops
  its holders as well as new grants, and a site admin grants only what the list offers.
- **`holds` is the raw row** (`PrivilegeCommands.holds`): what the People page and the trip editor list, and what
  a revoke removes. An inert grant is drawn struck out with "Not in effect" under it and can always be removed:
  revoking never asks the allow-list (`OrgCommands.setTripRole`, `revokeOrgPrivilege`).
- **Granting follows the allow-list for everybody**, a site administrator included (`grantOrgPrivilege`,
  `grantableTripBases`, `grantCreatorTripRoles`). A site admin changes the list first, then grants.
- **All boxes ticked is stored as "everything"** (null), so a base added later is offered too
  (`setGrantablePrivileges`). A list is stored only when a box is unticked.
- **Add-ons**: the Store and Conferences (`Organization.optInFeatures`). Their bases are in no allow-list and
  follow the add-on alone (`PrivilegeCommands.OPT_IN_BASES`).

### The trip editor's door

`action/TripEditorDoor` (`#{tripDoor}`) is the one rule for `trip/edit.jsf`:

- `mayOpen(trip)`: whoever owns a row of the editor. A Trip Manager and a site admin, a Registration Admin
  (registration options, pricing, required documents), a Chat Moderator (the chat switch), the organization's
  Payments Admin (Payment Settings) and an admin of the trip's organization: each owns a row here.
  Required documents answer to a Registration Admin or a Trip Manager (`waiver.canConfigure`).
- An admin of the trip's organization who is not its Trip Manager opens the editor for two things only: the
  Trip roles panel (`requestScope.canManageRoles`) and, with an admin's hand in another organization too, the
  Organization row (`mayMove(trip)`, `requestScope.canMoveTrip`). Their Save writes the move and nothing else.
- `mayEditTrip(trip)`: the rows with no role of their own (dates, description, cover, public, kind and the like,
  and the trip's events) answer to this, as `requestScope.canEditTrip`: Trip Manager, site admin. The door alone
  does not gate them, since it also admits the row owners.
- `TripCommands.saveWorkingCopy` asks the door again of the STORED trip, so a posted Save from somebody the page
  would refuse writes nothing. For somebody who opens the editor and may not edit the trip, it writes ONLY their
  rows onto the trip as stored now (`TripEditorDoor.ownRowsOnto`): the working copy is a whole trip taken when
  the page opened, and saving all of it would put back whatever others changed since.
- Every gate on the page that asks about the trip's organization asks about the STORED trip's
  (`requestScope.gateOrgId`), never the working copy's, which is whatever the Organization row holds. The staff
  dialogs, the event dialog and the "Give someone a role" dialog are rendered only for whoever may use them.
- The trip navigation offers Edit by the same rule (`TripNavReach.opensEditor`), and reads roles IN EFFECT
  (`PrivilegeRules.inEffect`), so the menu never lists a page an inert role cannot open.

Always asked of the stored trip's own organization, never of the host or a parameter: a grant in one
organization opens nothing of another's (`TripEditorDoorTest`).

### Org-wide grants reach their pages

- **Org Finance Viewer** and **Payments Admin** open the organization's Dashboard and its Trips page
  (`OrgCommands.canViewOrgTrips`, `PrivilegeCommands.ORG_HUB_BASES` is every org-scoped base). Each trip there
  links to where that person works: the editor for whoever it opens for, the trip's ledger for a finance viewer,
  else Details (`TripEditorDoor.manageUrl`): the list of the trips their grant covers.
- **REST agrees with the pages.** `GET /api/transactions/trips/{id}` uses the trip ledger page's rule
  (`TripFinanceGate.seesMoney`: the trip's finance roles and its organization's Org Finance Viewers). The
  registration pricing policy (`PUT .../pricing`, and the discount codes in `GET`) is the Registration Admin's,
  like the editor's Registration Pricing row, and so is a changed `regOptions` on `PUT /api/trips/{id}`.

Tests: `PrivilegeRulesTest`, `TripEditorDoorTest`, `ConferenceAccessTest`, `OrgFinanceViewerTest`,
`OrgCommandsTest`, `TripNavCommandsTest`, `TripMenuListingTest`, `RegistrationsResourceTest`.

## Org-scoped privileges

Lodging (2026-09) adds `lodgingAdmin` (org-scoped AND global; display "Lodging Admin") and the per-hotel
`accommodationAdmin` (display "Hotel Operator" since 2026-10-25; the stored base name is unchanged).
Accommodations themselves are GLOBAL, the one exception to the tenancy rule above, and that exception has
exactly two documented extensions: the hotel's Availability calendar (counts and dates) and the Hotel
Operator's Trips tab (trip titles, dates and guest names at THEIR hotel across orgs; never a price or a bill)
-- `docs/lodging.md` "Roles".

`Privilege` scope suffixes are opaque UUIDs; the base name decides whether a row scopes to a trip or an
org (`PrivilegeCommands.TRIP_SCOPED_BASES` / `ORG_SCOPED_BASES` are the authority). Migrated from global
to org scope -- the global variants grant NOTHING anymore; inert global rows can be deleted from the Global
Privileges page once verified:

| Base | Grants (scoped to one org) |
|------|----------------------------|
| `peopleAdmin` | People pages + Manage People for that org's people only; adding, inviting and removing its members; family admin ops over them. Not their balances: that is `viewFinances` (`PeopleReach.ofMoney`) |
| `addTrip` | Creating trips belonging to that org (page and `POST /api/trips` use the same rule); org admins are NOT implied |
| `addConference` | Creating CONFERENCES for that org, and making or unmaking one; org admins are NOT implied, and the org must have the Conferences add-on at use (in no allow-list; "Opt-in features" below, `docs/conference.md`, "Access"); chip name "Conference Creator" |
| `emailAdmin` | Mail-merge bounded to that org's members + its trips' rosters (`MailMerge.send`), that org's email templates, its Messages page (`orgMessages.canManage`), its sending address (`OrgSaveScope.SENDING_ADDRESS`, the settings page's Email tab) and its delivery problems (`MailProblemCommands.mayList`) |
| `paymentsAdmin` | That org's Payment Processors page and Dashboard card: configs, keys, tests, Go live and back, the wallet domain, the default processor (`ProcessorSetupCommands.mayManage`; not removing a config). Also the trip editor's Payment Settings row for that org's trips, and the payment page's sandbox toggle (`PaymentCommands.isPaymentsAdmin`) |
| `editor`, `webdev`, `docAdmin` | That org's own site and documents: Org Editor, Org Web Dev, Documents Admin (see "Org-site roles"; they replaced the org-scoped `contentAdmin`/`mediaAdmin`, which are global-only now) |
| `auditAdmin` | That org's own audit trail -- its site's view and its Dashboard card (also global: every trail); chip name "Audit Viewer" |
| `viewFinances` | Read-only finances of that org's TRIPS: the money pages and the planning money (see "Finance viewers" below); chip name "Org Finance Viewer". Migrated 2026-11, NOT global. Opens the Dashboard and the org's Trips page |
| `storeAdmin` | That org's Store (`docs/store.md`), and only while a site administrator has turned the store on for the org: the open switch, settings, pickup locations and tax, the two store policies, orders, refunds, reports; implies `storeItems`. Org admins are NOT implied. Opt-in, OUTSIDE the allow-list (see "Opt-in features" below); chip name "Store Admin" |
| `storeItems` | That org's Store products and their pictures, nothing else; the same opt-in rule; chip name "Store Catalog Editor" |

`addTx` was deleted outright (its one button now uses `tripFinAdmin@trip`, like its destination always
did). The site-wide privileges, and the ids that are retired, are listed in `docs/privileges.md`.

### Finance viewers: `viewFinances@org` (2026-11)

`viewFinances` was a GLOBAL grant, so one holder opened every organization's trip finance pages (a tenancy
leak; owner decision 2026-11-19: no global form, site admins still see everything). It is now in
`ORG_SCOPED_BASES` only. A holder reads the finances of the trips whose `Trip.orgId` is the organization the
grant names, and of no other organization's; a global row grants nothing anywhere and can be deleted from the
Global Privileges page.

Two read rules live on `action/TripFinanceGate`, and they are deliberately not one:

| Rule | Admits | Asked by |
|------|--------|----------|
| `seesMoney(tripId)` | site admin, `tripFinView@trip`, `viewFinances@{the trip's org}` | the MONEY pages: `trip/tripTransactions`, the Reports dashboard's finance cards, `tripPayments`, `billedVsCost`, `roomInvoice` and its PDF servlet, the balances on `trip/tripContacts`, the Reports tab, `CheckinCommands.canSeeMoney` / `canViewCounts` |
| `canView(tripId)` | `seesMoney`, plus the editors `tripMgr@trip` and `tripFinAdmin@trip` | the planning money: budget, expense report, a balance in a mail merge (`MailMerge` MONEY) or a reminder (`ReminderGate.sight`) |

Merging them would hand every trip manager the travelers' payments. (`tripFinAdmin` carries
`tripFinView`, so a Trip Finance Admin passes `seesMoney` too; a Trip Manager still does not.) Both answer
false for nobody signed in and
for a trip that is unknown or that this site does not serve, whoever asks; the organization is read from the
trip, never from the host or a parameter, and a trip with no organization has no org finance viewers. Pages ask
`#{txCmds.seesMoney(tripId)}` (`TransactionsCommands`), one arity, never a spelled-out `priv.check` union: the
old union's `priv.check('viewFinances', null, ...)` was the global row.

What the grant does NOT open: any trip picker (`TripCommands.getRecentTripsFor` lists nothing for it), a
traveler's ledger page or single ledger rows (`canReadLedgers` stays `tripFinView` / `tripFinAdmin` on the trip;
the trip's ledger over REST, `GET /api/transactions/trips/{id}`, follows `seesMoney`), and any
write. It DOES open the org Dashboard and the org's Trips page (`ORG_HUB_BASES` is every org-scoped
base; each trip there links to its ledger, `tripDoor.manageUrl`), and the allow-list is asked when the grant is USED:
restricting an org later leaves the rows in place but inert until the box is ticked again ("What a grant does").
Tests: `OrgFinanceViewerTest`, and `TripRoleReachPwIT` in the browser suite.

**Going live.** The org-scoped row cannot exist before the deploy, so the people who held the global grant
lose finance viewing from the deploy until they are granted per organization (fail closed). After the deploy,
for each organization: if its `grantablePrivileges` allow-list is set (not "everything"), a site admin adds
`viewFinances` to it on the Privileges tab, or its admins cannot grant it; then the grant is made on the org
People page, to MEMBERS of that organization only (add the person first if they are not one).

**Granting**: org admins grant/revoke org-scoped privileges to their MEMBERS on the org People page
(grantee need not be an org admin), through `OrgCommands.grantOrgPrivilege`/`revokeOrgPrivilege` -- the
server-side enforcement point. Since 2026-08-25 the page uses the trip-editor chip pattern: each member
row shows a chip per held privilege (friendly names -- `OrgCommands.heldOrgPrivs`; every chip carries a
remove X because revocation is deliberately not allow-list-checked) plus a "+ Add privilege" overlay
(`addableOrgPrivs`/`addableOrgPrivsFor` -- allow-list minus held). Losing the last chip never drops the
row: org membership is explicit, ended only by the Remove link under the member's name, which renders
only when removal can succeed (not an org admin, on none of the org's trips) and confirms first. Org
admin itself is a confirmed checkbox in its own column; `setOrgAdmin` refuses to revoke the org's LAST
admin. Leaving an org revokes its org-scoped privileges AND every trip role held on the org's trips
(`removeMember`; the trip roles since 2026-11-12: `setTripRole` grants to members only, so the role was bounded
by the membership, and staff who are not travelers are on no roster and so were never caught by the next rule;
their Editor, Finance and Registration access used to outlive the removal). A
member on one of the org's trips cannot be removed at all. Trip roles (Trip Manager, Trip Finance Admin,
Trip Finance Viewer, Trip Viewer, Chat Moderator, Registration Admin, Check-in Staff) are granted on
`trip/edit.jsf` by site admins OR the owning org's admins, through `OrgCommands.setTripRole`. Since 2026-08-24
that page's "Trip roles" section is a chip roster: one row per role holder, a chip per held role with its
description under it and a remove control for whoever may assign roles (`OrgCommands.heldTripRoles`), a
per-row "+ Add role" chip opening a shared role-picker overlay (`addableTripRoles`/`addableRolesFor`),
and a "Give someone a role" dialog (person autocomplete + role, with the picked role's description).

**Trip Viewer (`tripView`) no longer opens anyone's FULL itinerary** (2026-11-01, owner decision). The full page
(`trip/itinerary.xhtml` and its print page: private notes, room, stay dates, registration) is for the person,
their family manager, a Trip Manager (`tripMgr`) and a site admin. A Trip Viewer sees another
traveler's itinerary as a fellow traveler does: the shared event data on `trip/sharedItinerary.xhtml`, and only
when the trip shares itineraries and the person has not opted out (`docs/shared-itineraries.md`).

**Tenancy on the manager surfaces** (2026-08-24): the "Give someone a role" dialog's autocomplete is
`OrgCommands.completeTripManagerCandidates` -- the trip's org MEMBERS only, resolved from the page's pinned
`viewScope.theTripId`, and empty for callers who may not manage the trip's roles (the completion endpoint is POSTable
without the dialog, so authorization lives on the data source). Never wire a people picker on an org-owned page to the
global `people.searchPeople`. The shared multi-select picker (`WEB-INF/selectPeople.xhtml`: Batch Transactions, the To
do editor, the privilege editors) searches through `people.searchCandidatesOnTrip`, which since 2026-11-12 is bounded
for anyone but a site admin: a trip's Finance Admin on Batch Transactions could type any tenant's email or cell number,
get the name back, and bind a money row to that person. The bound is `OrgCommands.pickerScope(tripId)`: on a page that
belongs to one trip where the caller holds a role, the members of that trip's organization (the organization that owns
the page's data); anywhere else the members of the caller's own organizations (`OrgCommands.fellowMembersOf`, THE one
"shares an organization with me" set, which the photo mention typeahead searches too). That set is searched IN MEMORY,
by name and by what each person shares with everyone. Never filter a window of the site-wide people index down to an
organization instead: the index is read in token order across every tenant, so other organizations' matches fill the
window and the caller's own colleague is never found (`people.adminSearch` dropped that shape for the same reason, and
`GET /api/people?q=` is that search). People already selected stay offered whatever their org; the page's own rule put
them there. The picker is a convenience, not the rule: Batch Transactions' save (`txCmds.saveGroupTx`) refuses a member
being added whom the caller may not charge on that trip (`TripFinanceGate.mayCharge`), and keeps a member who already
has a row while that row is on the trip's books (`TransactionsCommands.mayKeepInGroup`, the one rule `POST
/api/transactions/groups` asks too). `setTripRole` enforces the same boundary server-side: grants require membership in
the trip's org (site admins included, the `grantOrgPrivilege` stance); revokes stay open so a departed member's stale
role remains removable. Org-less trips are site-admin-only and keep the global search.

**Trips are listed by organization** (owner, 2026-12-01; `docs/caching.md`, "The trip lists, per organization").
There is no site-wide trip list. `DAO.listTrips` and `DAO.listTripsForPerson` take an `OrgSet`, which only a
factory that checks the caller builds: `OrgSet.one(orgId, caller, Need)` (the org's Trips page, its waivers, mail
merge, member removal, its media library's "used by"), `OrgSet.ofTrip` (a trip's own editors' copy menus and the
budget's clone list, each still checking every source trip), `OrgSet.ofPerson` (a person's own trips: whole for
themselves, their household and a site admin, only the orgs whose hub or people pages a staff caller may open),
`OrgSet.reachableHere` (the menus, the public listings, REST `GET /api/trips`) and `OrgSet.peopleReach` (the admin
people pages). Every organization at once is `OrgSet.all(SystemAuthority)`, allow-listed in `ArchitectureTest`:
the chat digest and reminder schedulers, Discover, account deletion and the migration CLIs. A list is exact per org:
an org's older trips are never crowded out by another org's newer ones, as the old site-wide 400 to 1000 trip
windows did. Two rules hold on every trip save (`TripDAO.saveTrip`): a trip has an organization, and a person on its
roster is a member of it (`org_members`); the roster-adding paths (registration, checkout, the admin's Confirm, the
conference import) make the person a member first. A move to another org needs an admin of both orgs, from the
editor as from REST, and takes the roster along: everyone on it who is not yet a member of the new org joins it
(`TripMoveJoins`, owner 2026-12-01).

**Trip pickers are tenancy-bound too** (2026-11-14). A trip menu lists `TripCommands.getRecentTripsFor(privilege,
n)`, never the unfiltered `getRecentTrips(n)`: a site admin gets every trip the host reaches; anyone else only
the recent trips on which they hold the trip-scoped `privilege`, which is the page's own gate, and no site-wide
privilege lists them all. The Batch Transactions Trip menu passes `tripFinAdmin`, the Trip Privileges page (a
site admin's) passes none, and `selectPeople.xhtml`'s trip filter its host page's `viewScope.reqPriv`. They
listed the whole
site before, so on a shared host one org's trip Finance Admin read every sharing tenant's trip titles, and through
a picked trip, its roster. A picked trip's roster and events load through `getPickableTrip(privilege, id)`, which
answers the blank trip for one the caller may not pick (the menu's validation already refuses an id it did not
list). Batch Transactions' menu is `getRecentTripsWith(privilege, n, viewScope.openedTripId)`: the trip the editor
was OPENED for (pinned once in initPage) stays a choice even past the recent 100, or the menu would post its first
option ("none") and the save would drop the trip; keyed on the pinned id rather than the menu's live value, so
moving the menu away and back still validates.

**A person's trips and ledger rows on the admin people pages: ONE reach** (`PeopleReach`, 2026-11-14). A site admin
sees everything, rows with no organization included; anyone else sees only the organizations they hold
`peopleAdmin` in (being an organization's admin reaches none of it), and never a row with no organization. Membership
alone reaches
nothing: it is self-grantable (choosing a default organization in the app, registering for one of the
organization's trips), so a people admin of one organization who joined another as a plain member would otherwise
read that organization's trips and balances. The pages' gate is per subject (`canAdminPerson`: `peopleAdmin` in an
organization the SUBJECT belongs to), so a people admin reaches a member who also belongs to another organization,
and these lists are what keep that organization's data out of view. Every list built on it:
- a person's trips on the People page's Trips column and the admin person page's Trips list: ONE helper,
  `TripCommands.getTripsForUserInPeopleReach(id)`, site-gated like every trip list, so a hosted organization's
  trip, whose link opens blank on another host, is left out on both alike (the People page's column skipped the
  site gate until 2026-11-15);
- Manage People's merge comparison is the one exception: there a person's trips are the evidence for which record
  to keep, so it lists `getTripsForUserInPeopleReachOnAnySite(id)` (the same reach, no site gate) and names a trip
  this site does not serve (`reachesThisSite`) as plain text marked "(other site)", with no link;
- the admin person page's Registrations list: `TripCommands.getRecentTripsInPeopleReach(n)`, site-gated too;
- the admin person page's transaction count and balance per organization: `LedgerCommands.orgBalances`, which
  lists staff only the organizations they hold `viewFinances` in: a People Admin reads a person's record, not
  their money, and is told so (`LedgerCommands.moneyWithheld`) where "No transactions" would be untrue. The
  Remove and Merge screens ask the same of each amount (`PeopleReach.ofMoney`, `docs/person-delete.md`).

The reach is built once per request and viewer (`PeopleReach.of` memoizes it in the Faces request map), since the
People page asks for it on every row and each build walks every organization.

The Registrations list and the org Trips page (`getTripsForOrg`) read the organization's own trip index
(`DAO.listTrips` over `OrgSet.one`), so other tenants' trips never push the viewer's own out; both keep the
latest-ending trips under their cap, an undated (ongoing) trip ranking as ending last, as the index scores it.
`medjugorje/webtest/.../TripPickerPolicyIT` fails a page that calls `trip.getRecentTrips(` (its allow-list is now
empty: the health probe asks `trip.tripListsReady()`), and an `admin/` page that calls `trip.getTripsForUser(`.

`registrationAdmin@trip` (display name "Registration Admin") opens the trip's Registrations tab and the
whole `admin/tripRegistrations.jsf` page -- approve, move, rooms, approval mail -- for non-site-admins
(user decision 2026-08-24: visibility means full page use). The navigation's entry (`TripNavCommands`), the page's
`reqPriv` door, and the REST roster (`RegistrationsResource.isTripStaff`) all honor it; it deliberately
does NOT light up the other trip pages, the way an invited chat guest gets exactly Chat and Photos.
Over REST the same pair (site admin, `registrationAdmin@trip`; `CheckoutCommands.canAdminister`) is the
only one that WRITES registrations it does not own: status changes, another traveler's answers, a paid
answer, a room (`RegistrationsResource.mayAdministerRegistrations`, 2026-11-12). `isTripStaff` there is a
read gate; it used to gate those writes, which let a Viewer or an Editor Admin approve registrations.

**What a trip role does NOT reach over REST** (2026-11-12, audit fixes; each is one rule in one place):
- A role on a trip is a role over ITS travelers. `GET /api/people/{id}?trip=` raises the redaction level
  for `tripMgr` / `tripView` only when the person is on that trip (`TripCommands.isOnTrip`).
- `tripMgr` does not move a trip between organizations: `PUT /api/trips/{id}` refuses a different `orgId`
  unless the caller is a site admin or administers both organizations (`OrgCommands.canManageOrg`).
- `tripMgr` does not read or write the trip's payment settings; that is `paymentsAdmin@org`
  (`PaymentCommands.isPaymentsAdmin`, `docs/payments.md`).
- Trip Viewer (`tripView`) is a READ role everywhere on the API: it no longer creates or edits to-do's, edits
  other people's to-do statuses, changes registrations, assigns rooms or receives discount codes.

`checkinStaff@trip` (display name "Check-in Staff", 2026-11, `docs/conference.md`) is the event check-in role:
looking up registrants and tickets and checking people in, nothing else. An org whose allow-list is set must tick
it before it can be granted. The trip editor offers it on conferences only (`OrgCommands.offeredOn`).

`tripMgr@trip` also edits that trip's public CONFERENCE page (`page:trip:{id}:home`, `docs/conference.md`), the
one trip role that edits content; the trip's org's Org Editors edit it too (below).

A hotel's OWN staff are not a trip role at all since 2026-10-25: they are **Hotel Operators**
(`accommodationAdmin` scoped to the hotel's UUID), granted on the hotel page's "Hotel operators" roster and
never through the Trip roles roster or any privilege editor. An operator gets the Assignments board of
EVERY trip with a lodging option or an active stay at their hotel (`LodgingAccess.canAssign`, scoped per
hotel by `canAssignAt`), the hotel's inventory and blocks, and the hotel page's Trips tab with the guests
named; the Offers and Reservations tabs, every price and bill, and every other hotel stay closed to them.
The trip-scoped "Lodging Manager" role (2026-09-07), which granted one trip's board, is RETIRED
(`docs/privileges.md`, "Retired ids"): it has no constant and is in no base list, `OrgCommands.tripRoleName`
answers null for it, and an org's `grantablePrivileges` allow-list does not list it. Why: the hotel is
the constant and the trips come and go, so a per-trip grant was one more step somebody forgot for every new
trip at the same hotel. Details and the tenancy extension that comes with naming guests: `lodging.md`
"Roles".

**Creating a trip** stamps `openToPublic=false` (never public until chosen) and auto-grants the creator
their standard roles on the new trip -- `tripMgr` (Trip Manager), `tripView` (Trip Viewer), and
`registrationAdmin` -- via `OrgCommands.grantCreatorTripRoles`, called only from the create paths (page
save, REST POST). It deliberately skips the org-admin gate (an `addTrip@org` creator is usually not an org
admin) but the org's allow-list still bounds it: withheld roles surface in a warning dialog on the create
page, and a `[support:trip-roles]` notice (no duplicate guard -- one per trip) goes to the support channel
so a site admin can adjust the allow-list (a site admin too grants only what it offers, and creating as one
is bounded the same way). A create-save then continues to
`/trip/edit.jsf?id=` (or the itinerary when Trip Manager itself was withheld). On that editor, the
settings rows answer to per-trip roles rather than `showAll` (a row with no role of its own
answers to `requestScope.canEditTrip`, and the page opens for each row's owner; "The trip editor's
door"): the trip TITLE (`tripMgr`, so a creator can
name the trip they just made), "Show on homepage?" (`tripMgr`), Edit Registration Options
(`registrationAdmin`), Payment Settings (the org's `paymentsAdmin`, since 2026-11-02; it was `tripFinAdmin`),
"Enable Trip Chat?" (`chatMgr`) -- the dialogs themselves render only for their gate's holders, which is also the
decode-time refusal for forged submits. Three rows render only when they offer a choice (2026-11-02): Kind for a
Conference Creator while the Conferences add-on is on (`TripCommands.canChooseKind`), Organization
when the viewer manages more than one org
(`OrgCommands.canChooseOrg`; never while creating), and Registration Pricing's dialog link once the trip resolves to
a payment processor (`CheckoutCommands.isPayable`) or already requires payment. Without a processor the pricing
cell says why and offers a payments admin the Payment Settings dialog; an org with no enabled processor gets a
note on Payment Settings whose link, for whoever may manage the org's processors (`procSetup.mayManage`: the
org's `paymentsAdmin`), leads to `admin/orgProcessors.jsf` behind a leave prompt (`payProcGoDlg`),
since leaving the editor discards the draft.

**Who sees a trip in the Trips menu** (2026-12-30). A trip that is "Show on homepage" (`openToPublic`) is
listed for everybody. A trip that is not is listed only for somebody with a part in it: a site admin, a person
on its roster or managing someone who is, an admin of the trip's OWN organization, and a MEMBER of that
organization who holds any trip role on it (`PrivilegeCommands.TRIP_SCOPED_BASES`: Trip Manager, the two finance
roles, Trip Viewer, Chat Moderator, Registration Admin, Check-in Staff), counted only while it is in effect
(an inert role lists nothing). An org-level grant alone (Payments Admin, Org
Editor, People Admin) is no part in a trip and lists nothing; neither does being an admin of another
organization. Before this the menu asked only "public, on the roster, or a site admin", so somebody running a
trip that is not public yet, and not on its roster, could not find it without its link. The rule is ONE method,
`TripNavCommands.showsInMenu` (`#{tripNav.showsInMenu(aTrip)}`), asked by `WEB-INF/menu/trips.xhtml` and
`trip/trips.xhtml`.

- **A role counts only for a member of the trip's current organization.** Nothing names one organization's
  trip to a person who belongs only to another. The menu asks membership first (`TripNavReach.memberOf`, once
  per organization and request) and reads no role for a non-member. A trip with no organization counts no
  role.
- **On top of the site's rule, never in place of it.** The lists it walks are
  `TripCommands.getMenuTrips/getMenuOldTrips`, already narrowed to what this site may name ("Organization
  sites" below), so a role on another organization's trip lists nothing on this organization's site.
- **Where the entry leads** is `TripNavCommands.menuUrl`: the first of the trip's Overview, People and Details
  pages that admits the person (Overview for the roster and a Viewer, Details for a role that opens
  neither), else the public address (`publicTripUrl`).
- **Cost.** The menu is drawn on every page, so the rule asks the roster first and then reads the trip's roles
  ONCE, tolerating the near cache (`TripNavReach.rolesOn`): a grant made on the site shows at once, one written
  behind the server's back shows once the near cache has checked, and every page still admits by its own fresh
  rule. With the shared cache off or failing, a read of one trip's roles is a scan of the whole privilege table
  (`PartitionScanCache.servesPartitions` says so after the first read), and a failed read would fail again for
  the next trip: the menu then stops asking for the rest of the request and lists by roster and organization
  alone, so a page costs at most one such read however many trips it lists.
- The REST listings are unchanged (`GET /api/trips?filter=mine` stays roster-only, `api-contract.md`).

**Trip staff are people** (2026-08-24): `Trip.facilitatorIds`/`directorIds` (lists of `Person.Id`)
supersede the deprecated free-form `facilitators`/`director` strings. The hand-written
`getFacilitators()`/`getDirector()` resolve ids to comma-joined names (legacy string only when no ids),
and are `@JsonIgnore` so the stored legacy string never gets overwritten by resolved names on save. The
registration popup (`joinTrip.xhtml`) renders the facilitators' name/phone/email as its contact block --
no hardcoded tenant contact -- and its OK returns to the trip. The trip editor edits both lists through ONE
dialog per role (`WEB-INF/tripStaffDialog.xhtml`, 2026-11-02): pick members of the trip's org first, or type
names for people without an account (the legacy string, shown only while nobody is picked); the row beside
"edit" previews the home page's own line. The home page calls facilitators "Coordinators", and so does the
editor.

**Picking staff takes People Admin** (owner, 2026-11-26): the staff dialogs search people, so they are for holders of
`peopleAdmin` in the trip's organization (and site admins) only, through `TripStaffCommands` (`#{tripStaff}`). Being
the org's admin is not enough by itself (an org admin can grant it to themselves). For anyone else the dialog is not
rendered at all and the row's "edit" opens a dialog naming the privilege and who to ask. The search, add and remove
each re-check it, add also refuses a non-member (the person converter loads any id), and every answer reads the trip
through `TripEditDrafts.editorTrip`: the STORED trip when editing, the caller's own draft when creating (no id is
pinned yet).

**Adding members** (org People page): site admins keep the whole-directory autocomplete; org admins and
People Admins (`canManageMembers`) add by EXACT email address instead (`OrgCommands.addMemberByEmail`) -- a name
typeahead across every account
leaked other tenants' people. An address with no account offers an invite dialog: `sendOrgInvite` mails
the `org-invite` MAIL template (From/base-URL from the `reg.mail.*` settings, Reply-To the org's contact
email). Invites are STATELESS by design -- nothing is recorded, no membership is pre-granted; the admin
adds the address again once the account exists, and an account that appears between check and send
folds into a plain add.

**The invite link lands on the login page** (2026-09-01, `OrgCommands.inviteLoginUrl`):
`{siteUrl}/account/login.jsf?email={invitee}` -- the org's own site when it has one. The old link went
straight to `createAccount.jsf`, which was wrong the moment an account existed by the time the mail was
opened. `login.xhtml` reads `?email=` into `requestScope.loginEmail` (a query-param read on a GET -- no
session until Next posts, the issue-19 rule), pre-fills the field, and Next decides: an existing account
goes to the password/code/passkey step, an unknown address continues to Create Account with the email
carried over (`sessionScope.loginEmail`, the first session write of the flow). Because the visitor is on
the org's site, the sign-up self-join below still applies. The template token keeps its
`createAccountUrl` name, so installed rows need no re-install; the starter's link text is now "Sign in or
create your account" (an installed row keeps its old wording until edited).

**Nobody creates a person from an admin page.** The People Manager's "New Person" button is gone
(2026-09-01): a person comes into being by signing up -- where they read the privacy and legal text
themselves -- by a family manager's add-member flow, or through `POST /api/people`. The profile editor
(`account/person.xhtml`) saves through `PersonCommands.saveProfile`, which refuses a person no row
exists for: `?id=<unknown>` used to hand an admin a blank Person under a fresh id whose Save created a
junk row.

## Changing how someone signs in (2026-11-12)

`OrgCommands.canAdminPerson` is reach over a person's PROFILE: site admin, or `peopleAdmin` in ANY organization
the person belongs to. It follows membership, and membership can be imposed: an org admin or a People Admin adds
any existing account by its address (`addMemberByEmail`), a registration joins the traveler to the trip's org,
and an org admin can grant themselves `peopleAdmin`. A membership row (`org_members`: organization, person, the
day) does not say who made it; only the audit trail's sentence does, and no rule reads that. That reach is kept
for reading and editing the profile (owner decision, 2026-11). It is NOT enough to change how the person signs
in, because that is taking the account: sign-in codes are mailed to the address on the person row, and a code
redeemed at an address with no login creates one.

`OrgCommands.canChangeSignInOf(subject)` is the one rule, asked by every path below. True for the person
themselves and for a site admin. For anyone else, ALL of:

- `canAdminPerson(subject)`;
- the subject is not a site admin (the role on their own stored login row; a login that cannot be read counts
  as one);
- the subject holds no site-wide privilege (a GLOBAL row of any name, such as `configAdmin` or the site
  deployer; rows that cannot be read count as held). Those sit on an ordinary "user" login, and whoever signs
  in as one of them reaches every organization;
- the caller is an admin of, AND holds `peopleAdmin` in, EVERY organization the subject belongs to
  (`PeopleReach.runsEveryOrgOf`), so another tenant's member is never one organization's to re-key, and People
  Admin alone re-keys nobody: its holder can add any account to the organization, so on that privilege alone
  adding an account would be the way to take it. A site admin changes the sign-in of anyone else;
- for every organization the subject administers (`Organization.adminIds`), the caller may manage that
  organization (`canManageOrg`), so a people admin cannot take over their own org's admin.

A refusal is an ordinary refused outcome with one sentence, the same on every edge
(`PersonCommands.signInChangeRefused()`): "Changing how this person signs in takes a site administrator."

| Path | Where it is enforced |
|------|----------------------|
| A profile save that changes, clears or first sets another person's email (Manage People's Save Person 1, `account/person.xhtml`, any bean that saves a person) | `PersonCommands.savePerson` via `signInChangeRefusal`: every person save funnels through it. Changing or clearing needs the rule; a FIRST address also passes for the person's family manager (`canAddEmailFor`, `docs/family-accounts.md`) |
| `PUT /api/people/{id}` with an `email` | the same check with the request's own caller, answered 403 `FORBIDDEN` before anything is saved |
| Moving the login to the new address (`PassCommands.setEmail`, Manage People) | the rule, before any credential is read or written |
| Removing a login (`PassCommands.deleteCreds`, Manage People's delete and its save) | the rule, on the login's OWNER; a refusal is audited as a failed `DELETE_CREDS` |
| Deleting a person who has a login of their own (Manage People's delete, through `savePerson`) | the rule; a person with no login (a created child, a lodging contact) is deleted on profile reach as before |
| A family manager deleting a member (`FamilyCommands.deleteFamilyMemberOutcome`) | never a manager or someone with their own login, for anyone (`docs/family-accounts.md`) |
| Passkeys and signed-in devices | only ever the session's own person (`PasskeyResource`, `AuthResource.sessions`), and refused while that session is View As (`docs/api-tokens.md`) |

Not on the list because nobody can do them to another person at all: setting a password (it takes the current
password, or the one-shot flag an emailed code leaves on the person's OWN session; the admin set-password page
is gone), and sending a sign-in code (it goes to the address typed at the login page, and only its mailbox can
read it).

Two things follow for the pages. Manage People still OPENS for a people admin on profile reach, and its Save
is refused only when the address changed, with the sentence above. And `viewScope.credsAdminView` only lets
that page's view read a login row by address (the User Type line, the re-key); it authorizes nothing by
itself.

## Email addresses (the Settings section, 2026-08-24)

Every address the application sends **with** (From) or **to** (recipient / Reply-To) is a
`KnownSettings` slot resolved by `MailAddressCommands` (`#{mailAddr}`). A slot's stored value is either
the sentinel `site` (the Site email setting), the sentinel `org` (the owning organization's contact
email from its org Profile page, **falling back to the Site email**; only slots with a trip in hand),
or a literal address. The admin Settings page renders the "Email addresses" section with a mode widget
instead of raw text; its From composer is display-name + local-part + a domain dropdown fed by
`MailCommands.siteVerifiedDomains()` (live from SES, ten-minute memo, fixed fake list in local
mode; needs `ses:ListIdentities` + `ses:GetIdentityVerificationAttributes` on the task role).

Rules that outlast the UI:

- **A From slot's `org` is the organization's SENDING address**, never its contact email ("The
  organization's sending address" below): resolved only where the organization is in hand
  (`tripFrom`/`orgFrom`/`tripFromFor`); `from(def)` alone, with no organization to ask, resolves it as `site`.
  Registration, registration-notice, transaction-notice and chat From default to `org` (2026-12-08).
- **Recipients/Reply-To take any well-formed address** -- an org's contact email is often external. SES
  verifies only the From and the envelope sender (ReturnPath), never a Reply-To (proved against the SES
  mailbox simulator, 2026-12-08).
- **ReturnPath is never set** (`MailCommands.send`). It once copied the Reply-To, so every traveler mail of
  an organization whose contact sat off the verified domains failed with "Email address is not verified".
  Unset, SES handles bounces on the identity's MAIL FROM domain and forwards its notice to the From.
- Senders resolve through `MailAddressCommands.from(def)` / `.recipient(def, trip)` /
  `.replyTo(def, trip)` (pages: `mailAddr.fromFor/recipientFor/replyToFor` with the setting key) --
  **never read these settings raw**: the value may be a sentinel, not an address.
- Slot registry: `MailAddressCommands.SLOTS`. Adding a sendable address = a `SettingDef` in the
  Email addresses section + one `Slot` entry; the page renders it automatically.

## Sending domains: every From is composed, never typed (2026-08-25)

The Settings section's composer shape is now the **only** way a From address is entered anywhere.
`/WEB-INF/mailFromComposer.xhtml` is that one editor -- display name, mailbox, and a **dropdown** of
allowed domains -- used by the admin Settings section, the mail merge (`admin/mailMerge.xhtml`), and the
trip Payment Settings dialog (`WEB-INF/tripPaymentDialog.xhtml`). The free-text From boxes those last
two carried are gone: they accepted any domain and the send then failed at SES with nothing on screen
explaining why.

**Who may use which domain (2026-11-13).** A domain is either SHARED (`KnownSettings.MAIL_SHARED_DOMAINS`,
`mail.sharedDomains`, default `unitetrip.com, visitqueenofpeace.com`: every organization may send from it) or
ONE organization's own, its custom domain (`Organization.customDomain`, "Custom domains" below): only that
org may send from it. An org's **candidates** (`OrgCommands.candidateDomains`) are the shared domains plus its
own domain, as SES verifies them now; a verified domain that is neither shared nor anyone's custom domain is
offered to NOBODY, so verifying a customer's domain in SES never lends it to every tenant. Site-level mail (the
Settings page's Email addresses, `payment.mail.from`, an org-less trip) gets the shared domains only, because it
goes out for every organization (`MailAddressCommands.sharedOnly`). A site admin's mail merge on an org's own
site mails as that org (`mailingOrg`), and on a shared host as the site.

Within its candidates, the dropdown offers what the **per-org allow-list**, `Organization.mailDomains`, allows:

- `null` OR **empty** = never narrowed: every candidate domain is offered. Unlike
  `grantablePrivileges`, empty is NOT "nothing allowed" -- an org that may send from no domain cannot
  send at all, so restriction is only ever expressed by listing the domains that ARE allowed. No
  migration was needed and no existing org changed behavior.
- The list is **site-admin only** (it decides which tenant may send as which domain). It is edited on
  `admin/organizations.jsf` and on the settings page's Email tab (disabled there for everyone else); both render
  `/WEB-INF/orgMailDomainFields.xhtml`, and `OrgCommands.saveOrgEdits` / `saveOrgMailDomains` silently
  **ignore** the field for a non-site-admin rather than refusing the post, which is what makes one shared
  include safe for both.
- `Organization.defaultMailDomain` is the org's own choice (its Org Web Devs') among what it is allowed; it only
  preselects a dropdown, so it is not an authorization control. It is dropped whenever the allow-list
  stops permitting it -- a preselected item the dropdown does not offer silently posts back as the first
  option, which is how a From address changes with nobody touching it.
- Effective list = the allow-list narrowed to the candidates, i.e. to what SES verifies **right now** and to
  the org's own and the shared domains (`OrgCommands.mailDomains(orgId)` / `.mailDomainsForTrip(trip)`); a
  domain dropped in SES, or another org's domain still named in a stale list, is not offered.

Enforcement is server-side, not just in the widget: `MailMerge.send` refuses a From outside
`mergeMailDomains()`, and `applyPaymentFrom` refuses one outside the owning org's list, leaving the
working config untouched rather than half-applied.

**Mail merge seeding.** The From seeds with the mailing org's sending address (below), else the Site email;
the Reply-To seeds with the org's contact address, so replies reach a person whatever the From is. A site
admin gets no org seeding at all (`mailingOrg()` returns null for them deliberately: holding emailAdmin
everywhere would otherwise make one arbitrary tenant stand in for the whole site).

## The organization's sending address (2026-12-08)

Before this, an organization whose contact email sat off the verified domains mailed travelers as the SITE,
and (through a Return-Path bug, since fixed) often did not mail them at all. Now every organization has an
address of its own, and `OrgSendingAddress` (`#{orgMail}`) is the one place that decides it.

- **The alias.** Every organization with a slug has `<slug>@<site.orgsites.baseDomain>`, verified with that
  domain. It is always offered to its organization (`withAliasDomain`), whatever the domain allow-list says:
  the allow-list narrows what a composer offers, it cannot take away an organization's own identity.
- **The choice** (`Organization.mailFromMode`, the Email tab): the Contact Email, the alias, or the shared
  `no-reply@`, picked by the organization's Email Admins (`OrgSendingAddress.mayChoose`); a site admin may also
  set a custom From
  (`Organization.mailFrom`). Unset is automatic: the Contact Email when it is sendable, else the alias.
  A stored choice that stops being sendable falls back to automatic instead of failing every send. Mail goes
  out as `Org Name <address>`; the Reply-To stays the contact email.
- **The stored choice round-trips a Save.** The Email tab posts its choice on every Save (its domains share the
  button), and a radio group with nothing checked posts automatic. So `choices` always offers the stored choice,
  enabled, even a Contact Email that has lapsed or an alias whose slug is gone, and shows an Email Admin a site
  admin's Custom labeled with its address; and `saveSendingChoice` treats the stored choice coming back as "leave
  it alone": no sendability check, nothing written. Only a site admin's Custom is composed again (that is how
  they edit the address); an Email Admin can never pick Custom when it is not already the choice. Saving any
  choice other than Custom clears `mailFrom`, so its forwarding route and its name on the base domain are
  released on the next reconcile.
- **A sendable Contact Email** is verified in SES (its domain, or the address itself, which SES verifies one
  mailbox at a time: `MailCommands.siteVerifiedAddresses`) AND is the organization's: on its own custom
  domain, or on `Organization.mailAddresses`, the exact-address allow-list only a site admin edits. Verified
  alone is not enough: SES verifies an identity for the whole account, so an organization could otherwise name
  another tenant's address, or the site owner's, as their contact and send as it.
- **Tenancy on the base domain** (`fromProblem`, checked by `isOrgFromSendable` and `isMergeFromSendable`
  and therefore by every edge that takes a From): an organization may send there only as its alias, its
  custom address, or `no-reply`. Every other mailbox is refused, unclaimed ones included: a free name today
  may be another organization's slug tomorrow. Composers refuse with a growl (`checked`); a stored From that
  breaks the rule is replaced at send time and logged, like any unsendable payment From.
- **Reserved names.** No alias, custom address or slug may be a role mailbox (postmaster, abuse, no-reply,
  ...: `RESERVED_LOCAL_PARTS`) or one of the deployment's own forwarding routes on the base domain, which
  reach the app at run time from the inbound sync status (they are account data, so never in this repo).
  `applySlug` refuses a slug whose alias would be one, or would be another organization's custom address; an
  UNCHANGED slug is not re-checked, since the list grows at run time: such an organization simply has no alias.
- **Forwarding.** Mail to an alias (and to a custom address on the base domain) is forwarded to the
  organization's contact email by the receiving side, which `mail.MailRoutes` keeps in step with
  `inboundRoutes` after every organization save and at startup. An organization with no contact, or with a
  contact on the base domain (a forward to ourselves would loop), has an alias that receives nothing; the
  Email tab says so. Bounce notices reach the organization this way too: SES forwards them to the From.
- **The routes table.** `mail.MailRoutes` writes `mail_routes` (PK `address`; one row per forwarded address with
  `orgId`, `target`, `updated`), and the receiving side reads nothing else. A sync Lambda on the table's stream
  rebuilds the receipt rule and writes the `#status` row, which the app only reads: for the deployment's static
  forwarding names, and for the site admins' Mail forwarding panel on Organizations, with its Resync button. A put
  succeeds only while the address is free or already the organization's own, so an address passes to another
  organization only after its holder gives it up (a slug change releases it on the next run). A run changes
  nothing while SES does not list the base domain as verified, or when no organizations could be read: either
  would make every route look unwanted.
- **Where it is used.** Registration received/approved/cancelled and the office notices, chat mail and the
  digest, transaction notices, the org invite, expense reports, the mail-merge seed, and the payment ladder
  (the org rung's From, `OrgCommands.orgPaymentFrom`: the org's payment default while sendable, then this
  address; then the site's, `payments.md`).


## The per-org allow-list

`Organization.grantablePrivileges` bounds what an org may grant (both trip roles and org-scoped bases):

- `null` (never set, or every box ticked: `setGrantablePrivileges` stores all-ticked as null, so a base added
  later is offered too) = **everything allowed** -- existing orgs needed no migration; restriction is an
  explicit site-admin act on the organization settings page's **Privileges tab**
  (`orgConfig.jsf?orgId=…&tab=privileges`, moved there from `admin/organizations.jsf` 2026-10-29, which
  now only links to it). An org admin sees the same checkboxes read-only with "Only a site administrator
  can change this": the list is what their plan includes, so they should see it without being able to
  widen it. Under each box, as text, is what the privilege does (`PrivilegeCommands.baseDescription`).
- An EMPTY list = nothing grantable. The getter deliberately never lazy-inits (unlike `paymentDefaults`),
  because that distinction is load-bearing.
- Enforced server-side in `grantOrgPrivilege` and `setTripRole` and reflected in the same
  `grantableOrgPrivileges`/`grantableTripBases` lists the pages render from, so UI and enforcement cannot
  drift. A site admin grants only what the list offers too, and the list is asked at USE as
  well: a grant whose box is unticked is kept but INERT for everyone (`PrivilegeCommands.check`), shown struck
  out with "Not in effect", and works again when the box is ticked. Revocation is never allow-list-checked
  (stale grants must stay removable).
- Before an untick is saved, `AllowListImpact` (`#{allowImpact}`) names who would be stopped and the page asks
  first (`stopAskDlg` on `orgConfig.xhtml`).

## Opt-in features (2026-12)

A feature (an "add-on") that is OFF for every organization until a site administrator turns it on. Today there
are two: the Store (`docs/store.md`, "Access") and Conferences (`docs/conference.md`, "Access").

- **`Organization.optInFeatures`** is a set of feature names (`Organization.FEATURE_STORE` = `store`,
  `FEATURE_CONFERENCES` = `conferences`), empty by
  default: never null from the getter, absent from the row when empty, asked through `hasFeature(feature)`. Unlike
  `grantablePrivileges` it has no "null means everything".
- **`PrivilegeCommands.OPT_IN_BASES`** are the org-scoped bases that belong to an opt-in feature: `storeAdmin`,
  `storeItems` and `addConference` (derived from `Organization`'s map of base to feature,
  `Organization.isOptInBase`). They are in
  `ORG_SCOPED_BASES`, so the hub, the People page chips and the privilege summaries pick them up like any other.
- **Why they are outside the allow-list.** A never-set allow-list allows everything, which is nearly every
  organization. Inside the list, the store would have been grantable everywhere the day it shipped. So
  `Organization.mayGrant(base)` answers `hasFeature(...)` for an opt-in base, whatever the list holds;
  `allGrantableBases()`, the allow-list checkboxes and `setGrantablePrivileges` leave them out (there is no
  "ticked but off" state); `grantableOrgPrivileges` and the People page's "Add privilege" list offer them exactly
  while the feature is on; and `grantOrgPrivilege` refuses one for an organization without the feature even from a
  site administrator, as it refuses any base the organization does not offer. Revoking stays unchecked.
- **Who flips it.** `StoreAccess.setStoreAvailable(orgId, on)` for the Store and `OrgFeatures.setConferences(orgId,
  on)` for Conferences, site administrators only: each writes that ONE field
  on a fresh read of the organization's row (the `setGrantablePrivileges` shape) and audits it as an
  `ORGANIZATION` change. They are the field's only writers: `saveAuthorized`, the door of every edited-copy save
  (`OrgSaveScope` included), copies the stored value over whatever the edited copy holds. The switches are on the
  Privileges tab of `orgConfig.jsf`, in their own "Add-ons" group outside the allow-list's panel, each add-on a
  row with its own Save, so none rides that list's Save or another's; an org admin sees them read-only.
- **Conferences off stops every Conference Creator at once**: `addConference` follows the add-on alone, so its
  grants stay, inert. When somebody holds one the page asks first, naming them (`AllowListImpact`, `stopAskDlg`).
- **Withdrawing it closes the store at once.** `StoreAccess.isAvailable` is asked at every use, with no site-admin
  bypass: the menu row, the storefront and checkout go with the same request, and the page asks before turning
  off a store that is open. Orders, their ledger rows and the grants stay. The grants are inert (the two store
  gates answer false) but a chip already held still shows on People, struck out, and stays removable. The
  Privileges tab's holder list keeps an add-on's row while somebody holds it, flagged `inert`
  (`OrgCommands.orgPrivilegeRows`), and no gate reads an inert grant: `canViewOrgHub` does not open the hub for
  its holder, and `PrivilegeSummaries` names it as not in effect.
- **Where it shows.** The hub's **Store** card is drawn for whoever `storeAccess.canManageItems(org)`: it says Open
  or Closed in words, tells a Store Admin how many orders wait to be handed out
  (`storeOrderAdmin.countToHandOut`), and links to the Store area (`admin/orgStore.jsf`, its own tabbed page,
  self-gated like the others). The site's menu gets the built-in `@store` row ("The menu tree").
- Another opt-in feature is a new constant beside `FEATURE_STORE`, its bases in that map, and its own
  site-administrator switch written through `OrgFeatures.write`, as both of today's are.

## The privilege editors

Where privileges are granted is deliberately CONTEXTUAL, and the Privileges tab says so rather than
duplicating it: an org-scoped privilege on the org People page (`grantOrgPrivilege`, allow-list checked),
a trip role on the trip editor's Trip roles roster (`setTripRole`, allow-list checked), a Hotel Operator
on the hotel's Lodging page. The tab lists who holds each org-scoped privilege (`privHolders`) with a link to
People, and only a site admin gets the link to the raw row editor below, with the warning that it applies
none of those checks. (The hub's Privileges card that used to open it directly is gone.)

`admin/editPrivs.jsf` (Global) / `editTripPrivs.jsf` / `editOrgPrivs.jsf` -- three structurally identical
pages (shared `WEB-INF/privEditor.xhtml`, nav via `WEB-INF/privTabs.xhtml`), all a site admin's alone
(`reqRole = "admin"`, no privilege), like `/api/privileges`: whoever edits these rows can grant themselves
anything. A name comes from a dropdown of the known ids of that kind of scope and from nowhere else, each
shown as its display name with the stored id (`PrivilegeCommands.menuLabel`); the save asks
`PrivilegeCommands.isKnown` again, as the REST save and grant do. A name of one's own would match no gate, and
a trip role stored site-wide would answer a page that asks with a blank trip id. Picking a name pre-fills
its one-line description (`PrivilegeCommands.stampedDescription`, also defaulted at save when left blank); a
picked row's name+scope are locked (a rename would orphan its row silently); a stored row of any other name
still lists, and **Delete** hard-deletes a row, auditing its holder list.

## REST changes (deliberate breaks)

- `POST /api/trips` requires `orgId` in the body; authorized by site admin / `addTrip@org`.
- `POST /api/people` requires `?org=` for non-site-admins holding `peopleAdmin@org`; the new person is
  membered into that org. People search results are bounded per-subject (`canAdminPerson`), so counts can
  shrink for pre-migration clients.
- `AuthResource` no longer reports `peopleAdmin`/`emailAdmin`/`addTrip` flags (absent reads as false).
- `PUT /api/people/{id}` refuses a change to another person's `email` with 403 unless the caller may change
  that person's sign-in (2026-11-12, "Changing how someone signs in").

## Organization sites (subdomains, 2026-09)

An org can have its **own site** at `{slug}.unitetrip.com` (service tier 1 of three: subdomain, custom domain (tier 2,
"Custom domains" below, 2026-11-13), or listed on a shared site as today). Everything about it is an ONLINE admin act:
no script, no DNS step, no deploy (wildcard DNS and the wildcard certificate already cover every label):

- `Organization.slug` -- site-admin only (a public namespace grant, like the sending-domain allow-list);
  edited on the shared profile include. `OrgCommands.saveOrgEdits(..., slug)` validates the DNS-label
  grammar, uniqueness, and the `RESERVED_SLUGS` list; blank clears it (the site goes offline, data and
  content kept). `DAO.saveOrganization` refreshes the `SiteIndex`, so the host serves within the request.
- **The starter home page**: the first assignment also calls `ensureHomePage`, which seeds the org's
  `page:org:{id}:home` once (`Organization.homePageSeededAt` records it) -- see
  `content-templates.md`, "Organization sites". The org dashboard (`admin/orgSettings.xhtml`) calls it too,
  so an org slugged before seeding existed gets its page on its managers' next visit; for anyone else it is
  a no-op. The live site's address is a link on the org PROFILE, beside the subdomain field
  (`SiteCommands.orgSiteUrl`, which answers `http://{slug}.localhost:{port}/` when the admin is browsing on
  localhost); the hub card that used to carry it is gone (2026-09-02).
- **Every deploy proves an org host still routes** (2026-09-02): the CodeDeploy green check
  (`medjugorje/infra/lambda/greencheck/`) probes one org subdomain after the shared host -- `deploy-config.json`
  `pipeline.orgHostHeader`, `acme.unitetrip.com` -- and fails the deploy unless `GET /` as that Host answers 200
  with the org mark (`orglogolink`) and without the shared site's. Host routing is its own code path and the
  shared-host probes never exercised it. A blank or absent key skips the step; the hook itself ships only via
  the user-run `cdk deploy TripPipeline`, never via the pipeline.
- **What the site shows** is decided by the request's `SiteContext` (`#{site}`), never by the session: the
  org's page key, its name as the page title, only its own public trips (plus, in a Trip Listings section, the
  trip partners' trips it picked, and in a Trip Photo Albums section those trips' public albums: "Trip partners"
  below), albums, documents and Trips-menu
  entries (`TripCommands.getMenuTrips/getMenuOldTrips`, seeded by `template.xhtml`), and only that org in
  the admin menu's org list (`visibleOrgs`). Editing happens on the org's site, in the same edit mode as
  the shared page, by a site admin, a global `contentAdmin`, or the org-scoped `contentAdmin@{org}` grant
  (`SitePageCommands.canEditContent`; "Editable Pages" below).
- **A shared site's MENUS** (the Trips menu, `TripCommands.getMenuTrips/getMenuOldTrips`, and the sidebar,
  countdown, home albums and the open-trips API, all through `ListingScope.listsSiteWide`) name the orgs that
  SHARE the site plus any hosted org that a section of the site's own page curates (`includeOrgs`, the org
  still allowing shared sites). Owner decision 2026-11-13, when CFPW got its own site but stayed on
  visitqueenofpeace.com: a shared site that lists an org's trips in its sections lists them in its menus too.
  An uncurated hosted org's trips never appear there, not for their members, not for a site admin, who sees
  them on the org's own host. (A site admin's topbar org selector used to narrow the menus to one listed
  org; it was removed on the owner's say, 2026-11-29.) The page's SECTIONS are curated separately (below).
- **Shared sites and the org's content -- the double gate** (`site/ListingScope`, see
  `content-templates.md` "Organization sites"): a shared site's sections list a hosted org only when the
  section's `includeOrgs` pick includes it AND the org has not unchecked "Shared sites" on its profile
  (`Organization.allowSharedSites`, org-admin controlled, saved through `saveOrgEdits`' 8th argument; where
  such a listing's card then sends a visitor is the org's next choice, "Shared-site Register
  target" below). With
  no pick, a shared site lists the orgs that have no site of their own -- so assigning a subdomain also
  takes the org OFF the shared sites until a site admin curates it back in.
- **The app on the marketing host (2026-09-14):** a request under `/api/` on unitetrip.com (the UniteTrip
  app's home host) reaches every organization's trips -- `SiteContext.forApiClient()` +
  `reachesEverything()`, bound by `SessionRecoveryFilter` from the path. Membership scopes what a signed-in
  person then sees; the pages on that host keep the double gate, and an org's own site still admits only its
  own for the app. The same bypass covers `ListingScope.shows` (the open-trips listing, `GET
  /api/trips?filter=open`), so an org that opted out of shared sites still has open trips in the app's Find a
  Trip FOR ITS OWN MEMBERS (2026-09-14, second fix). Until 2026-11-17 that listing handed every organization's
  public trips to any signed-in account and left the narrowing to the app; now the server keeps a trip of an
  organization the caller does not belong to only when Discover would list it
  (`TripsResource.listedAcrossOrgs`, `docs/discover-tenancy-review.md`).
- **Shared sites is also the org's consent to Discover (2026-11-17, medjugorje#155).** Discover is the apps'
  signed-out trip list and search, the one ANONYMOUS read that crosses organizations on purpose
  (`GET /api/discover/trips`, anonymous). It lists a trip when "Show on homepage" is on, its organization has
  "Shared sites" on, and it has not ended: `ListingScope.discoverable`, one static rule that no host widens.
  No new org setting was added: the checkbox the org's admins already own covers both, its field help says so,
  and unticking it takes the org's trips off the shared sites AND out of Discover (at once on the saving
  server, within about a minute elsewhere). A value nobody ever set counts as ON, as the checkbox shows it
  (owner decision), which is why the first deploy comes with a report of what would be listed. A trip with no
  organization is never in Discover. What may be said about a listed trip is an allow-list
  (`DiscoverTripDto`); the review of every field is `docs/discover-tenancy-review.md`, required reading before
  touching any of it. The checkbox also has a REST write for scripts, `PUT /api/orgs/{orgId}/profile`
  `{allowsSharedSites}` (`OrgsResource.saveProfile`, same gate as the page). Either way a change is named in
  the audit row ("...edited; Shared sites turned off ...", `OrgEditAudit`), so the trail can say who published
  or withdrew an organization's trips.
- **What a site can reach (2026-09-01).** A trip's PAGES -- contacts, itinerary, details, registration, chat,
  its ledger rows and payments -- are served by a site only if that site LISTS the trip's organization:
  `ListingScope.forSite().reaches(orgId)` = `SiteContext.admits(orgId) && ListingScope.shows(orgId)`, with
  one extension for pages reached by link rather than by listing: on a shared site a hosted org is also
  reachable while any section of that site's home page curates it (`includeOrgs`, top-level or a
  container's children; `ListingScope.curatedOnPageOf`), the org still allowing shared sites. So an org
  site reaches only its own trips; the shared sites reach their sharing tenants, org-less legacy trips, and a
  hosted org only while curated in. What a site does not reach behaves exactly like something that does not
  exist: `TripCommands.getTrip`/`getTripForEdit` answer the blank trip (the page's `title == null` /
  `id.equals` proof fails as for a bad id), `BaseResource.findTrip` and every REST route through it 404,
  `ChatCommands.canParticipate`/`readDenial` refuse (`NOT_A_TRIP_MEMBER`, page, feed and long poll alike),
  and every trip LIST on `TripCommands` (`getTripsForUser`, `getRecentTrips`, `getActiveTrips`,
  `getInactiveTrips`, `recentTripsFor`) and `OrgCommands.mailableTrips` reads only the organizations the site
  reaches (`OrgSet.reachableHere`, "Trips are listed by organization" below), so pickers never offer what the
  page would then answer blank. The "current trip" behind `/account.jsf` → `tripContacts.jsf`
  (`getTripForUser`, asked with no id) therefore picks among the trips the site lists (on an org host, that
  org's) -- while an explicit `?trip=` the host does not reach is refused outright, never swapped -- and the
  continue-registration banner hides for a trip the host does not serve. **Off a bound request** --
  `RequestContext.system()`: the digest and notification senders, schedulers, unit tests --
  `SiteContext.isBound()` is false and everything is reachable: a tenant boundary is a property of a HOST,
  and that code takes its organization from the entity in hand. The money side is in `payments.md`,
  "Money is site-scoped on read". Enforced by `SiteReachTest` and `OrgSubdomainPwIT`.

  *Site admins and a hosted org's admin pages.* The org-admin pages are org-keyed and org-gated, not
  site-gated: `admin/orgTrips.jsf?orgId=` still lists a hosted org's trips on the shared host (a site admin
  opens it from the Organizations page there), but its trip links and New Trip go to the host that serves
  them (`SiteCommands.hostFor(orgId)`: empty when this host reaches the org, else
  `https://{slug}.{base}`), with a note saying the trips are managed on the org's own site, and
  the trip editor's create-mode Save (`trip/edit.jsf?orgId=`) redirects with the same prefix, so a
  trip created for a hosted org from the shared host continues on the org's site (`TripCreatorRolesPwIT`
  drives the create round trip on acme's own host for that reason). The rule is
  deliberately not punched for site admins: a hosted org's trips are edited, mailed, reconciled and paid on
  the org's own host (Phase 5 verified the org-admin pages there); a site admin following such a link signs
  in again on the org host (the shared hosts' cookies are host-only, see "One login across the org sites").
- **The audit trail is split by organization (2026-09-02).** `AuditEvent.orgId` is stamped by
  `AuditEventBuilder`: from the entity when the writer has one (`.org(...)`: a transaction's row org, a
  registration's trip org, a payment's org, an org-scoped privilege's org, an org's own settings change,
  a trip delete), else from the SITE the request came in on -- so everything done on
  `acme.unitetrip.com` (sign-ins included) is Acme's record, and nothing done on a shared host is any
  org's. Reads carry an `AuditScope` (`AuditViewCommands.scopeFor`): an org site's own organization; a
  shared host's everything EXCEPT the hosted orgs (those with a slug -- an unreadable org list narrows to
  site-level records rather than widening); `?orgId=` / REST `org=` names one org's trail from any host
  (the Dashboard's Audit Trail card). The gate is `AuditViewCommands.canView`: site admins and global
  `auditAdmin` read any organization's trail (but never another tenant's from an org site), `auditAdmin@org`
  reads that org's, and the shared hosts' own trail (the site trail) is a site administrator's alone, from any
  host ("Site-wide pages" above).
  Records written before the field have no org and stay on the shared hosts' trail. The shared
  view gains an Org column; the org view names one org throughout. `admin/audit.xhtml` is self-gated
  now (not `defaultAuth`), like `media.xhtml`. Sessions holding an audit page were invalidated once by
  the field (the recovery filter handles it); `AuditEvent`/`AuditPage`/`AuditQuery` now pin
  `serialVersionUID` so later fields will not.
- **The platform organization (2026-09-02).** The product's own site (`unitetrip.com` and `www.unitetrip.com`) is the
  site of whichever organization holds the slug `www` (`Organization.PLATFORM_SLUG`; `www` is no longer reserved,
  uniqueness keeps a second claim out; a site admin creates the org through the Organizations page like any other and
  assigns the slug). `SiteIndex` resolves the apex and www to that org, so its Appearance settings, its Org
  editors, media library, dashboard and audit trail are the ordinary org machinery; `SiteContext.isMarketing()` stays
  true there (`isPlatformOrg()`) for the marketing-only rules: no auto-join on signup, no Trips menu, a Help menu only
  once it holds something and never Make Payment ("Editable Pages" below), the mark links home, full-width layout
  always, and the page key stays the fixed `page:unitetrip-home` (seeded by `bootstrap-marketing-page.sh`, independent
  of the org row; the org's slug assignment seeds only the `everySite` starter, the metrics dashboard). Its OTHER pages
  are ordinary Editable Pages ("Editable Pages" below), keyed `page:org:{its uuid}:{name}`: Pricing and Why UniteTrip in
  its About menu (issue medjugorje#41, defined in `content/marketing-site-pages.json` and installed by
  `medjugorje/scripts/update-marketing-site.sh`). The platform org is never offered in shared-site curation. Before any
  org holds `www`, those hosts fall back to the placeholder MARKETING site, which has no Editable Pages.
- **Media is site-scoped by `MediaItem.orgId`**, for discovery AND for writes: the admin library
  (`admin/media.xhtml`), the document picker and the Documents slot show an org's items only on its own site
  and the site's items only on shared sites, and a row can be changed only from the site where it shows;
  `GET /api/media/slots/{slot}` refuses a chat album (404) unless the caller is on the trip or the trip is
  publicly listed on that site. An org's uploads are stored under `org/{orgUUID}/…`, so two orgs' (or an
  org's and the shared site's) `background.jpg` are different objects -- the key layout and the write rule
  are under "Media" in "Org-site roles" below.
- **Local fixtures**: CFPW has NO slug (shared-tier, as in production); Acme (`acme.localhost`) and Beta
  Corp (`beta.localhost`, `FakeData.BETA_ORG_ID`) are the two hosted orgs with members (Gamma Guild,
  `gamma.localhost`, is a third with none: the menu-tree fixture); `fake-acme-doc` is Acme's
  library document; Matt (user6) is Acme's Org Web Dev (`webdev` scoped to Acme, so also its Org Editor) and
  Kevin (user3) its org admin WITHOUT the grant. `OwnedFixturePolicyIT` ratchets which webtests may
  reference the seeded orgs.

## Custom domains (tier 2, 2026-11-13, issue #51)

An org with a site may also answer on its own domain: `Organization.customDomain` (`example.org`; stored
lowercase without `www.`, and `www.example.org` serves too). It is a SECOND address of the org's site, never a
site of its own, so it needs the slug first; everything that asks "does this org have its own site?" still asks
about the slug.

- **Writing it**: site admins only, on the shared profile include beside the subdomain (`orgProfileFields.xhtml`,
  `saveOrgEdits`' 10th argument; null = leave alone, blank = clear). Both profile pages save through
  `OrgCommands.saveOrgProfile`, which takes the form as typed and posts an emptied Subdomain or Custom Domain as
  blank: the live web.xml decodes an empty field as null (`INTERPRET_EMPTY_STRING_SUBMITTED_VALUES_AS_NULL`), which
  `saveOrgEdits` reads as "leave alone" (before that fix a cleared domain silently stayed). A new profile page
  calls `saveOrgProfile`, never `saveOrgEdits`. `site/CustomDomains`
  holds the grammar: `normalize` strips scheme, path, port, trailing dot and `www.`; `problem` refuses a
  non-host, a `.local` or `localhost` name, the org-site base domain and anything under it, and the shared
  sending domains; `claimProblem` adds uniqueness across orgs. Clearing the slug clears the domain. ONE
  organization may take a shared sending domain: the one the deployment names as the organization whose own
  site answers on a shared host ("The shared-host organization" below; `CustomDomains.closedTo`).
- **The live probe** (`site/DomainProbe`, owner decision 2026-11-13): a NEW claim (not a re-save of the stored
  domain, not a clear) stands only when `https://{domain}/.well-known/trip-site-check?code={nonce}` answers 200
  with that one-time code, over normal TLS certificate validation, 5-second timeouts (one deadline over the
  whole exchange, body read included, since the request timeout stops at the headers) and no redirects. Only
  this server echoes its own outstanding codes (`web/SiteCheckServlet`, an exact mapping in the live web.xml,
  anonymous and session-free), so the echo proves the domain's DNS reaches this service AND the load balancer
  holds a valid certificate for it: a typo, a domain saved before `--attach`, or one pointing elsewhere is
  refused with a growl naming which. The codes live in the JVM (production runs ONE task); during a
  blue/green deploy a probe can land on the other task and fail, and saving again afterwards succeeds. Local
  mode skips the probe (`DomainProbe.useCheck` is the test seam). A domain that lapses LATER is not
  re-checked: the probe guards the claim, and taking an org off a dead domain is a site admin clearing the
  field.
- **Serving it**: `SiteIndex` maps the domain and its `www.` form to the org (and its slug) FIRST, before the
  base-domain rules; rebuilt on every org save like slugs, so mapping and unmapping are online.
- **Its canonical address**: `SiteUrls.baseUrl/orgSiteUrl` (mail, tickets, QR codes, push links) and the admin
  pages' one builder, `SiteCommands.orgSiteUrlOf(org)` (behind `hostFor`, `orgSiteUrl(slug)`, the Editable Pages
  View link and `OrgsResource`'s `siteUrl`, the last two through its no-slash form `orgSiteRoot(org, request)`
  with the org in hand), answer `https://{customDomain}` when set; a localhost request
  still gets `{slug}.localhost`. The subdomain keeps serving the same site for links already sent. The ONE
  exception is a link the apps must open: chat invites are minted on the subdomain
  (`SiteUrls.appLinkBaseUrl`), because the apps claim `*.unitetrip.com` and never a customer's domain
  (`chat-invites.md`). Payment return URLs need nothing: `PaymentsResource.isOrgHost` asks `SiteIndex`.
- **Cookies and passkeys**: host-only on a custom domain (`SiteCookieProcessor` widens only under the base
  domain), so a session there is separate from `*.unitetrip.com`; passkeys bind to the registrable domain
  (`PasskeyService.rpIdFor`). A key made on one domain is never offered on another, so everything a page shows
  about passkeys is about the site it is on: `GET /api/auth/passkey/status` answers `count` (every key the
  person holds) and `hereCount` (the ones for this request's domain, also named in `domain`), and each row of
  `.../mine` carries `here`. One predicate, `PasskeyService.signsInOn`, decides both that and which stored key
  a sign-in may use. The setup offer after a sign-in asks about `hereCount`: asking about `count` hid the offer
  from everybody whose only key was made on another of the app's domains, and the login page stays silent by
  design, so they had nothing to go on. Such a person gets the offer in a wording that says a passkey works
  only on the address it was made for, and the profile's Sign-in options lists the keys that work on this site
  first and marks the others with their domain.
- **A refused passkey ceremony** tells the caller nothing, and logs one INFO line that starts
  `Passkey sign-in refused` or `Passkey registration refused`, with the site's passkey domain. For a sign-in the
  reasons are: the challenge is unknown, used or expired; passkeys are switched off; the response could not be
  read; no stored passkey has that id (a removed key the person's password manager still offers); the key was
  made on another domain; it did not verify (the library's exception class and message); or its owner's
  sign-in row is missing or somebody else's. The library verifies first, and the stored key is read only after
  it refuses, to say which of those it was: nothing in front of verification answers sooner for an unknown id.
  A line names the credential as the table stores it (base64url) and the person by id, and never carries an
  address or the challenge token. It may carry up to 200 characters of the library's reason, which can quote
  part of the response; every such text goes through `PasskeyService.logSafe` (control characters replaced,
  cut at 200 characters), so a line stays one line.
- **Mail**: the domain is the org's own sending domain ("Sending domains" above): no other org may send from it.
- **The certificate** is provisioned outside the app and outside CDK by the private repo's
  `scripts/org-custom-domain.sh` (request, the org's DNS records, `--attach` to both ALB listeners); the
  site admin sets the field once the certificate is attached, and the live probe refuses it before then.
  Domains the CDK certificates already cover (centerforpeacewest.com) need no script.
- Local fixture: Beta Corp answers on `beta-corp.test` (`FakeData.BETA_CUSTOM_DOMAIN`), which the webtests map
  to loopback.

## Editable Pages: an org site's own pages and menu (2026-11-13)

Named "Site Pages" until 2026-11-24, when the owner renamed them "Editable Pages" in everything people read. The code
and the stored data keep the old name on purpose (`SitePage`, `Organization.sitePages`, `#{orgPages}`,
`SitePagePolicyIT`, `starter-site-pages.json`, the `seed-starter-site-pages` scripts): renaming a stored attribute would
orphan every org row's list, and nothing a reader sees depends on those names.

`Organization.sitePages` is the org site's whole menu, stored as a flat list that is read as a TREE ("The menu
tree" below holds the rules). A `SitePage` row is one of four kinds: a PAGE (an editable content page,
`/p/{name}`, content under `page:org:{orgId}:{name}`, the named-page key), a LINK (any http(s) URL or site
path), a custom MENU that holds other rows, or one of the menu's seven BUILT-IN rows (Home, About, Trips, Admin,
Help, and Donate and Make Payment inside Help). A row sits where its `parent` says (none for the menu bar;
siblings keep their list order) and is left out of the menu by `hidden`, while a page stays served at its
address (the steps of a multi-page guide); `access` with `privilege` says who may see it, and a page's
`redirect` sends its readers elsewhere. The `placement` (ABOUT, HELP or HIDDEN) is what a list stored before
the tree is read by, and since then only a mirror each write keeps for a rolled-back build: nothing commands
by it. A page's NAME is its address and content key, fixed at creation.

**The page address.** `/p/{name}` (`SitePage.PATH`) is a route, not a second page: the live `web.xml` maps the
Faces Servlet to `/p/*`, and `jsf/TripViewHandler` answers `page.xhtml` and no other view on that servlet path,
handing the page the path's one segment as its name (`orgPages.requestedName()`); any other path under `/p/`
is a 404, and `jsf/TripResourceHandler` keeps resources from being served there. The handler goes around
Mojarra's own derivation on purpose (it strips the mapping prefix with a plain `startsWith`, so `/page.xhtml`
would become `age.xhtml`). `/page.jsf?name={name}` (`SitePage.LEGACY_PATH`) still renders, since stored content
and old links use it, and names `/p/{name}` as its canonical address; the site itself writes only the short
form (`orgPages.pageUrl`, `editUrl`, `SitePage.withQuery` for anything appended). The mapping must never be kept
without both handlers; `SitePageRoutingPwIT` (webtests) and `TripViewHandlerTest` hold the rule.

- **The product's own site is the exception to that Help menu** (issue medjugorje#41): the platform org takes
  no payments, so its Help never lists Make Payment, and Help shows there only once it holds something: a
  page or link shown in Help, or the org's own donate link (its Donate entry). Every other org site shows Help
  with Make Payment (unless its admins hide that row). The rule is written once, in the menu bar's own list
  (`SitePageCommands.getMenuTop` / `menuChildren`, whose built-in rows ask `paymentInHelp`, `tripsInMenu` and the
  donate link); `helpMenuShown(orgId)` is that list's answer for the Help row, and `isPaymentInHelp`,
  `isTripsInMenu` and `isHelpMenuShown` put the same questions for the hosts that have no tree. The Menus & Pages
  replica on `admin/orgPages.xhtml` asks the menu's question too (`inMenu`): a row the menu leaves out is drawn
  ghosted with the reason (`absentReason`: an empty menu, Donate with no donate link, Trips or Make Payment on a
  site that has none), never as live. `MarketingSitePagesPwIT` holds the menu's rule and those summaries in the
  browser, `OrgSitePagesPwIT` that the replica's live rows are the real bar's entries.

- **Everything is an Editable Page on an org site** (issue medjugorje#124): an org site's content pages exist only
  as these entries. `/board/index.jsf` on an org host redirects to `/p/board`; it renders
  `page:shared:board` on a shared host only. `SitePagePolicyIT` keeps every other page from hosting
  `WEB-INF/contentPage.xhtml` (`docs/content-templates.md`, "Named pages").
- **Starter pages**: a new site starts with About Us (`about`) and Board of Directors (`board`), both in the
  About menu, and the metrics dashboard (`metrics`: out of the menu, site admins only, sidebar hidden;
  `docs/metrics.md`), defined once in the resource `content/starter-site-pages.json`
  (`OrgPageBootstrap.starterPages()`). `SitePageCommands.ensureStarterPages` seeds them beside `ensureHomePage` when a
  slug is saved (`OrgCommands.saveOrgEdits`), ONCE per org: `Organization.sitePagesSeededAt` records it, so a starter
  page an admin deletes never comes back. A starter whose name the list already has is left alone; a starter's content
  is written only when its key is empty, so rows already there (a hand-built board) are adopted as-is. The
  platform org (the product's site, whose Editable Pages are its marketing pages rather than an About Us and a
  Board) gets only the starters marked `everySite`, the dashboard (`SitePageCommands.startersFor`). Orgs hosted before
  2026-11-13 are backfilled by `medjugorje/scripts/seed-starter-site-pages.py` (dry run by default; it skips an org
  whose row is already marked, which the CFPW cut-over sets).
  Each starter's menu entry carries its title in every starter language (the JSON's English `title` and its
  `titles`), built for the site's default language (`StarterPage.entry(Language)`): that language's title is the
  entry's `title` and the rest its `titles`, as the Menus & Pages panel edits them. The same script adds the missing
  ones to already seeded sites, listing an entry left with the English title on a non-English site. The content
  is English only: a seeded `@es` / `@hr` version would keep outranking the org's later rewrite of the English
  page for those readers (`PageVersions.resolve` serves any version with rows).
- **The menu is the organization's Org Editors'** (`admin/orgPages.xhtml`, "Menus & Pages", a hub card and a
  link on the settings page's Home tab; `SitePageCommands` as `#{orgPages}`, gated by `OrgSaveScope.SITE_PAGES`). The
  page is a replica of the site's menu beside one
  settings panel ("The Menus & Pages page" below); every change is stored as it is made, so every click
  changes what visitors see. An Org Editor may restrict a page to any privilege the org grants, though the
  People page's list (`grantableOrgPrivileges`) is empty for them: the panel reads `restrictablePrivileges`,
  the same allow-list behind the `SITE_PAGES` gate. **The words are a content editor's**: a page is
  edited in place on the org's site, the ordinary privilege-only edit mode (Org Editor for the org, the
  gate `ContentCommands.canEdit`), and the admin page says which the viewer has. The View/Edit link to the org's
  own site is built from the org in hand by `SiteCommands.orgSiteRoot(org, request)`, so a localhost admin
  page links to `{slug}.localhost`.
- **Deleting a page deletes its content, without the content privilege** (owner decision 2026-11-13):
  managing the list includes removing a page; writing the words stays privilege-only. The delete goes through
  the content delete cascade (`ContentCommands.deleteWithChildren`): every section and every container's
  children, one row at a time, each with its own CONTENT audit line, beside the ORGANIZATION line "Editable page
  ... deleted". The confirmation says the page and everything on it are deleted.
- A new page gets one starter text block unless content already sits under its key (then adopted as-is).
- **Each page may have its own stylesheet** (2026-11-26; `content-templates.md`, "A page's own stylesheet"): the
  page's own Styles editor ("Use on this page") makes the choice (the org's library stylesheets, or none; the
  Stylesheet menu of the old settings dialog went with the dialog, 2026-12-02), stored on the org row by page
  name (`Organization.pageStylesheets`, the home
  page's under `home`). Deleting a page drops its entry.
- **Two names are reserved** (`OrgPageBootstrap.isReservedPageName`): `home`, the home page's own, and `pay`,
  the How to pay page's (below). `SitePageCommands.addPageIn` refuses both, so no Editable Page can open a second door
  onto either key. A LINK to `/pay` is still fine: a link has a generated name and no content.
- `page.xhtml` renders only a PAGE the CURRENT org site lists, and hands the content host the STORED name (so
  `?name=mission%20` is the page, never a 500); anything else (a shared host, a link, a deleted or malformed
  name) gets `WEB-INF/noSuchPage.xhtml`, chosen at build time, which answers HTTP 404 through `/notFound`
  (`SitePageCommands.answerNotFound`). Signed in, the name survives postbacks in `viewScope.pageName` (pinned
  by `contentPage.xhtml`).
- The address of a new page follows its title in the Add dialog: leaving the title asks the server for an address
  the site does not use yet (`suggestName`, handed back as a callback parameter), so the rule is written once, in
  Java. An address typed by hand stops following (`mtTree.addressTyped`), and a refused Create keeps the dialog
  open with what was typed; what the dialog adds, and into which menu, is pinned when it opens
  (`viewScope.addMode`, `viewScope.addInto`).
- The shared sites keep their hand-written pages and literal menus, with the two rules below.
- **Who can see a page** (`SitePage.access`, 2026-11-24): Everyone (every page stored before the gate, which
  stores nothing), Anyone with an account (ANY account: someone from another organization, or anyone who signs up
  on the spot; the label says so, and private content belongs one level up), This organization's admins (its
  admins and its Org Editors READ such a page; managing it stays `OrgSaveScope.SITE_PAGES`), or Site admins only. ONE
  rule, `SitePageCommands.canView`,
  read by the page host and the menu: `page.xhtml` chooses its composition through `orgPages.hostFor`, which answers
  `WEB-INF/pageRefused.xhtml` for a reader the page excludes (a visitor is sent to sign in and back, a signed-in reader
  home with the reason, before any content is read; transient, so an anonymous refusal mints no session), and the menu
  lists only pages its reader may open. A stored name a newer build wrote reads as Site admins only: an unknown gate
  fails closed. A site admins' page belongs to site admins: only a site admin may choose that level, and an org admin's
  tree leaves such a row out and refuses a change, move or delete of it, so the gate cannot be
  lowered from under them. On a link or a menu the same setting decides only who the menu lists the row for
  ("The menu tree" below). The metrics dashboard (`docs/metrics.md`) is the first such page, a
  starter on every site; the hub's Metrics card ("Run this organization", `metrics.hubUrl`) links to it for site admins.
  What the gate does NOT cover: files and pictures on a gated page are served from the public media CDN, so anyone
  holding their own link opens them (the help card says so). A change of access or sidebar is named in the audit
  line ("access EVERYONE -> ORG_ADMINS"). ROLLBACK: a build older than the gate (before 2026-11-24) reads every
  gated page as open, and any organization save it makes rewrites `sitePages` without `access` and `sidebar`, so the
  gates are gone for good; after rolling back past it and forward again, re-check every organization's gated pages.
- **The sidebar beside a page** (`SitePage.sidebar`, owner 2026-11-24): each Editable Page shows or hides it, or
  follows its organization's default, the org-overridable setting `site.pages.sidebar` (Settings, "Home page"; the
  org's Home tab): `on`, `off`, or `forced-off` (shown as labels through
  `SettingDef.choiceLabel`: "Shown unless a page hides it", "Hidden unless a page shows it", "Hidden on every
  page"), the last hiding it on every page whatever a page says. There is
  deliberately no forced on. ONE rule, `SitePageCommands.showSidebar`, read by `page.xhtml` (the `showSidebar`
  ui:param `mainTemplate` already honors). The choice is made ON the page: the "Page sidebar" menu in its
  bottom-right toolbar (`WEB-INF/contentPage.xhtml`, `sidebarMenu`) offers the organization's default (naming
  what it is now), Show and Hide, marks the one in force and calls `setSidebar` with the page's name, then
  reloads the page, whose layout is built with it. It shows for whoever `setSidebar` answers, the org's
  Org Editors (`siteRoles.canEditSitePages`), and an organization that forces the sidebar off gets a note
  there instead (`sidebarForced`). `PageSidebarPwIT` holds it. The metrics dashboard starts hidden.
- **A redirecting page says so to whoever passes the redirect.** A content editor or an Org Editor who opens
  such a page's own content (`edit=true`, below under "Redirects") gets a note above it, `redirectNote` in
  `WEB-INF/contentPage.xhtml`: "Visitors are sent to ...", or the warning wording when the redirect leads nowhere
  and visitors therefore see the page. Who is shown it, whether it warns and what it names are one Java question
  each (`redirectNoteShown`, `redirectNoteBroken`, `redirectNoteTarget`), answered alike for every such
  editor: they read the stored list, not the admin tree (which is empty for an editor), and
  name the target page by its title only when the caller may see it. A reader is never shown the note.
  `PageRedirectPwIT` holds it.
- **A title per language** (`SitePage.titles`, `docs/i18n.md`, "Short texts an organization writes per
  language"): on a site offering more than one language the panel shows one more title field per other offered
  language under the title, blank meaning the title above, each stored as it changes
  (`setTitleIn`). The menu and the page's browser title read
  `orgPages.titleOf(page)`. A title in another language is held to the same length rule. A stored title for the
  default language (left from before the default changed; the panel has no field for it) is kept unless the main
  title is changed (`rename`), which then replaces it. A stored title for a language the site does not offer is
  out of the panel's reach and kept, so a starter's translations are still there when the site adds that
  language.

### The menu tree (2026-12-02)

The flat list is an org-editable menu tree. The model, every write and every read are in `SitePageCommands`
(`#{orgPages}`) and `content/SiteMenu`. The site's menu draws the tree ("The menu a reader gets" below); the
admin page (Menus & Pages) edits it through the writes by name below. The commands that spoke in placements
(the page list's `addPage`, `saveDialog`, `movePage` and the rest) went with the page list, 2026-12-02.

- **The Menus & Pages page** (`medjugorje/webapp/admin/orgPages.xhtml`, row markup
  `WEB-INF/orgMenuRow.xhtml`, script `trip-js/menuTree.js`). On the left a mock browser frame holds a replica
  of the menu bar (`barOf`), the OPEN menu with its one sub-menu level (`childrenOf`) and a "Not in the menu"
  shelf (`shelfOf`: hidden top-level pages and links, and stranded rows, below); a hidden row inside a menu stays
  where it is, ghosted, and so does a row the site's menu leaves out for another reason (`absentReason`). On the
  right one panel edits the selected row, and each field is stored when it changes: title and titles per
  language, a link's address, who can see it, a page's redirect, "Show in the menu", Earlier / Later / Move
  to, Add a sub-menu, Delete. The view holds ONE scalar for all of it, the selected row's NAME
  (`viewScope.mtSel`); the open menu, the path and the panel are worked out from it on every request. A drag
  is one call, `moveTo(orgId, name, parent, before)`, and the script knows no rule: the server refuses and
  says why, and the replica is redrawn from what is stored either way. Every drag has a keyboard twin in the
  panel. The site's real menu bar on the same page is built with the view, so it follows on the next full
  page load; the hint under the replica says so. A drag by mouse starts as soon as the pointer moves; a
  finger's starts after a long press, because the rows carry no `touch-action` and a finger that moves at
  once scrolls the page (`OrgSitePagesPwIT` drives both with real touches).
- **Stranded rows wait on the shelf.** A row only site admins see is no row of an org admin's tree. When
  that row is a MENU, the rows inside it that the org admin may manage would leave the tree with it; they
  are listed on the shelf instead (`shelfOf`, `isStranded`: the caller may manage the row, but not every row
  above it), a sub-menu and its own rows each as a chip. There a row is whole (selected, renamed, hidden,
  restricted, deleted), and Move to takes it into a menu of the org admin's tree or onto the menu bar, a
  sub-menu with what it holds. It has no Earlier or Later (the order inside a menu the caller cannot see is
  not theirs to arrange; a hidden top-level page on the shelf has none either), nothing is added beside or
  into it (`addTargetOf` answers the menu bar, `canHold` false) and it is no Move to target. Nothing on the
  page names the menu that holds it: the panel says only that the row is in no menu the caller manages.
  What an org admin still cannot see: the site admins' menu itself, and a row only site admins see wherever
  it sits. A name such a row holds still reads as taken (`addressHeld`), and a menu the org admin CAN see
  that holds only such rows refuses removal with its own message ("This menu holds something only a site
  admin can see..."), since to him it looks empty.

- `SitePage` gained optional fields, each absent on a row that does not use it, so an older row is stored as
  it was: `kind` (`MENU` for a custom menu, named `menu.` + 8 hex, a shape no page name can take, so a row is
  a menu by its name as well as its kind), `parent` (the row holding it; siblings keep list order), `hidden`
  (only `true` is stored), `privilege` (read with `Access.PRIVILEGE`: the Org Editor and holders of that
  org-scoped privilege, not the org's admins as such; an older build reads it as site admins only) and
  `redirect`. Built-in rows have names
  no page can take (`SitePage.BuiltIn`: `@home`, `@about`, `@trips`, `@store`, `@admin`, `@help`, and
  `@donate` and `@pay` inside Help). `@store` (2026-12, after Trips, hideable) is the organization's Store:
  `SiteMenu.normalize` inserts it into a stored list that has none, so there was no migration; the site's menu
  shows it only while the store is OPEN (`storeInMenu`, which is `StoreAccess.isOpen`, asked on every request);
  and the Menus & Pages replica lists the row only for an organization whose store is available ("Opt-in
  features"). A build from before the row keeps it, hidden, as a reserved name it does not know.
- Ask `isPage()`, `isLink()`, `isMenu()` or `isEntry()` (a page or a link), never `url == null`: a menu and a
  built-in row have no URL either, and no content. A row of a kind this build does not know (`!isKnown()`) is
  kept, hidden and inert: no page is served for it and no command reaches it.
- `content/SiteMenu` (pure, no Faces) holds the rules: `normalize` reads ANY stored list as the tree, `misfit`
  and `mayHold` say what may sit where (three levels, one sub-menu level, built-ins fixed in their menu),
  `move` is the one move, and `resolveRedirect` follows page-to-page redirects.
- **The legacy HIDDEN rule.** A list with no built-in row is one no tree build saved (`isTreeShaped`), and
  only there does a parentless row's HIDDEN placement mean hidden. Once a tree is stored, `hidden` alone says
  so, and HIDDEN is just "not in the About or Help an older build knows".
- **A write stores the tree.** Every command loads `normalize(stored)`, edits it and stores
  `SiteMenu.stored(rows)`: the tree with each row's legacy placement mirrored beside it (ABOUT or HELP for a
  shown page or link directly in that built-in, HIDDEN for everything else), so a rolled-back build still
  shows the About and Help menus it would have. An organization nobody has edited since keeps the list it
  had. The first write of any kind stores the eight built-in rows.
- **Placements are read and mirrored, never commanded.** The two things kept for one release are the read
  rule (`SiteMenu.normalize`, which reads a list stored before the tree) and the mirrored `placement` a write
  stores beside the tree. `SiteMenu.at` places a STARTER page, which is defined with a placement, in a list
  that is already a tree (ABOUT and HELP: into that menu, shown; HIDDEN: top level, hidden).
- **Writes by name**: `addMenu`, `addPageIn`, `addLinkIn`, `moveTo` (the one move: into a menu, before a row
  of it), `moveBy`, `rename`, `setTitleIn`, `setHidden`, `setAccess`, `setRedirect`, `setSidebar`,
  `setLinkUrl`, `removeEntry`. Each refuses with a growl and returns false, and audits what changed. A site
  holds at most 60 pages and links (`MAX_PAGES`) and 20 menus of its own (`MAX_MENUS`). Admin is never hidden
  and never restricted; a built-in is never removed, and a menu only once it is empty. A blank title on a
  built-in restores the application's own label. A row only site admins see is no row of an org admin's tree,
  links and menus included. A command that changes nothing (a step at the end of a menu, a row dropped where
  it was, a setting set to what it is) answers true and writes nothing: no save, no audit line.
  `removeEntry` deletes a page's content with it (the cascade above).
- **The admin tree's reads are the managers' alone.** `treeOf`, `childrenOf`, `barOf`, `shelfOf`, `rowOf`,
  `canHold`, `addTargetOf`, `isStranded`, `inMenu`, `absentReason`, `redirectPages`, `moveTargets`,
  `canMoveToTop`, `canMoveBy`, `moveRefusal`, `suggestName`, and the menu or page that `pathLabel`,
  `redirectLabel` and `redirectBroken` look up, all read through `adminTree(orgId)`: the tree
  for a caller who may manage THAT organization's pages (`OrgSaveScope.SITE_PAGES`), no row for anyone else,
  whatever id the page hands in. Never route a reader's path through it: the menu (`getMenuTop`,
  `menuChildren`, `hrefOf`, `titleOf`, `labelOf`), the page host (`currentPage`, `hostFor`, `canView`) and
  the sidebar rule (`showSidebar`, `sidebarFor`) read the tree directly, for anonymous readers too. `pagesOf`
  and `pageOf` (the stored pages and links) answer anyone as well: the hub's Menus & Pages card counts with
  them (`entryCount`: the pages and links the viewer may manage), for privilege holders who are not admins, and
  the metrics card finds its dashboard.
- **One read of the list per request.** `storedRows(orgId)` and `tree(orgId)` are worked out once per Faces
  request (`action/RequestMemo`, the one per-request memo), since a page asks a dozen questions of the tree for
  every row it draws. A write
  made through `#{orgPages}` replaces the request's list with WHAT IT STORED (`wrote`), so the panel drawn after
  a save shows the save even if the cache still answers with the row from before it (a read right after a
  write can be stale in production).
- **One address rule**, `SiteMenu.linkUrl`: what a link may lead to and a page may redirect to. It is the
  content link rule (`ContentRenderer.requireLinkUrl`) minus page fragments, and it refuses any address
  holding a blank, a control character or a backslash, so nothing typed there can split a `Location` header or
  be read as another host. A STORED link is read through the same rule by `hrefOf`, `viewUrl` and
  `addressOf`, so an address a script or a restore wrote that no link may have (`javascript:`, a tab that a
  browser would strip into `//host`) never reaches a page, and the menu lists no entry for it.
- **Menu bar only.** Hiding or restricting a MENU decides what the menu bar lists (`getMenuTop`,
  `menuChildren`): its rows leave the bar with it. It never decides who opens a page inside it by address;
  that is the page's own access (`canView`), asked by `hostFor` on every request.
- **Redirects.** A page may send its readers to another page of the site or to an address a menu link could
  carry (http(s) or a path on the site). `setRedirect` refuses the page itself, a loop, an unknown page and a
  target whose own redirect leads nowhere. An http(s) address must name its site (`https://host...`):
  `https:/p/name` and `https:name` are refused, since a browser resolves them against the page it is on.
  **A page's address is the page** (`SiteMenu.pageNameOf`): a
  redirect typed as `/p/name`, or as the page host's view under any mapping the Faces Servlet has
  (`/page.jsf?name=name`, `/page.xhtml`, `/page.faces`, `/faces/page.xhtml`: a mapping added to `web.xml` is
  added to `SiteMenu.HOST_VIEW`), with whatever else rides on it (other parameters, a fragment, path
  parameters, percent-encoding, of the parameter's name too, `.` and `..` segments), is stored as the page
  NAME, and a stored value of that form
  is followed as a page hop, so the loop check and the five-hop limit apply to it (as an opaque URL it would
  pass both and 302 for ever). The same holds behind the site's OWN origin: an absolute http(s) URL whose host
  the request router reads as this organization's site (`SiteIndex.resolve`: its subdomain or its custom
  domain) is that page. Any other host's address is an outside address, like any site that might send a
  reader back. **Each hop asks the reader's
  access** (`resolveRedirect(list, page, maySee)`, given `canView` by `hostFor`, `hrefOf` and the menu): the
  walk stops at the first page on the way the reader may not see and answers that page, so the reader is sent
  to its address and gets its refusal or its sign-in there, never the target it guards. Serving fails
  closed: `hostFor` answers 404 first, then the page's own access, then `WEB-INF/pageRedirect.xhtml` (a
  transient 302 to `redirectUrl(name)`) when
  `SiteMenu.resolveRedirect` finds a target, and the content otherwise, so a broken redirect or a stored value
  the rule refuses shows the page instead of a dead end. Only a content editor or an Org Editor passes the
  redirect, and only when asking for the content (`edit=true`, or a postback of the page). The menu bar
  links a redirecting page straight to its target, and lists it only for a reader who may see both.
- **The menu a reader gets.** `getMenuTop()` is the current org site's bar for THIS reader and
  `menuChildren(row)` a menu's rows: not hidden, `canView` passes, an empty menu left out (About, Help and
  custom ones alike), Trips left out on the product's own site, Donate only with a donate link and Make
  Payment only where the site takes payments (`paymentInHelp`), and a link only while its stored address is
  one a link may have. Admin is always listed; its own items decide per reader whether it draws. Both are
  worked out once per request (a request attribute, dropped by a write of the tree made through `#{orgPages}`
  in that request): the menu template's loop variable is the list re-read by index, so every attribute of
  every entry asks again. The template is `medjugorje/webapp/WEB-INF/menu.xhtml` with `WEB-INF/menu/`; it
  gates nothing the list already decided, and an entry's component id is `menuIdOf(row)` (the row's name;
  the JSTL `fn:replace` reads its pattern as a regular expression and made every name of one length one id).
- Local fixture: Gamma Guild (`FakeData.GAMMA_ORG_ID`, `gamma.localhost`) is stored as a tree with every new
  shape; Acme and Beta keep the list shape from before the tree ("Local-mode fixtures" below).

### Hand-written shared pages (2026-11-21)

The deployment's own XHTML content pages (a shared site's microsites, guides and archives) are not Editable Pages,
and nothing used to stop one from rendering on ANY host: `acme.unitetrip.com/dm` showed the shared site's novena
in Acme's look. `web/LegacyPageFilter` closes that, driven by data the deployment supplies in
`WEB-INF/legacy-pages.json` (init-param `config` names another resource; without the file the filter is inert, so
this repo names no path and no organization):

- `handWritten`: path prefixes whose pages are hand-written content. `sitePages`: an old address (in the canonical
  form `LegacyPages.canonical` gives: no `.jsf`/`.xhtml`/`.faces`, no trailing slash or `/index`) and the Editable Page
  name that stands for it. `linkOut`: `slug` (and `localSlug`, used instead in local mode) names the organization
  the shared site links out to, and `paths` which addresses do.
- **On an organization's host** (and the marketing and unknown hosts) every address under a prefix answers like
  `/board`: a 302 to `/p/{mapped name}` when THAT org has an Editable Page (not a link) of the name, else
  404 through `/notFound`. An address with no mapped name is always 404 there.
- **On a shared host** an address in `linkOut.paths` 302s to the Editable Page of its name on the link-out
  organization's site, addressed like the admin pages address it (`SiteCommands.orgSiteRoot`: custom domain,
  else `{slug}.{base}`, `{slug}.localhost` from a localhost request), but only while that organization holds such
  a page: otherwise the hand-written page keeps rendering, so a link out never lands on a 404. The menu's
  shared entries link there directly through `#{legacyPages.href(path)}` (`LegacyPageCommands`), the same rule.
  The address carries `&lang=` the visitor's language when they CHOSE it on the shared host (its `lang` cookie or a
  `?lang=` on the request), it is the language the page is in, and that site offers it among two or more
  (`LegacyPages.langParam`): the choice is a cookie of the shared host, which the other domain never sees. A language
  only inferred here is not sent, because the other site remembers a `lang` it is given as a pick, over the browser's
  own preference.
- **On the shared-host organization's host** ("The shared-host organization" below) nothing links out. Its
  own Editable Page of the mapped name comes first, as on any organization's host. After that, an address the
  data lists for it (`sharedSiteOrg.handWritten`: addresses in the canonical form, each under a `handWritten`
  prefix, else the start fails; empty unless the deployment lists one) renders its hand-written page. The
  match is the exact address, in any of its spellings (`/dir`, `/dir/`, `/dir/index.jsf`): a page under a
  listed address is not listed. Every other hand-written address is a 404 there, the `linkOut.paths` ones
  included.
- Everything else passes. The decision is the pure `LegacyPages.decide` (`LegacyPagesTest`); the filter maps
  after `SessionRecoveryFilter` (the site binding) and `SecurityHeadersFilter`, before `RememberMeFilter`, and
  never touches the session, so its redirects and 404s set no cookie. Malformed data fails the start.

### The shared-host organization

A deployment may name ONE organization, by subdomain, whose own site answers on a host the shared sites answer
on: `sharedSiteOrg.slug` in `WEB-INF/legacy-pages.json`, read once at start into `site/SharedSiteOrg`.
Deployment data on purpose, not a setting: a Settings Admin could change a setting, and only a site
administrator assigns a subdomain, so the name designates nobody until a site administrator gives an
organization that subdomain. The product's own subdomain is refused at start. A deployment that names none has
none. It is an ordinary organization in every other way (its pages, media, editors, sign-ups, audit trail and
trip partners are the ordinary machinery); exactly four rules ask `SharedSiteOrg`:

- **Its custom domain may be a shared sending domain** (`CustomDomains.closedTo`, asked by
  `OrgCommands.applyCustomDomain`): for it the shared list closes nothing; for every other organization it
  closes what it always did. Still a site administrator's save, still one holder per domain, still the live
  probe, and never the org-site base domain. The list itself is untouched, so every organization keeps sending
  from that domain.
- **Holding such a domain owns none of its mailboxes** (`OrgSendingAddress.isContactSendable`): other
  organizations send from them, so this organization's Contact Email is sendable only when a site
  administrator lists the exact address, as for an address on any domain it does not own. Two terms, either
  one enough: the DOMAIN (a custom domain that is one of `mail.sharedDomains` owns no mailbox, whichever
  organization holds it, so a deployment that names no shared-host organization cannot open it), or the
  ORGANIZATION (`SharedSiteOrg.is`: its custom domain owns no mailbox whatever the list says, so emptying
  that setting opens nothing).
- **Its host renders the hand-written addresses the data lists for it**, each one exactly, and no other
  ("Hand-written shared pages" above).
- **Its host sends a link to a trip partner's trip on to that partner's own site** (`web/OldTripLinks`, called
  by `LegacyPageFilter`): a GET for a page (`.jsf`) whose `trip` parameter names a stored trip of an
  organization that grants this one its trips ("Trip partners" below; `ListingScope.partnerShares`, which also
  requires the owner to have a site) answers a 302 to the same path on the owner's site with that trip id and
  the few parameters listed for that page (`OldTripLinks.CARRIED`), each only when its value has the shape the
  application mints, exactly as sent: a ticket's `t`; a chat invitation's `token`; a payment's return on
  `payment.jsf` and `joinTrip.jsf` (`payment`, `token`, `cancelled`); `photo` on `tripMedia.jsf` and
  `chat.jsf`; `id` on the three itinerary pages and on `joinTrip.jsf` (who is being registered). Never `to`
  or any other return target, never a parameter the page is not listed with (the pay pages' `org` included:
  who is paid is the owner's own answer), never a
  value of another shape. Every other request is served as usual, so a trip of an organization that granted
  nothing reads as no trip at all, and no other organization's host ever answers this way. No session is
  touched.

An account created on its host joins it, like an account created on any organization's site ("Membership from
the org sites"). Tests: `CustomDomainsTest`, `SharedSiteOrgRulesTest`, `LegacyPagesTest`, `OldTripLinksTest`,
`OrgSendingAddressTest`.

## The pay page: an organization's "How to pay" (2026-11-19)

Whoever owes money pays ONE organization, so the how-to-pay page is always some organization's. Its content is
ordinary editable content under `page:org:{orgId}:pay` (`OrgPageBootstrap.payPageKey`), rendered by `trip/pay.xhtml`
through `WEB-INF/contentSections.xhtml` on ANY host that reaches the organization (as a trip's page is), never a
Editable Page. The Java is `action/PayPageCommands` (`#{payPage}`).

- **One decision, asked by both pages**: `payPage.destination(tripId)`, `IN_APP` when the trip as this site serves
  it resolves to a payable configuration (`OrgCommands.effectivePaymentConfig(trip).payable`), else `HOW_TO` (also
  for no trip, an unknown one, and one this site does not serve). `trip/payment.xhtml` leaves when it is `HOW_TO`
  and `trip/pay.xhtml` leaves when it is `IN_APP`, both on `payPage.inApp(tripId)`, so they cannot bounce a
  traveler between them. `payPage.urlFor(tripId)` is the address the decision names. Never spell the test out on
  a page again.
- **Whose page**: `payPage.orgIdFor(param.trip, param.org)`: the trip's organization when this site serves the
  trip; else the organization `?org=` names (its id, or its site's slug); else, with neither, the organization
  whose own host this is; else null (a shared host with no context: the page sends the visitor to the Balance
  page). `payPage.payPageKey(orgId)` answers the key only for an organization this site reaches
  (`ListingScope.reachable`, the line `SiteCommands.tripPageKey` draws): another organization's page behaves
  exactly like one that does not exist.
- **Starter text**: `payPage.ensurePage(orgId)` (what the page calls for its key) gives the page, the FIRST time
  it is rendered, one text block built in Java (`OrgPageBootstrap.payRows` / `payBody`): "How to pay {name}",
  contact the organization at its contact email (`MailAddressCommands.contactEmailOf`; the address sentence is
  left out when there is none), no colors or styles. ONCE per organization, recorded on its row
  (`Organization.payPageSeededAt`, the `homePageSeededAt` pattern): a page its editors empty stays empty, and a
  page authored before its first render is adopted as it is. (It used to refill whenever the page was empty, so
  a signed-out GET brought the starter text back.) The row id is fixed per organization, so two first visits
  write one row; nothing is seeded, or recorded, while the `text-only` starter template is missing. The check
  reads the cached organization, so a render reads the store only until the seeding is recorded. NB the first
  render may be a signed-out one and writes (one content row and the org row, once per organization); every
  later render writes nothing.
  A seed that records nothing (the template missing, the org row not saving) is tried again at most once per
  `PayPageCommands.SEED_RETRY_AFTER` (5 minutes, remembered in memory per organization): without that bound
  every anonymous hit cost a strongly consistent read and a log line. The audit record is written only once the
  org row records the seed. Until the page has a section, `trip/pay.xhtml` shows `payPage.starterBody(orgId)`,
  the same Java text, so the fallback and the seeded row cannot differ.
- **Local mode**: `FakeData.addFakePayPage` authors the fake CFPW organization's page (demo instructions with
  made-up details, `pay@example.com`) in the starter row's own id, so the first visit adopts it and the page is
  demoable and testable locally; every other local organization gets the starter. In production CFPW's real
  text is loaded once by `../medjugorje/scripts/seed-pay-pages.sh`.
- **The platform's own organization has no pay page** (`Organization.isPlatform`): `payPageKey`, `orgIdFor`,
  `orgName` and `ensurePage` all answer as for an organization that does not exist, on its own site too.
- **Editing** is the existing content rule and nothing else (`ContentCommands.canEditPage` / `mayEdit`): a site
  admin, a global `contentAdmin`, or `contentAdmin` of THAT organization, which the key itself names
  (`OrgPageBootstrap.orgOf`). So an organization's editor edits its pay page on a shared host too, and nobody
  else's.
- **Language versions** (`docs/i18n.md`): `ensurePage` answers the version of the page this request reads
  (`PageVersionCommands.forThisRequest`), so on a site offering several languages the version bar works here as on
  any content page; the starter text only ever goes to the page's own key.

## Shared-site Register target (2026-10-29)

When a shared site lists a hosted organization's trip, the organization decides where that trip's
**Register** chip sends a visitor: `Organization.sharedSiteRegisterTarget`, a `SharedSiteRegisterTarget`
name stored as a string (a value from a newer build reads back as the default), org-admin controlled, set on
the Profile tab beside "Shared sites" (a one-per-line radio, `orgRegisterTarget`) and saved through
`saveOrgEdits`' 9th argument (null = leave it alone):

| Target | The chip goes to |
|--------|------------------|
| `DETAIL_PAGE` (default; null) | the trip's detail page on the shared site itself, as before |
| `ORG_TRIP_PAGE` | the same trip's detail page on the org's own site (`{orgSiteUrl}trip/tripDetails.jsf?trip=…`) |
| `ORG_HOME` | the org's own site's home page (`SiteCommands.orgSiteUrl`, `http://{slug}.localhost:{port}/` locally) |

The rule lives in ONE method, `TripCommands.publicTripUrl(trip, viewer)`, which the landing page's chip
(`WEB-INF/ptypes/pilgrimages.xhtml`) and the Trips menu (`WEB-INF/menu/trips.xhtml` through
`TripNavCommands.menuUrl`, for a viewer with no part in the trip) both call, so no route can send a visitor
somewhere the other would not. One exception, which the
shared site's editor chooses per section: a Trip Listings section whose "Trip links" property is `own-site`
sends every row to the trip's page on its organization's own site whatever the organization chose
(`TripCommands.ownSiteTripUrl`; `content-templates.md`, "Trip Listings: picture cards, or one block per
organization"). An organization with no site, an external trip and a registered visitor fall back to this
rule there too.

- **Only on a shared site.** On an org's own site (or the marketing host) a trip link is always that site's
  own detail page.
- **An external trip** (`nonHostedTripUrl`) still sends an unregistered visitor to its external page, the
  rule that used to live in the chip's EL.
- **A visitor already registered** on the trip always gets the shared detail page: their chip shows their
  status there, not a call to action, the same exception external trips make.
- **No subdomain, no redirect.** An org without a site of its own falls back to `DETAIL_PAGE` whatever is
  stored, so a stored choice can never strand anyone on a host that does not exist; the profile disables the
  radio (with a hint) while the org has no subdomain or has unchecked "Shared sites".
- **The Trips menu follows by construction, not by sight:** a shared site's menus list no hosted org's trips
  at all ("Organization sites" above), and an org without a subdomain falls back to the detail page, so
  today the choice is visible on the chip alone. The menu calls the same method so that this stays true if
  either rule ever changes.
- **The sidebar is unaffected**: it lists CFPW's trips only, and CFPW has no subdomain.
- **Visitors arrive signed out.** A shared host (e.g. visitqueenofpeace.com) and `{slug}.unitetrip.com` are
  different cookie domains (see "One login across the org sites"), so someone signed in on the shared site
  signs in again on the org's. The profile's hint says so.

Guarded by `SharedSiteRegisterTargetPwIT` (each target as the anonymous landing page renders it, the
registered visitor's chip, the radio's disabled states) and the unit tests on `publicTripUrl`.

## Trip partners (2026-12-03)

Two organizations with sites of their own may show each other's public trips on their own home pages (owner
request 2026-12-03: two organizations coordinating a men's and a women's retreat, each listed on both orgs' own
sites). It is a **named, owner-requested exception to "no data crosses organizations"**, and it
is a SHOWING exception only: a partner's trip appears as a card in a Trip Listings section, its public album in a
Trip Photo Albums section ("A partner's public albums" below, owner request 2026-12-31), and every page about it
stays on its own organization's host.

**Both sides consent, each on its own:**

- **The granting org names the partner.** `Organization.tripPartnerIds`, edited on the Profile tab of
  `admin/orgConfig.xhtml` ("Trip partners", `OrgTripPartners`, `#{tripPartners}`) by the org's admins only
  (`OrgSaveScope.TRIP_PARTNERS`; an Org Web Dev sees the lists, and neither the Web Dev's nor the Editor's save
  scope carries the field). The partner is named by its SITE ADDRESS (subdomain or custom domain, resolved through
  `SiteIndex`),
  never picked from a list, so the screen reveals no other tenant (owner decision). Every address that cannot be
  granted (unknown, this org's own, the product's own site, not an organization's site) gets ONE refusal, "No
  organization site at that address can be added as a partner". Each add and remove is named in the org's audit
  row (`OrgEditAudit`: "trips shared with 'X'", "stopped sharing trips with 'X'"). The same panel lists, read-only,
  the organizations sharing THEIR trips with this one: the grant consented to that.
- **The receiving org picks.** A Trip Listings section on its own site offers "Partner trips shown"
  (`PartnerPicks.PROPERTY`, `includePartners`, `PilgrimagesType`): per granting organization, "All trips from X"
  (`org:{id}`, new public trips appear by themselves) and each of its public trips (`trip:{id}`, only that trip).
  Nothing is picked by default, so nothing shows until the receiving org's editors pick it. The prompt shows only
  on an organization's own site that some partner grants (`ProgrammaticContentTemplate.showsOn`); the shared
  site's `includeOrgs` is untouched and still shared-site-only. A pick no longer offered (grant withdrawn, trip
  taken off its homepage) stays in the menu as "A partner pick no longer shared"
  (`ProgrammaticContentTemplate.choicesFor(name, instance)`): the menu posts back only what it offers, so without
  it the next save of the section would erase the pick, and a renewed grant would list nothing.

**The rule** is `ListingScope.partnerShares(owner, receiver)`, asked at every render: the owner exists, is not
the platform org, has a site of its own (the card's link target), and names the receiver. Its first two parts are
`ListingScope.mayGrantTrips`, which the Profile tab's panel uses too, so the platform org's panel shows the
needs-a-site note and refuses a grant that could never list. A withdrawn grant takes
the trips off the partner's site on the next render (on another task, within the org cache's refresh). A trip
must still be "Show on homepage" (`openToPublic`), active, and not a conference, and the section's language and
max count apply, exactly as for the org's own trips. Independent of "Shared sites": a grant names one
organization, and unticking Shared sites does not withdraw it.

**Where it reaches, and where it does not.** Only `TripCommands.getPublicTripsFor` and (for a partner's public
albums, below) `MediaCommands.getHomeAlbumsFor` build the partner scope
(`ListingScope.forTripListing`, `listsInTripListing`), and they read the partners' trips through
`OrgSet.tripPartnersHere`, which is never part of `OrgSet.reachableHere`. So `shows`, `listsSiteWide` and
`reaches` are unchanged: the Trips menu, sidebar, countdown, the site-wide albums, the org host's `/api` listings
and every trip
page (details, registration, payment, chat) still answer only the org's own trips on its own host (a partner's
trip there is the blank `getTrip` an unknown id gets; pinned by `TripPartnerSiteTest`). The one other reader of
the partner scope is a Trip Photo Albums section, below.

**The card** (`TripCardCommands`, `WEB-INF/tripCard.xhtml`) says "Hosted by X" (`Card.partner`), shows no
staff-only pending chip, and links to the trip's page on its OWN organization's site for every visitor, registered
or not (`TripCommands.publicTripUrl`, `isPartnerTrip`; an external trip keeps its external address for a visitor
not registered). Registration, payment, chat and the audit trail never leave the owner's host. A custom-domain
owner means signing in again there (SSO across registrable domains is deferred).

**A partner's public albums (owner request 2026-12-31).** A Trip Photo Albums section on an organization's own
site has the same prompt, "Partner albums shown" (`PartnerPickChoices`, ONE declaration and provider for both
types, stored in the same `includePartners` form). The SAME grant covers it: an organization that shares its
trips with a partner shares those trips' public albums too, and the Profile tab's panel says so. What a picked
album needs is what the section asks of its own (`MediaCommands.getHomeAlbumsFor`): the trip is public, has
started, is inside the section's window and has the section's minimum of visible photos; and, as for a listing,
its organization still grants this one and it is not a conference (`MediaCommands.partnerAlbumTrips`,
`ListingScope.listsInTripListing`, asked at every render). A photo its uploader kept out of public view is not
shown and not counted.

**The stricter of both sides.** A partner's album is also held to the limits its OWN organization set for its own
site, `home.photos.windowDays` and `home.photos.minCount` (that organization's override, else the site's value):
the showing site may show less than the owner does, never more, so an album the owner's site has stopped showing
is not kept alive on another organization's. These are the organization's settings, not the numbers one of its
own sections may hold. The prompt offers a trip one by one only while it has an album to show under both windows;
a picked trip that is still shared and public but has none (not started, outside a window, a conference) is
kept in the menu under its name, "still shared, with no album to show now", and not as "no longer shared". A
failed read of the partners' trips is logged and shows none of theirs: the site's own albums still draw.

**What is sent and what is not.** Of a partner's trip, the page carries its short title, its dates, its
organization's name and the address of its page on that organization's site; of each photo, the 800px display
copy, its caption and that copy's key. The ORIGINAL's address is never written for a partner's photo (an original
keeps its camera data, and only a trip's own site offers it, as a download), and no comment, reaction, count,
uploader or person.

It shows and never serves. The album says "Hosted by X" and links to the trip's page on X's own site
(`MediaCommands.albumHost`). Its photos open in the viewer's PLAIN mode (`albums.js`): this host is never asked
for a partner photo's comments, reactions, counts or deep link, which stay on the owner's host with the rest of
the trip. The site-wide album read (`MediaCommands.getHomeAlbums(int, int)`), one event's album on its own page,
the trip's album page and the `/api` media reads are unchanged: own organization only.

Tests: `TripPartnerListingTest`, `PartnerPicksTest`, `OrgTripPartnersTest`, `TripPartnerSiteTest`,
`PublicTripUrlTest`, `OrgEditAuditTest`; webtest `TripPartnersPwIT`.

## Org-site roles: Org Editor, Org Web Dev, Documents Admin, JS Web Dev (2026-12)

Editing an organization's site is a PRIVILEGE, never a consequence of being its admin (user decision 2026-09). On
2026-12-02 the owner replaced the org-scoped `contentAdmin` / `mediaAdmin` with risk-tiered roles (the migration is
`docs/migrations/org-editor-privs.md`; a leftover org-scoped `contentAdmin`/`mediaAdmin` row grants nothing, and the
GLOBAL rows still edit the shared site):

| Base | Label | Scope | Grants |
|---|---|---|---|
| `editor` | Org Editor | org | page text with the templates the org has, the media library, its trips' photo albums, copying trip photos into the library, the Editable Pages list (and choosing a page's existing stylesheet), a container's Allowed items |
| `webdev` | Org Web Dev | org | everything `editor` has, plus the org's page templates, its stylesheets, and the Profile, Appearance, Home page, Chat and Email tabs of Organization Settings |
| `docAdmin` | Documents Admin | org | Administrative Documents (`docs/waivers.md`) |
| `jsWebDev` | JS Web Dev | GLOBAL, site admins grant | saving script in a template they may already author (`content/TemplateScript`) |
| `emailAdmin` | Email Admin | org | (existing) also the org's EMAIL templates; a shared email template is a site admin's alone |

`webdev` implies `editor` in ONE place, `PrivilegeCommands.ORG_EDITOR_BASES` (read by `Caller.isOrgEditor` and
`PrivilegeCommands.isOrgEditor`). The doors pages ask are `OrgSiteRoles` (EL `siteRoles`). A role's write to the
organization's row goes through `OrgSaveScope`: `SITE_CONFIG` (web dev) and `SITE_PAGES` (editor) start from an
uncached read of the stored row and carry over ONLY their own fields, so an admin list, the allow-list, a processor,
the Shared sites consent (Discover), or a field added later can never ride along. The org's admins have two
scopes of their own, `SHARED_SITES` and `TRIP_PARTNERS`, and an Email Admin `SENDING_ADDRESS`; the whole row is a
site admin's (`OrgCommands.saveOrganization`). `saveOrgSettings` admits a web dev only for the keys
`OrgSettingsTabs.webDevMayWrite` names; the Trips & money and Privileges tabs are built (`c:if`) for admins only, and
`?tab=` counts only the tabs shown (`orgDoor.tabIndex`, which is `OrgSettingsTabs.indexOf(key, shown)`). Container
Editors chips are site admins' alone (2026-12-02: the shared privileges are being phased out).

The sections below say how a section, a template and media find their organization; read "`editor`" wherever an
older line says the org-scoped `contentAdmin` or `mediaAdmin`.

- **Content** (`ContentCommands.canEdit/mayEdit`): the org of a section is derived from the SECTION --
  `OrgPageBootstrap.orgOf(pageKey)`, or for a container's children the container row's page -- never
  from the request's host, so a forged section cannot become editable and an org grant provably never
  reaches `page:trip-index`, `page:unitetrip-home` or another org's page. A conference's trip page
  (`page:trip:{id}:home`) belongs to the TRIP's org, resolved from the trip. Container config: the
  editor-privilege chips are site admins' alone (they name global privileges; an org-scoped chip is a deliberate
  non-feature), the child allow-list (Allowed items) a site admin's or the section org's Org Editor's.
- **Trip page stylesheets** (`TripStylesheets.canEdit`): the org's Org Web Devs
  create, edit and rename the org's trip page stylesheets (`text/css` library rows under
  `org/{orgId}/stylesheets/`), from the trip editor's Trip Page dialog; a trip manager only picks one
  (`docs/conference.md`, "Look and feel").
- **Templates** (`TemplateCommands.mayAuthor`): an org editor authors templates scoped to their org only,
  may never re-scope a stored template into or out of it (seizure), sees shared + own templates in the
  manager, and gets only their org in the Scope menu; starter installation stays site-staff-only.
  Scoping this grant scopes the blast radius of template HTML (script access) to the org's own site.
  **Shared templates are copied, not edited** (2026-09-01): on the manager page Edit / History / Delete
  render only for a row the caller may author (`contentTemplate.mayAuthor(t)`), so an org editor gets no
  affordance whose save could only fail; a SITE DEFAULT in an organization's scope offers **"Customize"**
  instead (`mayCustomize(t, orgId)` / `customize(id, orgId)`), which clones it into the org's scope as
  `{id}-{slug}` (`{id}-{orgUUID}` for an org with no subdomain), same kind/body/placeholders/container
  settings, version 1, audited as a template write, and opens the clone for editing -- the org customizes
  its copy, the shared original is untouched. Authorized by `mayAuthor` on the RESULT's scope (so Kevin, an
  org admin without the grant, cannot copy), refused with no org scope, for a non-shared source (another
  tenant's template is never a source), and when the copy already exists. Site staff get Customize
  alongside Edit. The scope is the page's `?orgId=` (the org hub's Templates card) or the org whose site
  the request is on -- not the host: the page itself is gated by `priv.checkHere`, which on a shared host
  counts an org-scoped grant for nothing, so the privilege is the boundary either way.
  **EMAIL templates are customized too** (2026-09-02, user decision -- this reverses the 2026-09-01 rule
  that email copy stays a site-staff edit): every sender now resolves per organization
  (`TemplateCommands.resolveForOrg`, `MailCommands.sendManagedTemplateForOrg`), so an org's copy of
  `registration-received` is the mail its registrants actually get. The manager shows ONE row per use case
  in an org scope -- the site default with **Customize**, or the org's own row badged **Customized** with
  **View site default** and **Revert to site default** -- and the site-wide page (`/admin/templates.jsf`
  with no `orgId`) hides org-owned rows and edits the site defaults only. A MAIL copy's name gets NO
  "({org})" suffix: a MAIL template's name is its subject line. Full rules, including the resolution order
  and which entity each sender takes its org from: `content-templates.md` "Per-organization email copy".
- **Media** (`MediaCommands.mayManage/mayUploadHere`, resolved from the request-bound `Caller.bound()`
  so pages, the REST API and the upload servlet answer alike): every write re-checks OWNERSHIP of the
  item (global → any; org editor → the org's items; a trip's manager → its chat album), uploads are
  allowed on the site whose org the editor holds, and `templates.xhtml` self-gates with the site's role
  (site admin, global holder, or the holder for THIS site's org) instead of the one-privilege `defaultAuth`.
  `admin/media.xhtml` and `mediaItem.xhtml` gate through `media.openLibrary`: an organization's library for
  its Org Editors on its host, the site library for a site administrator ("Site-wide pages").

  **Key layout (2026-09-01).** An upload made on an organization's host -- the admin page's typed path, the
  Documents dialog's XHR (`/media-upload`), or the API's `upload-url`/confirm pair -- is stored under
  `org/{orgUUID}/{whatever was asked for}` (`MediaCommands.siteKey`; the UUID because a slug can be
  reassigned). The shared site's keys are exactly what they always were (`downloads/...`), so nothing
  moved and no URL changed; the row id is a fresh UUID either way, never derived from the key. The
  namespaces are disjoint by construction: Acme's `background.jpg` is `org/{acme}/background.jpg`, Beta's
  is `org/{beta}/background.jpg`, the shared site's is `background.jpg`, and none can be typed into
  existence from another host -- `org/...` counts as a reserved prefix (with `profilePics/`, `chat/`,
  `badgeImages/`) everywhere except under the site's own org, on the page path as well as the API's. Rows
  that predate the layout (an org's first uploads, stored bare) keep their keys; they are still the org's
  by `orgId`, and a rename from the org's host moves them into its namespace.

  **The write rule.** Two halves, both re-checked by every write (`upload`, `confirmUpload`, `update`
  incl. rename, `delete`, `assignToSlot`, `setHidden`, `getManageable` for the edit page, the servlet, and
  the REST resource, which 404s a row it may not touch): (1) the SITE half, `writableHere` -- a row is
  writable only from the site where it is discoverable, an org's rows on that org's host and the shared
  site's rows on a shared host, **whoever asks, site admins included** (a site admin manages Acme's
  library on `acme.unitetrip.com`, where `checkHere` admits them, and never from `visitqueenofpeace.com`;
  a foreign org's row is never writable from any other host); chat albums are the exception, moderated
  from their trip's pages wherever those are served. (2) the CALLER half -- global `mediaAdmin`/site admin,
  or the org-scoped editor for the row's org, or the trip manager for a chat album. Uploading over a key
  that a row already claims is allowed only when that row passes both halves (re-uploading your own file is
  the page's replace path); otherwise the upload is refused before any byte is written, which is what
  protects the pre-layout bare keys. A rename never lands on another row's key at all.

  **The plain answer** to "does Acme's `background.jpg` collide with anyone else's?": no. It is stored as
  `org/{acme-uuid}/background.jpg`, a different object from every other site's, listed and editable on
  Acme's host only, and neither the shared site nor another org can write, overwrite, rename or delete it
  from theirs. Its public URL is still URL-referenceable by anyone (locked decision: only discovery and
  writes are scoped).
- The org DASHBOARD stays with the operational grants (`ORG_HUB_BASES`): editors work on the site itself.
  (Later it admitted the editors too, for the org's templates; today it is every org-scoped base except
  `viewFinances`, see "Finance viewers".)
- Menu entries (Content/Email Templates) and the landing page's upload/edit affordances use
  `priv.checkHere`, so an editor sees them on their org's host only.

## Per-org settings (the settings ladder, 2026-09)

The payment-config ladder (`payments.md`) generalized: a runtime setting can be **org-overridable**, and an
organization's own value then wins on its own site. Three rungs, resolved in order:

1. the org's override -- `Organization.settingsOverrides` (`Map<String,String>`, setter-populated, never null
   via the getter; a blank or absent entry means *inherit*);
2. the site's stored row in the `config` table (the admin Settings page, untouched -- the table is NOT
   re-keyed per org);
3. the compiled default on the `SettingDef`.

Which settings: those `KnownSettings` marks with `.withOrgOverride()` -- `home.photos.windowDays`,
`home.photos.minCount`, `home.countdown.soonDays`, `reg.allowEdits`, `lodging.bills.autoRecompute`,
`finance.treasurer.email`, `payment.notify.email`, `chat.background.colors`, `chat.background.image`,
`chat.reactions.palette` --
plus two org-explicit kinds (`.withOrgOnly()`): `site.analytics.id` and the org-only **Branding** defs
(`site.theme.palette`, `site.logo.url`, ...; see "Branding" below). An org host resolves an org-explicit setting
from the org's override or the compiled default and *never* from the site's row, so the shared site's analytics
property can never collect an org site's traffic. The shared site's own look is two settings of its own that no
organization's site reads, on admin Settings: `site.shared.layout` (`classic` or `full-width`, its home page only)
and `site.shared.theme.palette` (a stock palette, every page of the shared site); blank keeps the classic page and
the platform's default theme (`BrandCommands.look`, 2026-12-26). The site's row of `site.analytics.id` is the
SHARED hosts' own
id (`BrandCommands.getPageAnalyticsId`, since issue #123; until then the page carried a retired Universal
Analytics id as a literal). Either id is a GA4 measurement id (`G-...`): both save paths refuse anything that is
not one plain token (`SettingDef.withAnalyticsId`, the screen `SettingDef.analyticsId`), and the page screens a
hand-written row the same way, rendering no tag at all for one that fails. `KnownSettings.orgOverridable()` is the
authoritative list; marking a new setting is a product decision (`OrgSettingsLadderTest` pins the set).
**One exception to "blank means inherit": `payment.notify.email`** (owner, 2026-11-24). Its reader,
`PaymentCommands.notifyEmail`, takes the organization's own override or nothing, never the site's row, which
serves only a payment with no organization (`payments.md`, "The payment notify address").
**`site.org.name` is no longer org-overridable (2026-10-29):** it was editable both as the profile's Name and
as a setting row, and on an org site the only reader (`WEB-INF/homePage.xhtml`'s upload license line) now
reads the org's own name (`#{site.orgName}`), like everything else there. A stored override for it is
simply never read again.

Resolution is automatic for request-bound code: `ConfigCommands.getString/getInt/getBoolean/getLong(def)` --
and the page entry points `#{config.getString('key')}` etc. -- consult `SiteContext.current()`, and on an ORG
host walk the ladder for an org-overridable def. Every other host, every other setting, and every read with
no bound request take exactly the pre-ladder path (the `(name, default)` overloads), so nothing shared
changed. Background code (`RequestContext.system()`: the digest and notification senders, schedulers) has
no host and must name the organization explicitly -- `ConfigCommands.getString(def, org)` or
`OrgCommands.effectiveSetting(def, orgId)` -- deriving it from the entity in hand (trip → org), never from
a session. `ConfigCommands.siteString(def)` is the site rung alone, whatever host the request is on.

The editor: `admin/orgConfig.jsf?orgId=…` (hub card "Organization Settings"; admins, and Org Web Devs for five of the
tabs: "Org-site roles"), tabbed by topic since
2026-10-29 ("The hub and its pages" has the tabs). The Home page, Trips & money and Chat tabs render their settings as
generic rows (one shared include, `WEB-INF/orgSettingRows.xhtml`) with the site's value as the placeholder ("Inherit
(...)" for booleans), blank = inherit; the Profile tab shows the same rows for contact name and phone under its own
fields, and the Appearance tab keeps its dedicated controls. Which setting is on which tab is one Java table
(`OrgSettingsTabs`), and its test holds every def in `KnownSettings.orgOverridable()` to EXACTLY one tab or one
dedicated control, so a new setting cannot land on no tab, or on two (the failure the 2026-09-02 Appearance split had:
six branding settings were editable nowhere). The Branding defs still split from the rest the same way
(`KnownSettings.branding()` / `.orgOverridableNonBranding()`), but contact name and phone are on the Profile tab and the
donate URL on the Home page tab, beside the things they sit next to on the site. `OrgCommands.saveOrgSettings(orgId,
map)` refuses non-overridable keys and values that do not parse as the declared type, applies onto a `Cached.NO` read,
writes only the keys it is handed (which is what makes a Save per tab safe), writes only when something changed, and
audits the change list. Rows bind by setting NAME into a viewScope map (names and scalars only), like the site Settings
page. The page ends its heading row with a "Done" link back to the org dashboard.

**Text per language.** A setting `KnownSettings` marks `.withTranslatable()` (the site title, the sidebar heading,
the footer title and text, the donate card's title and text) may also hold one override per other language the
org's site offers, under the setting's name plus `@` and the language tag (`site.footer.text@es`). Read before
the plain override for a reader in that language (`ConfigCommands.rawFor`), on the org's own row only, so no
language falls back across organizations. `saveOrgSettings` takes such a key only for a translatable setting
and an exact language tag (`KnownSettings.findOrgOverrideKey`); the editor shows one field per other offered
language under each such row (`ConfigCommands.overridesEdit`, `otherSiteLanguages`).

**Derived base URLs.** `reg.mail.baseUrl` and `chat.mail.baseUrl` are the *shared-site* rung only. Every
absolute link about an org -- registration mail (`RegistrationCommands`), org invites (`sendOrgInvite`),
chat mention/reply/photo mail (`EmailChatNotifier`), the daily digest (`ChatDigestSender`), chat invite
links (`ChatCommands.inviteUrl`) -- goes through `site/SiteUrls`: `https://{slug}.{site.orgsites.baseDomain}`
when the org has a subdomain, else the setting's value; the org always comes from the trip/channel/org in
hand, never from the host the sender happened to be on (the senders run under the system context, which
has none). Support-request mail stays on the site URL: its readers are the site's support admins.
`PaymentsResource` accepts a return URL on any org site the live `SiteIndex` knows (`https://` only, whole
host, `RedirectAllowlist.allowsOrgSite`) in addition to `payment.returnUrl.allowedPrefixes`, so a payment
started on an org site returns there without a site admin listing every tenant.

**Mail addresses without a trip.** `MailAddressCommands.orgRecipient/orgReplyTo(def, org)` resolve the
`org` sentinel straight from an `Organization` (distinct names, not overloads: `recipient(def, null)`
callers exist and EL picks overloads by runtime type). From is still never `org`.

**Org-invite copy.** The `org-invite` MAIL starter no longer names a host: `{{siteName}}` (the org's own
name for a subdomain org, else the site's `site.org.name`) and `{{siteHost}}` (e.g. `acme.unitetrip.com`)
are filled by `sendOrgInvite`, and `{{createAccountUrl}}` is the site's login page with the address
pre-filled (name kept for compatibility). Installed template ROWS are runtime-editable and are *not*
rewritten by "Install starter templates" (it only creates missing ones), so a deployment that installed
the older copy must delete its `org-invite` template on the Templates page and re-install, or edit the
row's subject/body to use the tokens; a row installed with the "Create your account" link text keeps
working unchanged (the token's VALUE changed, not its name).

### Branding (org-site look, 2026-09)

An org site's look comes from the org's OWN settings and from nowhere else (user-locked): the shared site's
logo, footer and contact details are literals in the sibling repo's XHTML and stay there, and an org host
**never inherits them** -- every branding def is `.withOrgOnly()`, so on an org host it resolves to the org's
override or, when blank, to the NEUTRAL platform default (never the `config` table's site row, which the
Branding section on the site Settings page can still write but nothing applies). The defs live in
`KnownSettings`' **Branding** section (`BRANDING_SECTION`, right after Site), all `STRING` and default `""`
apart from the two `BOOLEAN`s (`site.theme.dark`, `site.donate.paypalImage`):

| Setting | Blank means | Notes |
|---------|-------------|-------|
| `site.theme.palette` | the platform's default look (`freya-medj-l/d`, `layout-light/dark`) | a MENU: `avocado, blue, green, orange, purple, red, turquoise, yellow` (`THEME_PALETTES`); the Freya build ships `freya-{palette}-{light|dark}` + `layout-{palette}-{light|dark}.css` for exactly these. Also `custom:<id>` for one of the org's OWN palettes ("Custom palettes" below) |
| `site.theme.dark` | light (`BOOLEAN`, default `false`) | the org's own light/dark choice; a VISITOR who has used the topbar's Dark Mode toggle still overrides it for themselves -- see the precedence below |
| `site.layout` | `classic`: the HOME page keeps the content card beside the sidebar | a MENU: `classic`, `full-width` (`LAYOUT_CLASSIC` / `LAYOUT_FULL_WIDTH`). `full-width` drops the card and the sidebar on the home page only, so band sections (`content-templates.md`, "Bands") span the window; `BrandCommands.isFullWidth` is also unconditionally true on the product's marketing host. The Appearance page offers it as the "Page layout" radio |
| `site.logo.url` | the org's name as a text wordmark | http(s) URL |
| `site.favicon.url` | no icon: the page emits `href="data:,"` so the browser fetches no `/favicon.ico` | http(s) URL |
| `site.ogImage.url` | the logo (no logo either: no preview picture) | http(s) URL |
| `site.background.url` | no image, so the background COLOR shows | http(s) URL |
| `site.background.color` | **follow the palette**: `var(--site-bg-default, var(--surface-ground, #333333))` -- a tint of the palette's own color | `#rgb`/`#rrggbb`, validated by `SettingDef.hexColor` |
| `site.footer.title` | the org's name | plain text |
| `site.footer.title.color` | the theme's own footer color (`#feeeee` on the classic layout, the palette's colors on a full-width page) | `#rgb`/`#rrggbb`, validated by `SettingDef.hexColor`; drawn as an inline `style="color:..."`, which outranks the theme on both layouts |
| `site.footer.text` | nothing | one line of text that may hold links and plain emphasis (`a`, `b`, `strong`, `i`, `em`, `u`, `s`, `small`, `br`); cleaned where it is written out by `content.LineHtml`, which says why a footer gets no more than that; a line with no `<` is escaped text; its links take `site.footer.links.color` |
| `site.footer.text.color` | the theme's own footer color | as `site.footer.title.color`, for the line of text |
| `site.footer.links.color` | the theme's own footer link color | as `site.footer.title.color`, ONE color for the Privacy / Terms / Support links, the dots between them, and every link typed into `site.footer.text` |
| `site.contact.name`, `site.contact.phone` | left off the "Questions?" card | the card's email is the org profile's `contactEmail`; the card is hidden when all three are blank |
| `site.donate.url` | no Donate card / menu entry | http(s) URL |
| `site.donate.paypalImage` | the themed Donate button | `true` shows PayPal's own Donate image instead, but ONLY while `site.donate.url` is an https page on paypal.com (`BrandCommands.isDonatePaypalImage`), so PayPal's mark never fronts another site |

**Dark mode has a precedence, not an owner** (`BrandCommands.isDark`): the visitor's OWN choice when they
have made one (the topbar's Dark Mode toggle stores `sessionScope.dark`, read through `getSession(false)`
so no session is ever created, and `false` counts as a choice), else the organization's `site.theme.dark`
on its own site or in its Appearance preview, else light. Everything derived from it -- the theme name, the
Freya layout stylesheet, and `template.xhtml`'s `layout-topbar-{light|dark}` / `layout-menu-{light|dark}`
classes -- reads that one answer, so an org's choice moves all of them at once.

Three `SettingDef` markings carry the rules: `.withChoices(...)` (an ordered, immutable list the settings
pages render as a menu; `hasChoices()`/`allows(value)`), `.withHttpUrl()` and `.withHexColor()`. **One judge
for all save paths**: `ConfigCommands.rejection(config)` checks the declared type, then -- for a DECLARED
key -- the choices, the URL rule (`ContentRenderer.requireHttpUrl`, the same check content placeholders
use) and the hex-color rule (`SettingDef.hexColor`, which is also what `BrandCommands` re-screens with
before the value reaches a `style` attribute); `ConfigCommands.save` (site page) and
`OrgCommands.applyOverride` (org editor, so the Appearance page too) both ask it, and blank is always
"unset". Choices are matched exactly (a palette is a stylesheet path).

**The page background: the palette, a color, or an image -- one of the three.** An image covers the page, so
a color under one is a setting that silently does nothing (the rule chat backgrounds already follow). The
image wins wherever both are somehow set, the Appearance page offers the three as a mutually exclusive
choice showing only the chosen control, and Save CLEARS the settings the choice does not use
(`BrandCommands.forSave`), so what is stored is what shows. With neither set -- an organization that has
configured nothing at all -- an org host renders
`--site-bg:none;--site-bg-color:var(--site-bg-default, var(--surface-ground, #333333))`: **a tint of the
palette's own color** and no image, never the shared site's rainbow photograph, which is a picture of
somebody else's place.

The three rungs of that `var()` chain are in that order for a reason. `--surface-ground` alone tracked
light/dark but NOT hue: it is declared once in the shared `sass/theme/_theme_{light,dark}.scss` partials, so
every light palette was `#F2F4F6` and every dark one `#3E4754` -- green, red and purple sites all came out
the same grey. So the Freya build (sibling repo, `freya/src/main/webapp/resources/sass/`) now has each
palette declare **`--site-bg-default`** in its own `:root`, mixed from that palette's `$primaryColor`:
**7% into white** for a light palette, **16% into `#14171C`** for a dark one (the weights live in
`sass/overrides/_theme_variables.scss`; the `:root` blocks in `sass/theme/_theme_{light,dark}.scss`, which
is where light and dark differ). `--surface-ground` itself is deliberately untouched -- cards and panels
across the whole app read it, and repainting it would move every page of every site.

The light weight is a readability budget, not a taste: the page background shows through beside the
near-white cards, so `--text-color` (`#69707A`) has to survive on it. At 7% the tightest palette -- purple,
`rgb(242.05, 242.54, 254.09)` ≈ `#F2F3FE` -- is **4.52:1**, next to the **4.54:1** the old flat `#F2F4F6`
already had; every other palette lands between 4.68 and 4.80, and 8% would drop purple to 4.46:1. The dark
side runs 10.3:1 to 12.3:1 against `#EAEBEC` and is bounded instead by staying darker than `--surface-card`
(`#293241`) so the cards keep lifting off the page.
`OrgSubdomainPwIT.everyStockPaletteKeepsItsBackgroundReadable` holds all 16 stock combinations to 4.5:1,
and `…anOrgSitePaintsThePalettesOwnBackgroundColor` proves two org sites on different palettes really
compute different `body::before` colors. The literals inside the `var()`s cover a theme that declares neither
property. A `var()` nested in a custom property's value is substituted
where the property is DECLARED -- the `<html>` element, which carries the theme's `:root` block too -- so
`resources/css/site.css`'s own `background-color: var(--site-bg-color, transparent)` (alongside
`background-image: var(--site-bg, url(rainbow))`) sees a plain color, and a shared host -- which sets
neither property -- computes exactly what it always did.

Blank is the stored form of "follow the palette", and a color picker can never hold a blank, so the
chooser has a third radio (`BrandCommands.BG_MODE_PALETTE`, the default) rather than an empty picker: that
is how a blank round-trips through the page.

The pages read everything through **`#{brand}` (`action/BrandCommands`)**, modeled on `SiteCommands`: it reads only the
request's `SiteContext` plus the org row, never session/view scope (the visitor's own dark flag is the one session read
-- via `getSession(false)`, so no session is ever created for a visitor). Off an org host (shared, marketing, no bound
request) EVERY getter answers the neutral/empty value -- `getTheme()` = `freya-medj-l`/`-d`, `getLayoutCss()` =
`layout-light`/`-dark`, everything else null/false -- and the templates branch on `#{site.orgSite}` to keep their
literal chrome; the bean changes no byte of a shared page. On an org host: `getTheme()`/`getLayoutCss()`/`isDark()`,
`getLogoUrl()` / `getWordmark()` (mutually exclusive), `getFaviconHref()` (`data:,` when unset), `getOgImage()`,
`getRootStyle()` (`--site-bg:url(<url>)`, or `--site-bg:none;--site-bg-color:<hex or the palette var>`, for the root
element's `style`), `getDetailFields()` (the branding settings the Appearance page repeats over),
`getFooterTitle()`/`getFooterText()`/`getFooterTextHtml()`,
`getFooterTitleStyle()`/`getFooterTextStyle()`/`getFooterLinksStyle()`
(`color:#hex` or null, re-screened as hex; every footer link is a `p:link`, because a null EL value in a plain tag's
style prints the word "null"), `getContactName()`/`getContactPhone()`/`getContactEmail()` + `isShowContact()`,
`getDonateUrl()` + `isShowDonate()`, `getPageAnalyticsId()` (screened; also answers a shared host). An org whose row
cannot be read gets the neutral look and its slug as the name -- never a broken page. Every URL is re-screened in the
bean even though the save paths validate (a hand-written row bypasses the page): anything with a quote, angle bracket,
backslash or whitespace is dropped (null → the blank behavior), and the background URL is additionally percent-encoded
for the unquoted CSS `url()` context (`( ) ' " ; \ { }`). Text values (footer title, contact) are returned raw for
the page to escape as usual. The one exception is the footer LINE: a page writes it only through
`getFooterTextHtml()`, unescaped, which is `content.LineHtml`'s cleaned HTML with the footer links color on each
link. `getFooterText()` is the stored line, for "is there one" and for a reader that draws no markup; never write it
with `escape="false"`.

**The page side** (sibling repo): `web.xml`'s `primefaces.THEME` is `#{brand.theme}`; `template.xhtml`
puts `brand.rootStyle` on `<html>` (`site.css` reads `--site-bg` with the shared rainbow as the `var()`
fallback), swaps the layout sheet, og:image and favicon per host, and gates the analytics tag on BOTH an
id for the host (`brand.pageAnalyticsId`: the site's own `site.analytics.id` row on a shared host, the org's own
on an org site, the product's own site included, since it is the platform org's site: one id set on the platform
org's Home tab turns its tag and banner on; only the placeholder marketing host no org holds has none) AND the
visitor's consent: the
`trip_consent` cookie (`1`/`0`, one year) that `WEB-INF/consentBanner.xhtml` sets, read straight off the
request so an anonymous page stays sessionless; no id means no tag and no banner. The page view carries no
personal data: `page_location` is the origin and path only (an Editable Page's old address reports as `/p/x`),
`page_referrer` is cut at `?`/`#`, and `page_title` is that same path, never `document.title` (several pages put a
person's name or a transaction note in their title). `topbar.xhtml` (logo or
wordmark), `footer.xhtml`, `menu.xhtml` (the shared site's Overview / Links / Help entries hidden, an org
Donate entry added) and `mainTemplate.xhtml`'s sidebar (Donate and "Questions?" cards from the settings,
"Trips" for "Pilgrimages") branch on `#{site.orgSite}`, so a shared host renders byte-for-byte what it
did apart from the Privacy footer link and the consent banner. `privacy.xhtml` is the stateless cookie
notice. The site Settings page hides org-only rows (`SettingSection.hasSiteSettings()` skips the Branding
section whole); the org editor renders a `choices` def as a menu whose blank item is "None (platform
default)". Fixtures: Beta Corp is fully branded (`FakeData.seedBetaBranding`, incl. `G-BETAFIXTURE`),
Acme is deliberately unbranded; `OrgSubdomainPwIT` pins both and the shared host.

**Never pair a literal text color with `var(--primary-color)`.** Two chrome elements did, and both became
unreadable under a pale palette (yellow, avocado, red and turquoise put DARK text on their primary): the
sidebar Donate button and the topbar "Viewing:" chip. The Donate control is worse than a literal -- it is an
`h:outputLink` wearing `.ui-button`, and every palette's `a:link{color:var(--primary-color)}` outranks
`.ui-button` on specificity, so the label was drawn in the button's own background color and disappeared
whatever palette was chosen. Both now use **`var(--primary-color-text)`**, the theme's own contrast color
for that background, with a literal only as the `var()` fallback.
`OrgSubdomainPwIT.anOrgSitesSidebarFollowsThePaletteAndStaysReadable` computes the rendered colors in a
real browser and fails if the label's color ever equals its background. The rest of the site still carries
inline color literals; sweeping them is a separate, tracked job.

#### The Appearance page and its live preview (2026-09-02)

The **Appearance tab** of the organization settings page (`admin/orgConfig.jsf?orgId=…&tab=appearance`,
an Org Web Dev's; it was its own page, `admin/orgAppearance.jsf`, until 2026-10-29, and that URL now
redirects to the tab) is where an organization sets its look. Two fieldsets:

- **Appearance** -- the color palette as swatch cards (issue #26, 2026-11-15: each card a small picture of the
  page in that palette, its tinted ground, a card with text and an accent chip, drawn in the current Dark mode
  choice; `ThemePalettes`, `#{themePalettes}`, parses the swatch colors out of each compiled `theme.css` and names
  the themes through `BrandCommands.themeName`/`layoutCssName`, so a card cannot name a stylesheet the server would
  not; a card carries its palette in an `f:param` and runs the same preview; the old menu stands in when the
  stylesheets cannot be read), **Dark mode** as a radio right beneath it, the logo and favicon URLs, and the
  background chooser (Color palette / Color with a `p:colorPicker` / Image: the chosen picture shown, the org's media
  library as one-click thumbnails, a URL box and the upload). The page draws the org's STORED look from its first
  render, not only once a preview starts (2026-11-15: on the shared host it used to show the shared site's own
  background until the first change, which looked like that change deleting the org's).
- **Site details** -- every OTHER branding setting that is about the LOOK (`site.ogImage.url`, the footer title and
  text, the three footer colors), as labeled text boxes, in the same preview / Save / Reset flow. Contact name and phone
  moved to the Profile tab and the donate URL to the Home page tab (2026-10-29), beside the contact email and the home
  page they belong with; they are saved there, so the Appearance Save leaves them out of the map it hands
  `saveOrgSettings` (which writes only the keys it is handed) and cannot overwrite them with a stale preview copy. A
  hex-color setting (`def.hexColor`) gets a `p:colorPicker` with `clearButton` instead of a text box: Clear empties the
  field, and blank IS the theme's default, so unlike the page background it needs no separate "default" choice. Coloris
  fires the field's `change` (the page's ajax) when its popup CLOSES on a new value, not as the popup's own box is typed
  in. The bean normalizes either picker shape (with or without its `#`) to `#rrggbb` on preview and save. The page
  repeats over **`brand.detailFields`** -- `KnownSettings.branding()` minus `BrandCommands.DEDICATED_FIELDS`, the ones
  with a control of their own (on this tab or another) -- rather than hand-listing rows, because when this page was
  carved out of `orgConfig.jsf` (which excludes the Branding section whole) those six landed on NEITHER page and a site
  could not be given the contact name and phone its "Questions?" card shows.
  `OrgAppearancePreviewTest.everyBrandingSettingIsReachableOnTheAppearancePage` holds dedicated + detail against the
  section, and `theTwoOrgPagesPartitionTheOverridableSettings` holds branding + `orgOverridableNonBranding()` against
  `orgOverridable()`.

It replaces the generic name/value rows those settings used to get on `orgConfig.jsf`, which now renders
everything else.

**The preview is server-rendered, per user, and scoped to that one page.** The decision behind it: *"The
PrimeFaces theme is designed to be flexible, including per-user. It should be trivial to set the theme in
variables specific to this user and refresh the page. Refreshing from server ensures an accurate preview.
We do not need to show the homepage (for now), but I also do not want it to only be a client-side mock."*
So:

- Every control change posts back, stores the submitted values on that admin's own session
  (`BrandCommands.preview` → `Sessions.APPEARANCE_PREVIEW_ORG` + `APPEARANCE_PREVIEW`, a
  `Map<String,String>` -- **scalars only, never a domain object**), and redirects to the page (a GET, so
  no re-post). The whole document is then rendered afresh with the unsaved values applied: the PrimeFaces
  theme, the Freya layout sheet and the page background really change. A redirect rather than an ajax
  update because `web.xml`'s `primefaces.THEME` is `#{brand.theme}`, resolved while `h:head` renders -- no
  partial update can replace that stylesheet link.
- `BrandCommands` consults the preview BEFORE the org's stored settings, and only then. **The trigger is
  the view id plus the `orgId` request parameter** (`BrandCommands.appearanceViewOrgId`:
  `FacesContext.getViewRoot().getViewId()` equals `/admin/orgConfig.xhtml` (the settings page that holds
  the Appearance tab; `/admin/orgAppearance.xhtml` before 2026-10-29) AND the request's `orgId`
  equals the preview's org). It is keyed that way because the theme is resolved during `h:head` render,
  *before* any `initPage` handler has necessarily run -- a request-scope flag the page sets would be too
  late, so the preview would apply unreliably. The page carries `?orgId=` on every GET (that is what the
  redirects go to: `BrandCommands.appearanceUrl(orgId)`, `/admin/orgConfig.jsf?orgId=…&tab=appearance`, so
  a preview, Save or Reset lands back on the Appearance tab) and re-supplies it on postbacks with one hidden
  field, so the parameter is always there. While a preview is in force the WHOLE settings page wears it,
  whichever tab is showing: it is one view.
- The session is read with `getSession(false)` and **never created**: a request with no session gets the
  stored values, like every other visitor.
- **Cancel** clears the preview; **Save** writes through `OrgCommands.saveOrgSettings` (which re-checks
  the caller, `OrgSettingsDoor.mayWrite` -- the preview itself is not an authorization point, it only shows a caller
  their own
  submission) and then clears it. Arriving at the page fresh -- a non-postback GET with no preview for that
  org -- always seeds from the stored values (`BrandCommands.appearanceEdit`), so what is on screen is never
  a stale copy of an earlier visit.
- Nothing else is affected: another page, another organization, another person's session, and the org's
  live site all read the stored values. Off the org's own host only the palette and background preview (the
  logo, footer and contact card are `#{site.orgSite}`-gated in the shared pages), which is why the page is
  most useful opened on the organization's own site.

Guarded by `OrgAppearancePreviewTest` (background precedence, the hex rule, and each half of the trigger)
and by `OrgSubdomainPwIT.anOrgAdminPreviewsAPaletteBeforeSavingIt`, which changes the palette on
`acme.localhost`, proves the new theme stylesheet is in the markup with nothing saved, cancels, saves, and
restores the fixture.

#### Custom palettes: an organization's own colors (2026-11-15)

An organization can make its own color palettes, as many as 20, each with a name, and choose one for its site the
same way it chooses a stock palette. Owner decisions (2026-11-15): **build-time generation** (no theme compiler at
runtime, no new dependency), a palette covers **the accent family, the text and the surfaces**, **several named
palettes** per org, and **dark mode is derived automatically, with per-color overrides**.

**How a palette is drawn.** The Freya build generates ONE more theme pair, `freya-custom-{light|dark}` plus
`layout-custom-{light|dark}.css` (`medjugorje/freya/src/build/GenerateCustomTheme.java`, which says how: Sass
compiles the stock theme once per input with a sentinel color, every position that moves is attributed to its input
and fitted as the input itself, a translucent copy, a mix with a constant or an HSL lightness shift, and the build
fails on anything it cannot explain or on any stock palette the generated sheet does not reproduce). Every
palette-dependent color in those sheets reads a **`--ct-<input>`** custom property (`--ct-primary-color`,
`--ct-shade000`, `--ct-body-bg-color`, ...), and the sheets declare the base palette's (Blue's) values as defaults,
so a page rendered without an org's values still draws as Blue. The generator also writes
`freya-layout/custom-theme-inputs.json`: every input, and every stock palette's value for it in both modes.

**Storage.** `Organization.customPalettes`, a list of `CustomPalette {id, name, source, light, darkOverrides}` on
the org row (the `sitePages` precedent; no table). `light` holds every light input; `source` is the stock palette
it was cloned from; `darkOverrides` holds only the dark colors set by hand. The palette setting stores
**`custom:<id>`** (`CustomPalette.ref()`); `OrgCommands.saveOrgSettings` accepts that value only for a palette THIS
org's row holds, and the id never changes, so a rename keeps the site on it.

**The dark set is derived, once, on the server** (`CustomPalettes.darkInputs`): the source palette's stock dark
values; the accent family moved one step up when the light accent family differs from the source's (dark accent
= light soft shade, dark hover = light accent, dark pressed = light hover, `ThemeColorMath.darkAccentFamily`;
every stock palette but the platform default's own is built exactly that way, `ThemeColorMathTest`); then the
overrides. The editor asks for it over ajax rather than repeating the rule in the browser.

**Resolution.** `BrandCommands.palette()` keeps a `custom:<id>` only while the org's row holds that palette (a
deleted one, or an id another org holds, falls back to the platform default); `themeName`/`layoutCssName` map every
custom palette to the one custom pair; `getRootStyle` (through `rootStyleWith`, the ONE expression on
`template.xhtml`'s `<html>`, so a conference page's own background keeps them) appends the palette's `--ct-*`
values in the current mode. The REST look carries them too (`OrgBrandingDto.customColors`, `api-contract.md`).
Every value is re-screened to `#rrggbb(aa)` and every name to a plain token on the way to a style attribute.

**The pages.**
- **Appearance cards** (`themePalettes.cards(orgId, dark)`): the stock cards, then the org's own (built from their
  stored colors), then a dashed **New palette** card (shown while `customPalettes.canAdd`) that starts from the
  current choice. Under each card one clone command, **Customize** on a stock card (the platform default's card
  clones `medj`) or **Duplicate** on an org palette, plus **Edit** and a confirmed, red **Delete** on an org palette.
  Cloning stores NOTHING: it opens the editor on a draft (`customPalettes.newEditorUrl`, `?orgId=&from=`), and
  only the editor's first Save creates the palette (`saveNew`), so looking costs nothing and leaving discards it.
  The draft says so on the page, and its stock source is settled when the editor opens, so a duplicate whose
  original is deleted meanwhile still saves (its colors are all in the submission).
  Deleting the palette the site uses clears the setting in the same save, and a delete from either page drops the
  palette from this admin's unsaved Appearance preview (`BrandCommands.forgetDeletedPalette`); the page reloads
  with an `info` message saying so.
- **The palette editor**, `admin/orgPalette.jsf?orgId=&paletteId=` for a stored palette or `?orgId=&from=` for a draft
  (not `id`: a form field named `id` shadows the form element's own `id` property). It opens light whatever the
  visitor's own Dark mode (`BrandCommands.isDark` answers false there). The WHOLE page is the preview: `BrandCommands`
  draws this view in the custom theme with the palette's values, and `resources/trip-js/paletteEditor.js` sets a
  `--ct-*` property on every picker change, so the page recolors with no round trip. Four groups of colors, each labeled
  by what it DRAWS (`CustomPalettes.fields`, from Freya's own notes; the same input draws different things in the two
  modes, and an input the catalog does not know yet is still offered by name); **Match the accent shades** fills the
  hover, pressed and soft shades and the text on the accent from the accent (`ThemeColorMath.accentFamily`); **Show dark
  mode** swaps the theme pair and shows the dark colors, where a changed color is an override and **Automatic** drops
  it; a sample panel shows the components the colors draw; a **Readability** list measures five pairs
  (`CustomPalettes.READ_PAIRS`) in both modes. Saving a pair that is hard to read is allowed, and the save message
  repeats it. A leave-page guard holds unsaved changes until a Save SUCCEEDS (the ajax answer's `saved`).
- **The trip page style editor**: Preview as and Readability include the org's own palettes
  (`themePalettes.json(orgId)` entries carry their `vars`, which `tripTheme.preview` sets and `reset` restores), for
  a viewer who may edit the org's styles ONLY: the dialog is built for every signed-in viewer, so the page hands
  anyone else the stock list (an org's palette names are admin configuration, never another org's to read).

Tests: `CustomPalettesTest`, `ThemeColorMathTest`, `BrandCommandsCustomPaletteTest`, `OrgsResourceTest`, and
`CustomPalettePwIT` end to end.

#### Brand colors: an organization's own named colors (2026-11-16)

Owner decisions: brand colors are ORG-WIDE (set once on the Appearance tab, available whatever palette the site uses,
stock or own, never inside a palette); each has one color and an OPTIONAL dark value (blank = the same color in both
modes); the rich-text editors' color buttons offer theme colors and brand colors ONLY (no stock palette, no hex box).

- **Stored** on the org row: `Organization.brandColors`, a list of `BrandColor {id, name, light, dark}`, at most 12
  (`BrandColors.MAX_COLORS`), names 1 to 30 characters and unique in any case, every value an opaque `#rrggbb`. The id
  never changes, so the page variable `--brand-<id>` survives a rename. Written only through `#{brandColors}`
  (`BrandColors.save`/`delete`): an uncached org read, `OrgSaveScope.SITE_CONFIG`, the version-checked save and an
  audit record,
  the `CustomPalettes` pattern. `colorsOf` re-screens a stored row (a bad light value drops the color, a bad dark one
  reads as none) because the values land in style attributes.
- **On the page**: `BrandCommands.getOrgColorVars` adds `--brand-<id>:<value for the mode>` after the palette's
  `--ct-*` colors, so `getRootStyle`, `rootStyleWith` and the app embed carry them on the org's site. The embed also
  adds the TRIP's org's colors whatever host the app asked on (`TripPageCommands.embedCss`). Off the org's site
  (the shared hosts) nothing defines them, and content draws each color's fallback (below).
- **In the editors** (`EditorColors`, `#{editorColors}`, read by `WEB-INF/richEditor.xhtml`): text colors Text,
  Accent and the four status colors; highlight colors Accent soft, the four status panels and One step off; then the
  brand colors in both. Each swatch carries its property and the org's current LIGHT value, resolved from the org's
  compiled theme (`ThemeVars`, which follows `var()` chains, decimal `rgb()`, and the custom theme's
  `color-mix(..., transparent)`; translucent values are laid over the org's card). A web editor inserts
  `var(--name, #rrggbb)`: the page follows palette and dark mode, and print and the shared site draw the fallback.
  The phone apps carry no theme stylesheet, so the REST look hands them every editor color per mode
  (`OrgBrandingDto.editorColors`, `EditorColors.modeValues`, beside `brandColors`) for their rich-text wrappers to
  declare on a fragment's root. Both apps declare them (2026-11-16) on the rich-text web views they render server
  HTML in (trip documents, a trip description), for the reader's current scheme; an app build from before then draws
  each fallback, so a pale highlight sits under its white dark-mode text. A `mailEditor` (mail merge, MAIL templates)
  inserts the `#rrggbb` alone. Deleting a brand color rewrites nothing: text in it keeps its fallback and
  stops following dark mode, which the Delete confirm says.
- **Appearance tab**: a Brand colors fieldset under Appearance lists each color (light and dark swatches, name, how it
  reads as text on the org's cards in each mode, `BrandColors.readNote`), with Edit and Delete (ids on `f:param`s) and
  Add, which open ONE dialog bound to scalars (`viewScope.bc*`) whose Save stores at once (no preview, unlike the
  rest of the tab). A new color starts on the org's accent (`starterColor`).
- **Who sees names**: a color's NAME is the org's own configuration, never another org's to read (review finding
  trip-manager 805aa082de4f F1/F2). Two gates: `EditorColors.json` puts the brand swatches in only for a caller who
  belongs to the org (a member, one of its admins, or a site admin; cached reads), so a signed-in person from
  another org, or a Hotel Operator on the lodging page, gets the theme colors alone; and each host renders the colors
  element only where an editor can open for this viewer (`richEditor.xhtml`'s `editorColorsShown` param: the
  itinerary passes its trip-manager flag, the content sections their edit right). The trip page style editor lists
  the colors (a Brand group under More, each inserting `var(--brand-<id>, #light)`) only under
  `tripStylesheets.canEdit`; the REST look carries `{var, light, dark}` without names.

Tests: `BrandColorsTest`, `EditorColorsTest`, `ThemeVarsTest`, `BrandCommandsCustomPaletteTest`, and
`BrandColorsPwIT` end to end.

#### Uploading the four images (2026-09-02)

Each of the four image settings -- logo, favicon, link preview, page background -- takes an **upload beside
its URL box**, cropped in the shared dialog and stored by the site itself, so an organization never has to
find somewhere else to host its own logo. `WEB-INF/brandImageUpload.xhtml` is that half of a field (the
button, the recommendation, the replace warning and the recovery list), included once per field.

**Storage: `action/BrandingPhotos`, keys `org/{orgId}/branding/{role}-{version}.{ext}`.** Modeled on
`ProfilePhotos`, not on the media library, for two reasons. The same one that made profile pictures
versioned -- these objects serve with a day-long cache through CloudFront AND through browsers, a browser
cache cannot be invalidated at all, so a replacement must be a NEW key or "replace the logo" takes effect
tomorrow. And the media-library write path skips entirely with no bucket configured (local mode, every
webtest), which would leave the feature unexercisable in a browser; the local in-memory store behind
`web/BrandingPhotoServlet` (`/branding-photos/*`, GET only, anonymous -- a logo is fetched by every visitor)
is what makes the webtest real. There are no media-table rows: `listKeys` on the role prefix is the whole
inventory, seeded once per organization. Writing AND listing both require the org's Org Web Dev
(`OrgSaveScope.SITE_CONFIG`), asked in the
storage bean rather than trusted from the page.

**Replaced images are kept, and that is the recovery.** The newest `KEEP_VERSIONS` (5) per role survive;
past that the oldest are deleted so a site that re-uploads weekly cannot grow without bound. Each field's
collapsed "Previous images" disclosure lists them newest-first with a "Use this" button that points the
setting back at one (`BrandingUploadCommands.useVersion`; the KEY carries its own organization and role, so
a foreign one simply does not match). The warning beside each Upload button says both halves of this up
front: uploading replaces what the site shows now, and what it replaces can be put back.

**Rotating a previous image (2026-10-30)** is the "Use this" round trip with a turn in it:
`BrandingUploadCommands.rotateVersion(orgId, key, "left"|"right")` (same key/role/web-dev checks as
`useVersion`) reads the version's bytes (`BrandingPhotos.currentBytes`, tenancy-checked like a write), turns
them a quarter, and stores the result as a NEW version (the turned-from one stays in the list, and the usual
prune to five applies), then points the page's PREVIEW at it; the page's Save still decides. The logo and
favicon stay PNG (alpha kept; the favicon stays square); the link preview and background are re-encoded within
their 1 MB budgets. A turned link preview is tall, which link previews do not expect, so that one warns rather
than refusing.

**One bean, four roles** (`action/BrandingUploadCommands`, `#{brandingUpload}`). The shared dialog has fixed
component ids and one `widgetVar`, so a view can mount it exactly once -- the role is therefore chosen when
the dialog OPENS (`startUpload`) and rides the session beside the pending-upload token, and the bean answers
the dialog's header and crop ratio from it. The dialog's own contract is unchanged; what is new is that
`cropAspect` is a **parameter** rather than a choice between square and free, because every caller wants a
different shape. `action/BrandingRole` holds the four:

| Role | Crop | Stored as | Size | Warns below |
|------|------|-----------|------|-------------|
| `logo` | free (a logo is rarely square) | **PNG** | fits 512x512, never enlarged | 512 px long side |
| `favicon` | square | **PNG** | exactly 48x48 | 48 px |
| `ogImage` | **1.91:1** (Open Graph) | JPEG | ≤1200 wide, ≤1 MB | 600 px |
| `background` | free | JPEG | ≤1920 wide, **≤1 MB** | 1920 px |

PNG for the logo and the favicon is not a detail: `processSquare` and `encodeJpeg` both flatten alpha onto
white, which draws a white box behind a transparent logo on every page -- hence `PhotoProcessor.cropToPng` /
`cropToSquarePng`, with `cropToBoundedJpeg` for the two that are shaped and byte-capped. PNG is also the
only honest favicon answer here: browsers accept it for `rel="icon"`, and `ImageFormat` supports neither ICO
nor SVG (the page's hint says so). The byte cap (`encodeJpegWithin`) steps quality down first and only then
halves the image, and refuses -- naming the budget -- rather than storing something that loads on every page
of a site. An area below the recommendation is a WARNING, never a refusal: the same rule badge pictures
follow.

**Where the URL lands: the page's preview, not a row.** A confirmed upload stores the image, writes its
public URL into the Appearance page's unsaved values, and sends the browser back to the page -- so an
uploaded image previews exactly like a typed URL and the page's own Save / Cancel still decide. Choosing a
background image also moves the three-way chooser to Image, or the page would come back showing a color.
Two things this needed:

- the dialog's forms are SIBLINGS of the page's form and post without its `orgId` parameter, so the view-id
  trigger above cannot fire for them -- hence `BrandCommands.previewFor(orgId)`, which keys on the
  organization alone (`preview()` is now that, plus the view-id question). Without it an upload would revert
  whatever else the admin had in flight.
- nothing an ajax response could replace would redraw the logo, the favicon or the background, so the bean
  publishes the page's URL as the `brandUrl` callback param and the dialog's `afterStored` JS goes there.

**In local mode the stored URL is still ABSOLUTE** (`http://{host}:{port}/branding-photos/...`, built from
the request in hand). It has to be: these URLs land in settings declared `withHttpUrl()`, so a
context-relative path is refused on save and dropped again by `BrandCommands.safeUrl` before it could reach
an attribute -- it would look stored and show nothing.

Guarded by `BrandingPhotoProcessingTest` (alpha survives, exact dimensions, aspect cropping, the byte cap),
`BrandingPhotosTest` (keys, versions, pruning, tenancy), `BrandingUploadCommandsTest` (the dialog contract
per role, the refusals, recovery), `BrandingPhotoServletTest`, and
`OrgSubdomainPwIT.anOrgAdminUploadsALogoAndCanStillPutBackTheOneItReplaced`, which drives the real cropper
on `acme.localhost` and restores the setting afterwards.

### One login across the org sites (shared cookie, 2026-09)

One Person, one login: a session established on any host under the org-site base domain
(`unitetrip.com`, `www.unitetrip.com`, every `{slug}.unitetrip.com`) is the same session on all of them,
because the session cookie carries `Domain=unitetrip.com` there. The shared hosts
(`visitqueenofpeace.com`, `localhost`) and every org's custom domain keep host-only cookies, and a login on
one of them never reaches the other sites (cross-registrable-domain SSO is deferred).

- **The domain is stamped by the container, not the application.** Tomcat writes the `JSESSIONID`
  `Set-Cookie` below any servlet-level wrapper, and a static `sessionCookieDomain` would stamp the org
  domain on vqop responses too (browsers reject a Domain that does not cover the host). So the private
  repo ships a per-context `CookieProcessor` (`medjugorje/tomcat-ext`, `SiteCookieProcessor`, a jar in
  `tomcat/lib`, named in `conf/context.xml`) whose `generateHeader(cookie, request)` widens EVERY cookie --
  the session cookie, `trip_remember`, and their max-age-0 deletions -- when `request.getServerName()` is
  the base domain or under it. Application code never sets a cookie domain; the webtest harness installs
  the same processor on its embedded context.
- **Logout signs out everywhere.** `Sessions.logout(request, response)` invalidates the session and
  expires the cookie (widened by the processor on an org host); on org hosts it also emits raw host-only
  deletions of `JSESSIONID` and `trip_remember` for browsers still holding pre-SSO host-only copies
  (Tomcat serves whichever presented session id is still valid, so a stale host-only cookie could otherwise
  keep a signed-out browser signed in). `RememberMeService.revoke` deletes the row of EVERY presented
  remember-me cookie for the same reason. Both `PassCommands.logout` and `POST /api/auth/logout` funnel
  through it. At login a leftover host-only cookie is harmless: an invalid id is skipped by Tomcat.
- **Org context never comes from the session.** One session now serves several sites; the site is
  `SiteContext.current()` (the request host), full stop. Passkeys already span the subdomains
  (`PasskeyService.rpIdFor` collapses to the registrable domain).

### Membership from the org sites (self-join, 2026-09)

Exactly two events make a person a member of an org on their own, both on `OrgCommands` and both audited
with their reason; nothing else does -- **browsing an org's site never joins**, however long, however
signed in:

- **Sign-up on an org site** -- `joinSiteOrgOnSignup()`, called by `account/createAccount.xhtml` right
  after `createCredsSession` established the new account's session: the signed-in caller joins the site's
  org (`SiteContext.current()`; a no-op on shared/marketing hosts). It takes no org id, so no page can be
  talked into joining an arbitrary org.
- **Registration for an org's trip** -- `joinOnRegistration(trip, travelerId)`, called by
  `RegistrationCommands.registerParty` for each traveler whose row was just saved (a refused registration
  joins nobody; a family manager's registrations join each traveler). Org-less trips are a no-op.

Invite acceptance already produces a membership through the org People page's add path.

## Local-mode fixtures (`FakeData`)

Gamma Guild (`GAMMA_ORG_ID`, slug `gamma`) is the menu-tree fixture: its page list is stored as a tree with a
renamed Trips ("Journeys"), a custom menu "Resources" (`GAMMA_MENU_ID`) holding a link, a page gated on
`peopleAdmin` (`staff-notes`; nobody is seeded with it there), a redirecting page (`our-story` to `about`) and a
sub-menu "Guides" with one page, plus a hidden page (`novena-day-1`), a donate link (`GAMMA_DONATE_URL`) and a
Help link added after the tree was stored, so its Help reads Donate, Make Payment, Contact Us: the built-in
rows above the organization's own, the opposite of a list from before the tree. It has no member and no org admin: the
`admin` persona manages it as a site admin, so no seeded person gains an organization by it. Acme's and Beta's
lists are seeded in the shape from before the tree, and must keep reading correctly without a write.

Acme trip `3f7a9c15…` (Kevin on the roster -- demonstrates the removal guard), `emailAdmin@CFPW` → user2,
`peopleAdmin@CFPW` → user4, and Acme's allow-list excludes `paymentsAdmin` (Kevin cannot grant it).
`viewFinances@Acme` → user6 (Matt, a plain Acme member on no Acme trip): he reads the money pages of Acme's
trips and of no other organization's.
Kevin (user3), Acme's org admin, holds beside that only what the seed grants him as an admin grants himself:
`addTrip@Acme`, and `tripMgr` plus `tripView` on the Acme trip (`FakeData.seedKevinsOwnGrants`). Beside those and
Store Admin (`FakeStore`) he holds no privilege, which makes him the fixture for an admin without one.
