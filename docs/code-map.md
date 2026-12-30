# Code map: action beans and the conference / trip page / checkout / check-in overview

Reference detail that used to sit in `CLAUDE.md`. Nothing loads this file automatically: read it when you need to find a
bean by its EL name, or before touching conferences, trip pages, checkout or check-in. Paths are relative to the repo
root.

## CDI action beans (`org.paulsens.trip.action`)

`@Named @ApplicationScoped` beans exposed to JSF EL. Current names: `trip` (TripCommands), `people` (PersonCommands),
`reg` (RegistrationCommands), `txCmds` (TransactionsCommands), `ledger` (LedgerCommands -- the per-organization
ledger: every balance and statement names ONE organization; `overview` is the whole Balance page,
`familyOverview` the same for a family manager with every member's balance for the pills, `tripStatement` one
trip's books for a viewer there only by a trip finance role, `tripAndOrgBalances` the Trip Contacts figures,
`tripBooks` the trip payments report's rows; `docs/payments.md`,
"Balances are per organization", before touching it or any page that shows a balance; its arithmetic is the
plain class `LedgerStatements`, which the ledger migration's verifier runs too), `todo`, `bind`, `priv`,
`pdv`, `pass`, `mail`, `chat`,
`audit`, `auditView`, `config` (ConfigCommands -- admin Settings page), `media`, `reports` (ReportCommands -- the trip
report pages' scalar rows; see `docs/reports.md`), `profilePhotos`, `chatPhotos` (ChatPhotos -- chat photo
storage/staging/album), `photoChat` (PhotoChatCommands -- per-photo comment threads/reactions; see
`docs/photo-comments.md` before touching), `chatAlbum` (ChatAlbumAccess -- a trip's chat album as a reader admitted only
through the chat sees it, the trip photos page's guest door), `content` (ContentCommands -- template-driven page
sections), `pageTranslate` (PageTranslateCommands -- a page's automatic translation into a language version and
its per-section updates; see `docs/i18n.md`, "Automatic translation") and `contentTemplate` (TemplateCommands --
the template manager; see `docs/content-templates.md` before touching either -- MAIL-kind templates are
runtime-editable email copy rendered by `MailCommands.sendManagedTemplate`, tokens filled by Java only),
`mailJourney` (MailJourney -- the templates page's emails along a trip, read from `mail/MailCatalog`; see
`docs/content-templates.md`, "The email journey"), `tripNav` (TripNavCommands -- the trip navigation: every page
of one trip the signed-in person may open, in a Trip and a Manage group, each entry on the rule its own page
admits by through `TripNavReach`; drawn by the pages repo's `WEB-INF/tripShell.xhtml` as a side rail, and on a
phone a bottom bar), `tripOverview` (TripOverviewCommands -- the trip Overview page's tiles, `trip/overview.xhtml`:
what is next, to-dos, balance, chat, photos, lodging, staff; it reads every fact through the bean that owns it),
`itineraryPage` (ItineraryPageCommands -- a person's itinerary as days, on `ItineraryDays`, which the shared
itinerary uses too), `tripPeople` (TripPeopleCommands -- the trip People page, `trip/tripContacts.xhtml`: the
cards, the one person whose panel is open, the leaders kept listed over the roster cap), `family`
(FamilyCommands -- family accounts; the create-and-link security boundary, see `docs/family-accounts.md`), `support`
(SupportChatCommands -- the support:main channel; requests post without membership), `myEmail` (MyEmailCommands --
the My email page, `account/email.xhtml`: gathers each trip chat's email and alert choices and writes them through
ChatCommands; stores nothing of its own, and never changes the address, see `docs/push-notifications.md` "My
email"), `mailProblems` (MailProblemCommands -- delivery problems on the pages: a person's own address, an
organization's Delivery problems list, "Try again"; `docs/mail-problems.md`), `orgPages` (SitePageCommands -- an
org site's menu tree, its pages and links: Menus & Pages (`admin/orgPages.xhtml`), the site menu (`WEB-INF/menu.xhtml`),
`page.xhtml`; `canView`/`hostFor`, the Editable Pages view gate; `docs/org-admin.md` "The menu tree"), `metrics`
(MetricsCommands -- the metrics dashboard: who may see it, the hub card's link, each `metric-graph`'s data;
`docs/metrics.md`), `legacyPages` (LegacyPageCommands -- the shared menu's links to the hand-written pages another
organization now holds as Editable Pages, from `web/LegacyPages`; see `docs/org-admin.md` "Hand-written shared pages"),
`payPage` (PayPageCommands -- the org-aware "How to pay" page, `trip/pay.xhtml`: `destination` / `inApp` is THE
in-app-or-how-to decision that `pay.xhtml` and `payment.xhtml` both redirect on, `orgIdFor` and `payPageKey` say whose
page a request is for, `ensurePage` seeds its starter text once per organization; `docs/org-admin.md`, "The pay
page"), `org` (OrgCommands -- organizations, THE tenancy boundary: membership, org-scoped privileges + the
per-org allow-list, processor configs, the payment-config ladder; see `docs/org-admin.md` and `docs/payments.md` before
touching), `procSetup` (ProcessorSetupCommands -- the org processor page's setup checklist, `pay/ProcessorSetup`, and
its one Save; `docs/payments.md`, "Keys"),
`tripPartners` (OrgTripPartners -- the organizations an org shares its public trips with, named by site
address on the Profile tab; `docs/org-admin.md`, "Trip partners"), `orgMail` (OrgSendingAddress -- the address an
organization mails From (its contact, its `<slug>@` alias, the shared no-reply or a site admin's custom From), the
tenancy rule on the org-site base domain, and `inboundRoutes`, which addresses are forwarded to which contact;
`docs/org-admin.md`, "The organization's sending address"), `mailRoutes` (`mail/MailRoutes` -- keeps the
`mail_routes` table in step with `inboundRoutes` after every organization save and at startup, single-flight in the
background, inline in local mode; reads the inbound sync's status row for the account's static forwarding names
and for the Mail forwarding panel on `admin/organizations.xhtml`, whose Resync is `publishNow`; same doc),
`payment` (PaymentCommands -- the whole payment
flow in Java: quote/start/complete/cancel + reconciliation + paymentsAdmin sandbox; see `docs/payments.md`),
`payMethods` (PayMethods -- "How you pay", step 1 of an inline payment on the payment page, a priced registration
and a store checkout: each method's total, and the start for the picked method; `docs/payments.md`, "Choosing the
method before the payment starts"),
`payFeeRange` (PayFeeRange -- the amounts step's fee range over the methods the processor's account has on, on the
payment and priced registration pages; `docs/payments.md`, "The amounts step's fee range"),
`paymentLookup` (PaymentLookup -- staff's read-only "Find a payment" by any reference, audited once per lookup;
`docs/payments.md`, "Finding a payment"), `site`
(SiteCommands -- the request's resolved `SiteContext`: shared /
org / marketing host, its page key, org name, org-site URLs; the ONLY sanctioned window onto which site a request is for
-- never copy its answers into session or view scope; see `docs/org-admin.md` "Organization sites"), `brand`
(BrandCommands -- the org site's look: theme/layout names, logo or wordmark, favicon, footer, contact card, donate link,
analytics id, ALL from the org's own org-only Branding settings; neutral/null on every other host so shared pages keep
their literal chrome, except `pageAnalyticsId`, the shared hosts' id from the site's own row; see `docs/org-admin.md`
"Branding"), `brandingUpload` (BrandingUploadCommands -- the Appearance page's four image uploads through the shared
crop dialog, ONE bean carrying the `BrandingRole` chosen when the dialog opens) and `brandingPhotos` (BrandingPhotos --
their versioned `org/{orgId}/branding/{role}-{version}.{ext}` store, whose KEPT previous versions are what makes a
replaced image recoverable; see `docs/org-admin.md` "Uploading the four images"), `lodging` (LodgingCommands --
accommodations, room types, rooms, floor maps, offers, reservations, the room-assignment board, lodging bills, the
itinerary rows; see `docs/lodging.md` before touching), `budget` (BudgetCommands -- the trip's planning budget: typed
inputs, shared and per-person lines, lodging lines reading the trip's options live, the page's rows and the dashboard
headline; edit = tripMgr/tripFinAdmin, view adds tripFinView and viewFinances in the trip's org; arithmetic in
`pay/BudgetMath`; see `docs/budget.md`; both gates live in `TripFinanceGate`, shared with the expense report),
`expenses` (ExpenseCommands -- the trip's shared expense report: details, currencies, expenses matched to budget lines,
the submit stamp, budget vs actual, payments recorded behind the narrower settle gate (site admin or `tripFinAdmin`
only, `TripFinanceGate.canSettle`); arithmetic in `pay/ExpenseMath`; the PDF (`ExpenseReportPdf`, receipts appended) and
the email to the org's treasurer (`finance.treasurer.email`) through `MailCommands.sendWithAttachment`, the ONE send
that carries a file (raw MIME over SES `SendRawEmail`); both money PDFs draw with `action/PdfSheet` and download from
`web/TripMoneyPdfServlet`; see `docs/expense-report.md`), `spendCategories` (SpendCategoryCommands -- the
organization's category list behind both pages' Category menus and its editor, the dialog
`WEB-INF/categoryDialog.xhtml`; see `docs/budget.md`, "Categories"), `expenseReceipts` (ExpenseReceipts -- the
report's receipts,
images or PDFs, in the media bucket under `receipts/{tripId}/` and slot `receipts-{tripId}`, served ONLY by
`web/ExpenseReceiptServlet` at `/expense-receipts/{id}` behind the report's view gate: never a CDN URL, fenced out of
every media listing, and the CDN denied the prefix by `MediaStack`), `lodgingAccess` (LodgingAccessCommands -- the
lodging gates' bodies, re-exposed by `#{lodging.can*}`, and `forTrip(tripId)`: ONE per-request `LodgingAccess` --
`internal`, `operatorAccIds`, `allowedAccIds`, `canAssign`, `operatorHere` -- that `trip/lodging.xhtml` and
`roomInvoice.xhtml` keep as `requestScope.access`; also `mayNameTrip`, the one naming rule for cross-trip reads),
`hotel` (HotelCommands -- the same hotel seen from its own side: the nights its rooms are blocked and how full it is
across EVERY trip staying there, counts and dates but never a guest's name in the calendar; plus `tripRows`, the Trips
tab's rows for the hotel's OPERATORS alone, which DO name the guests at their hotel across orgs -- the documented
tenancy extension; same doc), `tripPictures` (TripPictureCommands -- a trip's cover and gallery: the editor's Pictures
dialog and the REST picture endpoints; `docs/trip-pictures.md`), `tripStaff` (TripStaffCommands -- the trip editor's
Spiritual Director and Coordinators dialogs: People Admin for the trip's org only, its members only;
`docs/org-admin.md`, "Picking staff takes People Admin"), `AlbumPhotoSource` (no EL name: trip albums as a source
of pictures, which albums and photos "Choose from Albums" offers per scope, reached only through `albumChooser`),
`albumChooser` (AlbumChooser -- the one album dialog's dispatcher: a named use decides the bean and the scope),
`albumLibrary` (AlbumLibrary -- album photos copied into the media library), `orgPhotos` (OrgPhotos -- an
organization's own photos, uploaded from a device through `web/OrgPhotoUploadServlet` and offered again by the
"Choose a Photo" tabs of that dialog; never a chat or app source; all four `docs/album-picker.md`),
`tripCards` (TripCardCommands -- the Trip Listings section's picture cards: link, one registration state, cover or
fallback, the featured next departure; same doc) and `lodgingUpload` (LodgingUploadCommands -- hotel photos, room-type
photos and floor plans through the shared crop dialog into slot `lodging-{accId}`), `ratePlans` (RatePlanCommands --
hotel rate plans and their write-through link to offers: a plan is the hotel's COST side only (`canEditCost` is its one
gate), `savePlan` fans the cost out to every linked option and never recomputes a bill, `attach(AttachForm)` on the trip
side creates the option WITH its own participant price, `detach` cuts it loose; see `docs/lodging.md` "Rate plans"),
`waiver` (WaiverCommands -- trip documents: an org's versioned library, a trip's pinned versions with the re-sign
decision, the two-box signature, the `WAIVERS_REQUIRED` registration gate and the signed-copy PDF; see
`docs/waivers.md`), `reminder` (ReminderCommands -- a trip's Communications page: scheduled messages that are drafts
until a facilitator approves the exact wording and date, the one-pass `review`, the test send, the sender and the sent
history; `ReminderSender` is the single path to a mailbox and `reminder/ReminderSweep` the quarter-hour sweep; see
`docs/reminders.md`), `orgMessages` (OrgMessageCommands -- an organization's Messages page: the "Can we help you?"
email and the suggested messages its new trips start from; see `docs/reminders.md`, "Organization messages"),
`accountNotices` (AccountNotices -- the new-account notice, one editable email for the page and the app; see
`docs/content-templates.md`, "Notices and chat mail"), `mailMerge` (MailMerge -- the mail merge's send, preview
and rules: `{{field}}` substitution through `MergeText`/`MergeValues`, never EL; the `emailAdmin` bounds are
`OrgCommands`' own), `checkin` (CheckinCommands -- tickets, staff check-in, counts, the trip-bound balance, batch
badges and the export rows; see `docs/checkin.md`),
`tripStylesheets` (TripStylesheets -- the live stylesheet editor every content page's Styles button opens: one
`text/css` library item per sheet under `org/{orgId}/stylesheets/` (or `stylesheets/` for the shared library), saved in
place with a `rev` bump and a CDN invalidation, gated to the page owner's stylesheet editors, with Use on this page,
Stop using, Delete, the "Classes on this page" report and the CodeMirror completion; local bytes served by
`web/StylesheetServlet`; see `docs/conference.md` "Look and feel"), `pageStyles` (PageStylesheets -- which
stylesheet each content page links and who owns the choice: the trip, the organization row, or the shared
`site.pageStylesheets` setting; the head link of every content page; see `docs/content-templates.md`, "A page's own
stylesheet"), the Store's beans (`docs/store.md`, required before touching any of them; every one answers for ONE
organization): `storeAccess` (StoreAccess -- the store's gates: available, open, `canManageStore`, `canManageItems`;
the site administrator's opt-in switch `setStoreAvailable`; `orgIdFor`, THE organization of a store page, and
`viewer`, the caller as that organization's products see them), `store` (StoreCatalog -- the storefront's reads: the
catalog, one product, variants and option pills, badges and order windows, the seller's identity, the published
policies, every store URL), `storeCart` (StoreCartCommands -- the cart cookie's commands and the quote; `priced` is
THE pricing rule and the only caller of `store/StoreQuotes.quote`), `storeCheckout` (StoreCheckoutCommands -- starts
an order's payment on the payment pipeline and is the return page's completion and cancel doors), `storeOrders`
(StoreOrders -- a buyer's orders, one order, the staff's recorded refund, and the payment pipeline's hooks that write
the order, its ledger rows and its refund arithmetic), `storeSettings` (StoreSettingsCommands -- the open switch and
why a store cannot open, the general form, pickup locations and their tax rates, the two store policies),
`storeProducts` (StoreProductCommands -- the product editor on a heap draft, `StoreProductDrafts`, with the variant
grid, `StoreVariantGrid`), `storePictures` (StorePictureCommands -- a product's square pictures) and
`storePhotoUpload` (StorePictureUploadBean -- their upload through the shared crop dialog), `storeOrderAdmin`
(StoreOrderAdminCommands -- the staff's order list, search, pickup list and the ready / picked-up steps),
`storeReports` (StoreReportCommands -- the period reports, the CSV files and the QuickBooks journal over the pure
`store/StoreReports`), `deploy`, `json`, `tripUtil`.

Rules for these beans: `CLAUDE.md` ("Rules that apply everywhere") and `.claude/rules/page-state.md`.

Not a bean, but where a reader looks for it: `RichTextHtml` is also the allowlist for both kinds of trip-event note,
each cleaned on save and on every read. A traveler's private note is `cleanNote` (its `NOTE` mode); a page that reads
it from the event shows it through `#{trip.noteHtml(event, personId)}`. An event's shared notes are `cleanEventNote`
(its `EVENT_NOTE` mode: the private note's list plus web images, Quill's https video embed and its code block,
medjugorje#156); a page that reads them from the event shows them through `#{trip.eventNotesHtml(event)}`, and the
REST DTOs clean them in `TripMapper`.

### People lists and people search

Every page that lists or searches people follows one rule (owner decision 2026-11-12):

- **Matching** is `dynamo/PersonMatch`: each query word must match; names and cell digits match anywhere inside,
  email only from its start. The cached directory search (`PersonDAO.searchPeople`, behind `people.searchPeople`,
  `people.adminSearchPeople` and every people picker), the in-memory lists and the check-in lookup use the same
  class. Its index: `docs/caching.md` "The people search index".
- **Two-character minimum** (owner decision 2026-11-24): a query whose longest word is under two characters is
  refused by every people search (`PersonMatch.tooShort`), answered as `PeopleResult.TOO_SHORT` /
  `Lookup.tooShort()` with the hint `account.peopleSearch.tooShort` (formatted with `people.minQueryLength`). The
  Find-button searches (Manage People, Settings, Mail Merge, `WEB-INF/selectPeople.xhtml`) answer a plain list, so
  their pages show the same hint from `people.queryTooShort(query)`; people pickers set
  `minQueryLength="#{people.minQueryLength}"`.
- **Reach**: cell and email are searched only where the viewer may see them (`PersonMatch.Reach`), or a row that
  stays as digits are typed would reveal a hidden number one digit at a time. Site admins, and org admins over their
  own members, search every field (they see private ones masked); trip Contacts and check-in use the viewer's own
  `PrivacyView.searchReach`; every other directory search (pickers, the mention typeahead) only what the subject
  shares with every signed-in user (`SHARED_FIELDS`).
- **Showing** a private value goes through `WEB-INF/privacyMask.xhtml` with the viewer's `people.privacyView`
  verdict: HIDE never reaches the page, MASK is in the page and a click reveals it in the browser. Manage People's
  picker labels use `people.adminPickerLabel`. Rules: `docs/privacy-settings.md`.
- **Listing** is `people.listOrSearch` (a `PeopleResult`): a blank query shows everyone when they fit
  `PersonCommands.PEOPLE_LIST_LIMIT` (60), otherwise asks for a search; matches are capped at the same limit and
  flagged `truncated`. Org People (`org.searchMembers`), trip Contacts (`people.contactsSearch`) and the admin People
  page (`people.adminSearch`, which always asks first: the directory never fits) all use it; check-in's
  `checkin.find` gives the same answers. The admin People search scans, in memory, the members of the orgs
  where a non-site-admin holds `peopleAdmin` (`org.peopleAdminScope`), so other tenants' matches cannot crowd theirs
  out of the index window; a site admin searches the index and is told when its window filled.
- **The search row** is ONE include, `WEB-INF/peopleSearchRow.xhtml` (People, Org People, Contacts, check-in): text
  box, Search button, Enter scoped to the row, and the truncation note. The empty message comes from the result's
  `tooShort()` and `needsQuery()`, never from testing the raw query text.
- **Order** is `Person.PEOPLE_SORTER` (last, first, then id), set by the SERVER. People tables carry no `sortBy` or
  `filterBy`: a table whose value is rebuilt per request cannot hold a PrimeFaces in-place sort, and a `sortBy` naming
  a variable set in a row `beforeEncode` never sorted at all. The uncapped roster reports freeze
  `people.sortedIds(...)` in the view.
- **Row commands** carry their person in an `f:param` and are ajax; a table's rows are resolved in `initPage` (before
  decode) as well as before encode. The admin People page's Privileges column is `org.privilegeSummaries`
  (`PrivilegeSummaries`): whole partitions read once per request, site grants for site admins only, and only the
  orgs whose people the viewer may see.

## Conferences, trip pages, priced checkout, tickets and check-in

**Conferences** (`docs/conference.md`, required reading before touching any of these): a conference is a `Trip` with
`kind` `TripKind.CONFERENCE` (null reads as PILGRIMAGE; kind changes copy, never permissions -- except that creating a
conference, or making or unmaking one, takes the org-scoped `addConference`, which org admins are NOT implied and the
org's allow-list must offer at use: docs/conference.md, "Access"); `RegistrationOption` is TYPED (`QuestionType`
TEXT/CHOICE/MULTI_CHOICE/YES_NO, `required`, `OptionChoice`s with optional price, capacity, attestation, days) -- a
conference's admission types are a priced pick-one question, NOT a separate model; answers store choice IDS and every
page shows them through `reg.answerText`; `Registration` carries `paymentId`, `ticketCode` (`security/TicketCodes`;
every CONFIRMED row has one, enforced in `saveRegistration`), `registrationType`, `priceBreakdown` (`PriceBreakdown`,
stored once, never recomputed), `attestations` and the check-in stamps; `TripEvent` agenda details
(`PRESENTER`/`LOCATION`/`TRACK`/ `AGENDA_HIDDEN`; `hasDetails()` counts transport keys only); the trip role
`checkinStaff`. EVERY trip's PUBLIC PAGE (both kinds since 2026-11) is content sections under
`page:trip:{tripUuid}:home` (`OrgPageBootstrap.tripPageKey`), the body `WEB-INF/tripPageBody.xhtml` hosted by
`trip/tripDetails.xhtml` (the site) and `trip/tripPage.xhtml` (the chrome-free EMBED the apps fetch through
`TripDto.detailsUrl`, styles inlined by `TripPageCommands.embedCss`), edited by the trip's `tripMgr` and its org's
content admins, seeded once on save (`TripPageCommands.ensurePage`; starters by kind, `OrgPageBootstrap.tripRows`). A
trip saved before every trip had a page still renders its old `description` read-only (a LEGACY page,
`TripPageCommands.isLegacyPage`) until "Edit page" converts it (`convertLegacyPage`: the description verbatim as one
text-only section); nothing edits `Trip.description` any more. The bean's views (`#{tripPage}`: `tripFor`,
`publicAgenda`, `registrationInfo`) are cached-read-only render code. Its look is the trip's own `Trip.page`
(`TripPageOptions`: layout, background, title, section links, a stylesheet from the org's media library; null = the
org's Appearance setting; `TripPageCommands.lookFor` renders it, `pageProblems` guards it on both save paths) laid over
the org's Appearance page (`docs/conference.md`, "Look and feel"); its placeholder sections are seeded with a passed
"Show until" (`ContentInstance.eventDate`) so visitors never see them, and their first save publishes them
(`OrgPageBootstrap.isSeededPlaceholder`, cleared in `ContentCommands.saveContent`; a child's save publishes its
container). `photo-albums` fits a conference page and shows that event's own album. **Priced checkout**
(`docs/checkout.md`, required reading before touching pricing or a checkout payment): the pure engine in `checkout/`
(`CheckoutPricing`, `CheckoutValidator`, `CheckoutCapacity`), the policy `Trip.checkout` (`CheckoutConfig`: the payment
switch, an optional per-person `depositCents` + `balanceDueOn`, auto-confirm (null = OFF), window, `AgeBand`s (admission
price only), `DiscountCode`s; prices stay on the typed questions), bean `checkout` (`CheckoutCommands`), PAY-FIRST: the
party rides the `Payment` as a `PendingParty` and `PaymentCommands.recordNow` writes it via `finalizeParty`;
`ProcessorType.OFFLINE` for checks, cash, comps and $0 parties; `pay/Bills` is the one deterministic Bill writer
(lodging and checkout). `Payment.hasCheckout()` must never become a bean getter (`docs/checkout.md`, "Idempotency").
Tickets and check-in (`docs/checkin.md`, required reading before touching them): ONE bean, `CheckinCommands`
(`#{checkin}`), behind the anonymous TRANSIENT ticket page (`trip/ticket.jsf`, inline SVG QR from `util/TicketQr`, never
`p:barcode`), the staff check-in page, the batch badges, the export rows and the four check-in endpoints on
`RegistrationsResource`; a registration's type and days come from the trip's type question
(`RegistrationOption.typeQuestion`), a person's money is `tripBalance` (rows bound to THAT trip only, never
`getBalance`), and listings never carry a ticket.
