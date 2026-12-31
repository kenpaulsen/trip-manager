# Payments (multi-tenant) -- read before touching any payment, organization, or processor code

Landed 2026-08-17. The mir2026 PayPal prototype (env-var singleton, xhtml-driven callbacks) is GONE; this
replaces it end to end. Design decisions here are user-locked -- do not relitigate without the owner.

## Organizations: the tenancy boundary

`Organization` is the platform's tenancy root: **every Person belongs to ≥1 org** (multi-org supported),
every Trip belongs to one (`Trip.orgId`; the legacy `provider` display string is SYNCED from the org's FULL
name on every save -- `TripCommands.syncProviderFromOrg` -- for the public renderers; `isCfpw()` and the
landing filter key on the org's short name, falling back to `provider` only for org-less legacy rows), and
Transactions carry `orgId` (stamped from the trip on new writes; `org-migrate.sh` backfills legacy rows; since
2026-11-19 a new row cannot be recorded without a trip that has an organization: "The ledger's write
invariants" below).
Every writer that knows the trip must use `saveTransaction(tx, tripId)`: the one-arg form stamps nothing,
and `trip/transaction.xhtml`'s Save used it until 2026-09-02, so a row recorded on `acme.unitetrip.com`
was org-less -- listed on the shared site, invisible on Acme's (a row already carrying an org keeps it, so
re-saving cannot re-tenant one). Re-running `org-migrate.sh` backfills such rows through their
TRANSACTION→TRIP binding.
Design every new data holder along this boundary.

- Membership: `org_members` table (PK orgId, SK personId) is the source of truth; `Person.orgIds` is the
  derived reverse edge (surgically synced by `OrgCommands`, the ONLY writer of org structure). Admins live
  on `Organization.adminIds` (small list; admins are members). Removal enforces admin-first and the
  ≥1-org rule.
- Org ids are canonical UUIDs on purpose (privilege scope suffixes must round-trip).
- Site admins CREATE orgs (`admin/organizations.jsf`). Org admins manage their own
  org from the **org hub** `admin/orgSettings.jsf?orgId=…` (a dashboard of cards; Profile, Trips, People
  and Payment Processors live on their own `admin/org*.jsf` pages behind the same self-gating pattern --
  roster-gated in the page, NOT defaultAuth). See `docs/org-admin.md` for the full org-admin area,
  org-scoped privileges, and the per-org allow-list.
- **Who manages an org's processors** is ONE rule, `ProcessorSetupCommands.mayManage(orgId)` (pages:
  `#{procSetup.mayManage(orgId)}`): a holder of `paymentsAdmin@that-org`, or a site admin. It gates the Payment
  Processors page and its hub card, and every read and write
  behind them asks it again: the config list, the stored-secret hints, a Save with its pasted keys, Test and
  Check endpoint, Go live and the way back, the wallet domain, and the org's default processor. The grant counts
  for its own org only, and a null or blank org is manageable by nobody. REMOVING a config is not part of it
  (`OrgCommands.deleteProcessorConfig`, site admins only; no page offers it). An org admin is NOT a
  payments admin by being an admin, here or for a trip's Payment Settings, sandbox and the payment lookup
  (`isPaymentsAdmin`); an admin grants the privilege, to themselves too, where the org's allow-list has it.
- Org pickers are `p:autoComplete` (contains, case-insensitive) -- never a plain dropdown; 100+ orgs is a
  design constraint.

### Money is site-scoped on read (2026-09-01)

What a site LISTS is what it shows of the ledger -- the same rule as trips (`org-admin.md`, "What a site can
reach": `ListingScope.reaches(orgId)`). A production validation of the org sites found a payment started
on acme.unitetrip.com showing up on visitqueenofpeace.com; now:

- `TransactionsCommands.getTransactions(userId)` -- the ONE read behind the Balance page
  (`trip/transactions.jsf`, sorted/family variants), the trip transaction views, the registration/party
  amounts, `GET /api/transactions/...` -- returns only the rows whose `orgId` the site
  reaches: an org host lists that org's rows; a shared host lists the rows of the orgs it lists plus
  org-less legacy rows (a row with no `orgId`). `getTransaction(userId, txId)` answers null for a row the
  site does not list, exactly like a row that does not exist.
- The admin person page (`admin/person.jsf`) narrows those rows further, for its transaction count and
  balance per organization: `LedgerCommands.orgBalances` lists staff only the organizations they hold
  `viewFinances` in, and hides org-less rows from everyone but a site admin (`org-admin.md`, "A person's
  trips and ledger rows on the admin people pages: ONE reach"; 2026-11-14).
- **Totals and balances shown on a site are computed from the listed rows only** (`getBalance`,
  `getFamilyBalance`): a person's Acme balance lives on Acme's site and never shows on vqop. There is no
  all-sites total on any page; the whole ledger is what the unbound/system context reads (mail, exports run
  under `RequestContext.system()` reach everything). Site scope is the OUTER bound, not the figure a page shows:
  within what a site lists, a balance is per organization (next section), so on a shared host "their vqop
  balance" is one balance for each organization vqop lists, never their sum.
- `PaymentCommands.getOpenPayments()` (the `admin/payments.jsf` reconciliation list) is filtered the same way
  on `Payment.orgId`.
- The ledger itself is untouched: payment creation/capture/recording, `PaymentRecorder`, the group-transaction
  helpers (`getGroupTransactionForUser`, `saveGroupTransaction`) and the delete guards read the store
  directly. Scoping is a READ concern. `POST/PUT /api/transactions/people/{id}?trip=` now stamps the org
  from the trip like the page does (`saveTransaction(tx, tripId)`), so an API-created row is tenanted.
- **A trip finance role reaches that trip's books only** (2026-11-12, `action/TripFinanceGate`, the ledger
  half). The site scoping above decides which rows a HOST lists; it does not decide whose rows a
  `tripFinView` / `tripFinAdmin` holder may touch, and over REST the role alone used to be the whole check, so
  a finance admin of any trip could read, rewrite and delete every person's rows on every other trip. The
  transactions API now binds the row to the trip the privilege is on: staff read, update and delete only rows
  whose TRANSACTION→TRIP binding names `?trip=` (or the trip's own ledger rows), create a row only for
  someone on that trip (`TripCommands.isOnTrip`: roster, or a registration that is not NOT_REGISTERED), and a
  group save is held to the same two rules. A person (or their family manager) still reads their whole
  ledger; a site admin reaches every row. An update never re-binds a row to another trip. The website applies
  the same rule (2026-11-12): `trip/transaction.xhtml` opens a row for a trip's finance admin only through
  `txCmds.tripStaffMayOpen` (the row is on that trip's books; a new row's person is on the trip) and otherwise
  drops the role from its auth check, and `trip/transactions.xhtml` hands someone who is there ONLY by a finance
  role `ledger.tripStatement(personId, tripId)` (that trip's rows, the ones `txCmds.getTransactionsOnBooks` lists)
  instead of the whole ledger with the other trips' rows hidden by a style class.
  **One deliberate exception (owner decision 2026-11-20): Trip Contacts.** Its "With {organization}" amount is
  shown to every viewer who passes the money rule on that trip, a holder of `tripFinView` on that trip alone
  included, and to the traveler. The reviewers flagged that such a viewer can subtract the two amounts and learn
  the traveler's net on the organization's other trips; the owner was shown that and kept it ("everyone who sees
  finances"). It is not a contradiction of this rule to fix: see "Trip Contacts" below.

### Balances are per organization (2026-11-19, `action/LedgerCommands`, `#{ledger}`)

The section above says what a HOST lists. It does not say whose money a figure is, and on a shared host "the
rows this site lists" is several organizations' rows added together: a traveler could not tell whom they owed, an
organizer saw money that was not their organization's, and a pay link could point at the wrong one. **A balance
or a statement shown to anyone now names exactly ONE organization**, and `LedgerCommands` is the one place that
computes them. `getTransactions`, `getBalance`, `getFamilyBalance` and `getUserAmount` keep their meaning: they
are the org-blind total of a site's reach, which is what the invariant tests and the migration's before/after
proof compare the per-organization figures against. New pages read `#{ledger}`; do not add a page total built on
`getBalance`.

- **Two gates on every row.** The SITE gate is unchanged (`ListingScope.reaches` on the row's `orgId`). The
  VIEWER gate is new: the person themself, someone who may act for them (`Person.managedUsers`, the family
  switcher's reach) and a site admin see every organization the site lists; anyone else is staff and sees only
  the organizations they administer or hold `peopleAdmin` in (`PeopleReach`) or hold `viewFinances` in
  (`viewFinances@org`). So an admin of organization A looking at a person who also travels with B sees A's
  balance, no statement for B, not even B's name, and no notice that the person owes somebody else.
- **The reads** (results are records for `requestScope` only; they are deliberately not `Serializable`):
  `overview(subjects, org)` is the whole Balance page from ONE partition read per subject: `orgs` (every
  reachable organization's balance), `orgId` (the `?org=` asked for when reachable, else the default),
  `statement` and `others` (the other organizations with a NONZERO balance, the page's notice). The same parts
  singly: `orgBalances`, `orgBalance(subjects, orgId)` (the payment page's "balance with {the org of this
  trip}"), `defaultOrg`, `otherOrgBalances`, `statement`. `subjects` is a collection of person ids: one person,
  or a family's members (then the statement carries a per-person breakdown and each row says whose it is).
  A row and a breakdown entry carry the preferred (first) name beside the full one (`Row.personPreferredName`,
  `PersonBalance.preferredName`), so a page never looks a person up per row.
- **A family manager's page** asks `familyOverview(subjects, members, org)` instead: the same `Overview` for
  `subjects` (one member, or all), whose `family()` (`FamilyBalances`: `orgId`, `state`, `balanceCents`,
  `magnitude()`, `people`, `hasBreakdown()`) holds EVERY member's own balance with the chosen organization
  whichever member is selected: the pills. One partition read per member, no binding reads for the pills; with
  no organization for the selected member, the pills use the family's default one. From `overview`, `family()`
  is simply the statement's own breakdown. Never make a second `overview` call for the pills.
- **One trip's books** (`tripStatement(personId, tripId)`): the same `Statement` shape with ONE trip group, for
  a viewer the per-organization reads answer nothing: someone on the Balance page only by `tripFinView@trip` /
  `tripFinAdmin@trip`. The rows are that person's rows on the trip's books (`TripFinanceGate.onBooks`: bound to
  the trip, or the trip's own ledger) among those the site lists, not cut by organization reach; authorized by
  `TripFinanceGate.canReadLedgers` or wider (the money pages' rule for the trip, the person themself, whoever
  acts for them). A trip with no rows still answers its group; anyone else, an unknown trip and one this site
  does not serve get `Statement.none()` (no group). The page used to fold these totals in page script.
- **`TripGroup.payableInApp`**: whether the trip takes a payment in the app
  (`OrgCommands.effectivePaymentConfig(trip).payable`), resolved only for a group with an amount due or with no
  rows yet (next) and false for every other, so the "Make a payment" button needs no bean call per trip. The
  button itself asks `payOffered()`.
- **Empty trip cards: pay before anything is billed** (owner decision 2026-12-09). `overview` and
  `familyOverview` add an EMPTY group (no rows, zeroes) for each trip of the statement's organization a subject
  is on (`tripsOn`: the roster, or an upcoming trip they filed a registration for, the viewer's reach applied)
  that has not ended (its end date, else its start date, is today or later; an undated trip counts as ended),
  and for the `?trip=` the page was opened from (`pinnedTripId`) even when it has ended. A trip with rows keeps
  its card whether or not it has ended, as before. The card says "No charges or payments for this trip yet."
  and, where `payableInApp`, offers "Make a payment" so a deposit can be paid early (the payment page takes any
  amount). Figures, row counts and state do not change; `statement(subjects, org)` (the payment page, the
  migration's verifier) is untouched. The Itinerary page offers the same early payment (`/trip/pay.jsf?trip=`)
  to the traveler and their family manager on a trip paid in the app.
- **A trip's shortfall covered by a credit elsewhere with the same organization** (owner decision 2026-11-20;
  the Balance page). A traveler who overpaid trip A by $200 and is $200 short on trip B owes the organization
  nothing, and the page used to say "all paid up" above a red "$200.00 due" card with a pay button. The
  ORGANIZATION balance of the statement being shown decides, in `LedgerStatements`, never on the page:
  - `TripGroup.coveredByCredit()`: the group has an amount due and the statement's organization balance is not
    owed (zero or a credit). The card shows the amount in the neutral text color with no "due", the muted line
    "Covered by a credit on another trip with {Org}", no pay button, and is not the card opened for being due
    (`Statement.openKey`). The rows on no trip are covered the same way.
  - `TripGroup.payOffered()`: `payableInApp` and not covered, so "Make a payment" shows only while the
    organization is actually owed AND the trip has an amount due AND takes a payment in the app (plus the page's
    who-may-pay conditions). `TripGroup.magnitude()` is the card's unsigned amount.
  - A PARTIAL credit (the organization is owed, but less than the due trips add up to) changes no trip card:
    each stays due with its button, the organization card's amount is the true total, and
    `Statement.hasOffsettingCredit()` (owed, one group in credit, another due) puts the muted line "Includes a
    credit from another trip" under that amount.
  - The statement's subjects as a whole decide: a family's statement is judged by the family's balance, one
    member's own by that member's. The one-trip statement of `tripStatement` has no organization balance to
    judge by, so it is never covered and reads as before.
  - No figure changes. A covered trip's charges, payments, balance and row running totals are its own, on
    screen and on the printed statement, whose table and totals stay factual; the covered line prints as text
    under the trip's heading. The REST API is untouched (`OrgBalanceDto` carries no trip groups).
- **The statement** groups the organization's rows by trip, newest trip first, each with its rows in date order
  and its charges, payments and balance; rows on no trip come last, in one group titled "Not yet assigned to a
  trip". Charges and payments are split by SIGN, not by `txType` (rows entered by hand before the type existed
  are all `Payment`), so charges minus payments is always the balance. The header is the organization (the
  payee), the balance and a state: `OWES`, `CREDIT`, `PAID_UP`, `NO_ACTIVITY`.
- **The default organization** (what the page opens on with no `?org=`), among REACHABLE organizations only:
  the organization of the next upcoming trip the person is on (roster, or a registration that is not Not
  Registered), else of their most recent past trip, else of their most recent row, else none ("no account
  activity yet"). The registration half reads the registrations of the site's upcoming trips, near-cached.
- **Arithmetic is unchanged.** Every figure is a fold of `getUserAmount` (the exact Float share, no per-row
  cent rounding) in partition order; totals are rounded ONCE, where they are shown (`balanceCents`, which is
  also what every "is it zero" test uses). Three people on a $100 Shared row each show $33.33; nothing is nudged
  to make the cents add to $100.00. A person's per-organization balances add up to `getBalance` for the same
  reach, and every row is in exactly one statement (`LedgerCommandsTest` pins both, on every kind of site).
  The bucketing, the fold and the statement layout are `action/LedgerStatements`: no store and no request, only
  a `Source` (rows, bindings, names, who is looking). `LedgerCommands` is that over the caches and the request's
  reach; the ledger migration's verifier runs the SAME class over a raw dump at system reach
  (`migrate/LedgerStatementSource`), so its before/after proof is about this code and not a copy. Change the
  arithmetic there, nowhere else.
- **A row with no organization** should not exist any more (below), but must never vanish from its owner's view:
  on a host that lists org-less content it is reported under the pseudo-organization `unassigned` ("No
  organization") to the person, their family manager and a site admin, never to staff, and logged at error.
- **Trip Contacts** (`tripAndOrgBalances(tripId)`): per traveler, the balance on THIS trip's books and the
  balance with the trip's organization (`differ()` says whether the second adds anything). ONE
  `TRIP->TRANSACTION` read for the whole trip plus one partition read per person, never a binding read per row.
  A traveler's own row (and a managed family member's) is always visible; everyone else's needs the trip's money
  rule: site admin, `tripFinView@trip` or `viewFinances@{the trip's org}`, never a trip manager as such.
  The organization amount goes to ALL of them, the traveler included: that is the owner's deliberate exception
  (decided 2026-11-20) to "a trip finance role reaches that trip's books only" above, so a `tripFinView`-only
  viewer does read a figure that spans the organization's other trips here, and nowhere else. Pinned by
  `LedgerCommandsTest.aTripOnlyFinanceViewerGetsTheOrganizationFigureOnTripContactsByOwnerDecision` and
  `TripBooksPwIT.aTripOnlyFinanceViewerSeesTheOrganizationAmountByOwnerDecision`; change it only on the owner's
  say.
- **The trip payments report** reads `tripBooks(tripId)`: the travelers' rows BOUND to the trip (as
  `tripTransactions.jsf` lists them, so someone who left the roster is still there), behind the same money rule.
  It used to read `getTripTransactions`, which is every roster member's WHOLE ledger: every other trip's rows,
  and every other organization's the host listed. `getTripTransactions` remains for `GET
  /api/transactions/trips/{id}`, which filters it to the trip's books row by row.

### The ledger's write invariants (2026-11-19)

"A balance names one organization" holds only while every row has an organization that is its trip's. Production
was clean on the stamp when this landed (no row without an `orgId`, none disagreeing with its trip); what was
missing was a trip on some old rows (`docs/migrations/ledger-trip-binding.md`) and a rule that keeps both true:

- **A NEW row needs a real trip that has an organization, and takes that organization.**
  `TransactionsCommands.tripProblem(storedOrNull, tripId)` is the one rule; `saveFromPage` (the transaction
  page), `saveGroup` (the group editor and the REST group save: it judges the whole group through `groupTrip`,
  reading the trip ONCE, and answers which rule a refused save broke) and `TransactionsResource` (create and
  group create, 400) all ask it. Null, blank and the trip menus' `"none"` are "no trip" and are refused with
  a growl that says to choose one. NOT enforced in the DAO or in `saveTransaction(tx, tripId)`: the payment
  recorder, the bill writers and the imports go through those with a trip already in hand.
- **A stored row never silently loses its trip.** Saving one with no trip chosen keeps the binding it has (the
  blank menu row used to reach `setBindings`, which replaces, so the row left its trip's books). The save binds
  the row itself now, and `BindingCommands.setBindings` treats a `TRANSACTION->TRIP` list holding only `"none"`
  as a no-op, so the page's own binding call cannot undo it. A row leaves its trip only by being deleted. For a
  group, a member being ADDED with no trip chosen joins the trip the group is on.
- **A stored row on NO trip is not edited until its trip is named.** "Keeps the trip it is on" has nothing to
  keep for a row from before the rule, so `saveFromPage`, `saveGroupTransaction` and `PUT
  /api/transactions/people/{id}/{txId}` refuse such a save with no trip chosen (`NEEDS_TRIP`; the pages refuse
  it too, but the rule is Java's) and nothing is written; naming a real trip of the row's organization saves
  and binds it. The re-saves that are NOT edits never ask: `deleteForPerson` / `deleteTransaction` /
  `deleteGroup` / `deleteGroupById`, the group editor's empty selection, and `removeFromGroup` (delete one
  member's row, restamp the others' membership) all work on a trip-less row or group, which the rows still
  awaiting `docs/migrations/ledger-trip-binding.md` depend on. Shrinking a trip-less group through the group
  editor's Save (fewer members, no trip) IS an edit and is refused: remove the member from the transaction page,
  or name the trip.
- **No row moves to another organization's trip** (`OTHER_ORG_TRIP`): a site admin may re-home a row to another
  trip of the same organization; across organizations it is delete and re-record.
- **A store order's rows are the ONE sanctioned kind of row with no trip** (2026-12, `docs/store.md`). They are
  told apart by `Transaction.storeOrderId` (`LedgerStatements.isStoreRow`: non-blank), carry the selling
  organization, and are written only by their owners, `pay/PaymentRecorder` and `pay/Bills`, through
  `saveTransaction(tx, null)`, which asks no rule. `tripProblem` is NOT loosened for them:
  `storeRowProblem(stored)` is asked FIRST at every door a person reaches a row through (`saveFromPage`,
  `saveGroup`, every delete, REST `PUT` and `DELETE` with 409) and refuses any hand edit or delete, so a store row
  never reaches the "choose a trip" rule and never takes a trip. No hand-made row can become one either:
  `saveFromPage` clears a `storeOrderId` it is handed, and the API stores none a client sends. A balance still
  names one organization, since the row carries its own. The ledger-binding migration and the conference import
  planner skip store rows.
- **Every trip has an organization.** `TripCommands.saveTrip` refuses a blank one, `PUT /api/trips/{id}` answers
  400, and the local seeds follow (the landing-page seeds are CFPW's; the External Demo belongs to
  `FakeData.EXTERNAL_ORG_ID`). A legacy org-less row in production is listed nowhere until it gets an
  organization (`orgless-trips-report.sh` in the deployment repo lists them).
- **A trip that changes organization takes its rows along.** When a save changes `Trip.orgId` and the trip has
  rows on its books (its `TRIP->TRANSACTION` bindings), only a SITE admin may do it (an administrator of both
  organizations may still move a trip with no rows); `saveTrip` re-stamps every bound row with the new
  organization right after the trip row is written and audits the move in BOTH organizations' trails
  (`AuditCommands.tripLedgerMoved`). There is no transaction across the two tables: a row that fails is logged,
  the save answers false and says so, and a site administrator saving the trip again retries the rows still on
  the old organization. **An unfinished move is recorded on the trip row** (`Trip.ledgerMoveFrom`, the
  organization the rows are moving from): `saveTrip` writes it WITH the moving trip row, before the re-stamp, and
  clears it (a second trip write, which only a move pays for) once every row carries the trip's organization. So
  a move that failed part way, or a task that died mid-move, leaves the marker, and `TripCommands.ledgerMoveOf`
  knows from the stored trip alone: by then it already carries the new organization, and comparing the two trips
  would call it "no move".
- **A save that does not change the organization reads no ledger row and is never refused on the ledger's
  account** (2026-11-20). `saveTrip` is also how travelers join and leave the roster (a paid checkout on the
  webhook thread, an organizer's approval, the apps' event edits), and several of those callers drop its result.
  The first version of the move check walked every row of the trip's books on EVERY save and refused anyone but
  a site administrator while one row named another organization, so one stray row silently kept confirmed
  travelers off `Trip.people`. Now the rows are read only when the save changes `orgId` (stored against saved)
  or the stored trip carries the marker AND a site administrator is saving (which finishes the move); anyone
  else's save of a marked trip goes through untouched and carries the marker along, whatever copy they sent.
- **A payment's rows take the trip's organization as it is when they are RECORDED**
  (`PaymentRecorder.rowOrgOf`), not `Payment.orgId`, which is the trip's organization when the payment was
  started: a bank debit begun before a move and captured after it used to put a row of the old organization on
  the moved trip's books with no failure anywhere. `Payment.orgId` remains the answer only when the trip no
  longer answers.
- `ConferenceImportPlanner` reports a LIVE ledger row with no trip binding as a blocker (the mapping's
  `transactionTrips` names its trip); a deleted one is history and comes along with a note.

## Processor configs and secrets

`PaymentProcessorConfig` rows live in `payment_processors` (PK **orgId**, SK id -- the partition IS the
tenancy check; a foreign config id simply misses). Types: PAYPAL, STRIPE (stageable, unbuilt), ZEFFY
(unbuilt, so not configurable: the processor page does not offer it), FAKE (local mode). Each carries public
ids (`publicConfig.clientId` + a sandbox set), mode (SANDBOX/LIVE), and fee-estimate overrides
(`feeBps`/`feeFixedCents`, the card estimate; 0 = the `ProcessorType` default; the processor page's optional "Fees"
fold), and since 2026-12-12 `methods`: per payment method of `pay/PricedMethod`'s list, allowed or not and its own
price's overrides (`MethodSetting`, each part null = the list's default; the page's "Payment methods" fold).

**The two key sets (2026-12, owner-approved; `pay/KeySet` is the ONE place the rule lives).** The TEST set is
`sandboxPublicConfig.clientId` + the secrets `clientSecretSandbox`/`webhookSecretSandbox`: a payments admin's
sandbox payments always use it, and travelers' payments use it while the mode is SANDBOX. The LIVE set is
`publicConfig.clientId` + `clientSecret`/`webhookSecret`: travelers' payments once the mode is LIVE, nothing else.
Each set always talks to its own endpoints and holds its own mode's keys (a Stripe key of the other mode counts as
missing), so the mode no longer changes what a set means; it only says which set a NEW traveler's payment takes.
The stored names are older than this meaning and were kept, so nothing was renamed. Until 2026-12 a SANDBOX-mode
config's PRIMARY set took test keys, which made the admin paste test keys twice and left no way to stage live keys;
`migrate/ProcessorKeySetsMigration` moved the existing configs (`docs/migrations/processor-key-sets.md`).
- **A payment records its set** when it starts (`Payment.testKeys`, stamped in `PaymentCommands.startPrepared`), and
  capture, cancel, reprice, the refund read and the webhook check all follow it (`KeySet.of(payment, config)`), so a
  bank debit still settling when the organization goes live (or back) keeps its keys. A payment from before the
  stamp is read by the old rule on the config's CURRENT mode, which is why Go live and the way back are refused
  while such a payment is CREATED or CAPTURED (`ProcessorSetupCommands.openUnstampedPayments`).
- **The mode moves only through Go live and back** (`procSetup.goLive` / `useTestKeys`, audited). The page's Save
  never sends it, and `OrgCommands.saveProcessorConfig` applies a mode only when it CREATES a config (the page
  creates in Sandbox). Go live needs the live steps done, then runs Test on the live keys and, for Stripe, the live
  webhook endpoint check AT THE CLICK, switching only when both pass: no "tested" flag is stored, so none can go
  stale after a key rotation. The way back needs only a complete test set and runs no test.
- **The endpoint check** (`StripeProcessor.webhookEndpointProblem`, the page's Check endpoint and part of Go live):
  one `GET /v1/webhook_endpoints` with the set's secret key; it passes when an ENABLED endpoint's URL ends in
  `/api/webhooks/stripe/{configId}` and it sends every event in `StripeProcessor.WEBHOOK_EVENTS` (or `*`). It cannot
  prove the pasted signing secret matches (Stripe never shows a secret again): the first event does, and a wrong
  one shows in Stripe's dashboard as failed deliveries.
- **A saved config keeps its type, and a set keeps its Stripe account once payments went through it** (2026-12; open
  or recorded, whose refunds come back through it): a new account needs a new processor. `action/ProcessorKeyGuard`.
- **Local stand-in**: in local mode only, a secret whose random part starts with `fake` (`sk_live_fake1`, a PayPal
  `fake...`) is answered by `ProcessorPing` without the network, after the offline checks, so the webtests can walk
  Test, Check endpoint and Go live; its account is `acct_fake` (`acct_fakeB` for `fakeB...`), and a Stripe
  config on such keys pays through the inline fake. Real keys, a developer's own Stripe test keys included, go out.

**Secrets never touch DynamoDB.** ONE Secrets Manager secret (`trip/payment-processors`, env
`TRIP_PAYMENT_SECRET`, both task definitions) holds a JSON object keyed by config id --
`security/ProcessorSecrets` (Pepper-style resolution; in-memory in local mode; the task role has Get+Put
because the org's payments admins paste credentials through the UI, write-only fields; the page
shows a stored one as a Saved tag
with its kind and last four, `security/SecretHints`, read from this store at render and never the secret: no hint is
kept beside the config, so none can drift from the secret or reach DynamoDB). A write replaces the
WHOLE secret, so `put` merges into a fresh read of the store and is REFUSED when that read fails or the body is not
the expected JSON (2026-11: merging into a cache that never loaded erased every other organization's credentials); the
cache is one immutable map swapped whole. Reads are cached 60 s: a stale map is served while one background read
replaces it (under `put`'s lock, so it never undoes a write). Read inline instead: a store never read successfully,
and values older than 5 min (`MAX_STALE_MILLIS`): payment starts are rare, so after a quiet spell the first one would
otherwise run on the credentials read before it, the old ones after a rotation by hand.

## Configuration ladder

`TripPaymentConfig` (all fields nullable = inherit) lives on the Trip (`paymentConfig`, edited in the trip
editor's **Payment Settings** dialog against the TripEditDrafts draft) AND on the Organization
(`paymentDefaults`, org settings page). `OrgCommands.effectivePaymentConfig(trip)` resolves
**trip → org → site settings** (`payment.*` in `KnownSettings`). This trip → org → site shape is the
precedent the general per-org settings ladder follows (`org-admin.md`, "Per-org settings":
`Organization.settingsOverrides` + `ConfigCommands`' org-aware reads); the payment fields keep their own
typed config object rather than moving into that map. Fields: processorConfigId, feesPaidBy,
donation toggle+label, confirmation template id (MAIL kind; installed starter `payment-confirmation`),
mailFrom/replyTo/bcc (**no cc -- the SES wrapper has none**), extraTokens. The dialog's **Send Test Email**
renders the effective template with sample values to a PROMPTED address (prefilled with the signed-in
admin's own; never assumed), and its **Preview** button shows the same render in-page
(`OrgCommands.previewPaymentMailSubject/Body`).

**The organization's default processor** (`paymentDefaults.processorConfigId`, 2026-12) is set on the processors
page (`procSetup.setDefault`: the organization's Payments Admins, an ENABLED config of that organization read at the
click,
audited by `OrgEditAudit`). Trips with no processor of their own pay through it, and so does the Store with none of
its own. A default turned off later takes no payments, exactly as a trip's own processor turned off
(`PaymentCommands.resolveConfig`, `StoreAccess.processorConfig`): the ladder never falls through to another config, so
payments stop rather than reach an account nobody picked. The page says so on a default that is off, and the trip
dialog's Inherit choice names the default.

`mailFrom` is **not a text box** (2026-08-25): the dialog's From row is an Inherit/Custom menu plus the
shared `/WEB-INF/mailFromComposer.xhtml` -- mailbox typed, domain picked from the owning org's allowed
SES-verified domains. `OrgCommands.applyPaymentFrom` composes and validates it on Done / Send Test /
Preview, refusing (growl, config untouched, dialog stays open via the `payFromOk` callback param) rather
than storing an address SES will bounce. `replyTo` and `bcc` stay free text -- they are not SES-bound.
See the sending-domain section of `org-admin.md` for the allow-list itself. The trips API applies the same rule
to `paymentConfig.mailFrom` (refused unless it is on one of the owning org's allowed domains, 2026-11-13). Only a
CHANGED From is checked, so a client echoing back a From stored under the older, wider rule keeps saving its other
edits; but moving a trip to another organization re-checks the From it carries, sent or stored, the same way the
carried processor override is re-checked. The site's own `payment.mail.from` setting must be on a sending domain
that SES verifies AND that is shared (what the Settings page's From composers offer; the declaration's
`withSiteFrom()` flag, checked by `ConfigCommands` on save): payment mail with no trip or org From goes out for
every organization. At send time `PaymentMailer` checks the effective From once more against the trip's
organization and, when that organization may not send from it (a row stored before the move check, a custom
domain that changed hands), sends from the From the trip INHERITS instead (`OrgCommands.inheritedPaymentFrom`, the
ladder minus the trip's own override: the org default while the org may send from it, else the organization's
sending address (`OrgSendingAddress`, org-admin.md), else the site's `payment.mail.from`, else the Site email;
the dialog's From composer seeds from the same method), and logs the substitution. The org rung of the ladder
itself carries the same From (`OrgCommands.orgPaymentFrom`, used by both `inheritedPaymentConfig` and
`inheritedPaymentFrom`; 2026-12-08): an organization with no payment default, or one it may no longer send from,
contributes its sending address before the site's `payment.mail.from` is overlaid, so receipts, the Inherit label
and the composer's seed name one address. A trip whose own From is not
sendable falls back; it is not refused at send time (owner decision).
That choice is ONE method, `OrgCommands.sendablePaymentFrom(trip, config)` (null stays null: no From, no mail).
The live send and the dialog's **Send Test Email** pass the effective config, so the test mail and the receipts never
disagree. The dialog's "Inherit (...)" From label passes `OrgCommands.inheritedPaymentConfig(trip)` instead: the
ladder WITHOUT the trip's own overlay, so the label names what choosing Inherit would send (the same address as
`inheritedPaymentFrom`, or NOT SET when no From resolves and no mail would go), never the trip's own Custom From that
choosing Inherit clears (2026-11-13). Every other Inherit choice and placeholder in that dialog (processor, fees,
donations, template, Reply-To, Bcc) reads the same inherited config, once per render.

**The payment notify address is per organization, with NO site fallback (owner decision 2026-11-24).**
`payment.notify.email` is the internal copy of every payment mail: the confirmation, the checkout confirmation
and the payment-failed notice each bcc it, joined to the config's own `bcc`. It is NOT a field of
`TripPaymentConfig`; it is a setting (`org-admin.md`, "Per-org settings"; the org settings page's Trips & money
tab, beside the treasurer). The value is one address or several separated by commas (owner decision 2026-11-24,
which reverses the earlier "one address"): `SettingDef.withEmailList` has both save paths judge every piece
(`EmailAddresses.firstUnusableInList`), so `a@x.org, b@y.org` saves and a value with one unusable piece is
refused whole; `MailCommands.splitEmail` trims the pieces and each becomes its own bcc recipient. The treasurer
address (`finance.treasurer.email`) is still `.withEmail()`, one address.
`PaymentCommands.notifyEmail(payment, trip)` resolves it by the owner's rule, which is deliberately NOT the
settings ladder:

- **A payment that has an organization** (`PaymentMailer.orgOf`: the payment's `orgId`, else its trip's) copies
  ONLY that organization's own override. An organization that has not set one gets NO internal copy. It never
  falls back to the site's row: that is a mailbox the organization did not choose, and while it was the fallback
  one tenant's payer names, amounts and bank failure reasons could be copied to another tenant's office.
- **The site's row serves ONLY a legacy payment with no organization**, neither on the payment nor on its trip.
- **An organization id whose row does not answer gets no copy** (blank), for the same reason: never the site's
  mailbox by default.

It is read for the PAYMENT's organization, never for the site the request is on: a payment is finished wherever
the processor calls back, and an admin's Finish may run on any host. So do not read it with
`ConfigCommands.getString(def)` or `getString(def, org)`; both end at the site's row (the trap is pinned, not
fixed, by `OrgSettingsLadderTest`: the setting is still marked org-overridable). On the org settings page
the row therefore means "your organization's copy address; blank = no copy", and on the site Settings page
"used only for payments with no organization"; the one help text (`labels.setting.payment.notify.email.description`)
says both. Pinned by `PaymentCommandsTest.aPaymentMailCopiesTheNotifyAddressOfThePaymentsOwnOrganization` (own
address; none, with the site row set; unknown organization; legacy payment on another organization's host) and,
for the checkout confirmation, `CheckoutCommandsTest`.

**Rollout.** Until this rule an organization could not hold its own address, so at the deploy that ships it no
organization has one: an organization that relied on the site-wide address gets NO copy (silently: nothing is
logged) until its own address is set on its Trips & money tab. The one-time step for that deploy is the pages
repo's `scripts/payment-notify/set-org-notify.sh` (its `docs/ops-scripts.md`), which sets the named organization's
own address. The site value keeps serving only payments with no organization.

## The money rules (user-locked; the golden test is `PaymentRecorderTest`)

Lodging bills (`pay/LodgingBiller`, 2026-09) follow these rules too: NEGATIVE `Bill` rows with deterministic
ids, a POSITIVE `Bill` for a cancellation credit, fees in descriptions -- `docs/lodging.md`.

Entered amounts are the amounts credited, with ONE exception (the owner, 2026-12-13): when the payer covers fees and
the processor's actual fee is HIGHER than the fee of the method the total was priced for, the credit is the total
paid less the actual fee, never more than the entered amounts ("A fee higher than quoted is the payer's", below). All
math in **long cents** (`pay/MoneyMath`);
`Transaction.amount`'s Float is produced once at the boundary.

- **Payer pays fees** ⇒ the trip-portion fee rides ON TOP: `charged = ceil((credits + fixed)/(1 − rate))`,
  fee exact by construction. **Org pays** ⇒ nothing added.
- **A donation's fee share is ALWAYS absorbed by the org** -- shown as an estimate, never added to the
  charge, never deducted from the donation.
- **No separate fee transactions, ever.** Fees live in payment-row descriptions.
- Ledger on success (`pay/PaymentRecorder`, deterministic ids from the paymentId ⇒ idempotent re-record):
  - ≥2 EQUAL credits → ONE SHARED group (`{paymentId}-pay`, amount = credit total; read-time division
    shows each share). Unequal → per-person rows; single → one row.
  - Donation → TWO payer rows: `+D` (txType Payment, "before $X fee") and `−D` (txType **Donation**,
    "Thank you for your donation to {org}!") -- visible, balance-neutral.
  - Every description carries the processor **capture id** (searchable in the processor console); every row
    is trip-bound and org-stamped. "split with" names the payer first, then others alphabetically.
  - A payment for SEVERAL trips applies these rules to each trip's credits on its own trip's books and splits the
    one fee across them to the cent: "Per-trip amounts" below.

## Group transactions: membership IS the divisor (2026-09-17)

A Shared or Batch transaction is not an entity -- it is the set of rows sharing a `groupId`, and each row
carries the whole member list in `groupPeople`. That list is what `getUserAmount` divides a **Shared** amount
by, so it is accounting data, not a convenience:

- **Batch** = identical independent charges. N members, N rows, each for the full amount. 0 members is a
  legitimate (empty) set, so it is simply no transaction.
- **Shared** = one amount split evenly. Each member's share is `amount / groupPeople.size()`. 0 members has
  nothing to divide between, so it is likewise no transaction -- but reaching 0 **undoes** an amount that may
  really have changed hands, which is why the pages warn before they let it happen.

Every removal therefore goes through `TransactionsCommands`, never a bare `delete()` + save:

- `deleteForPerson(tx)` -- the ONE front door for every delete affordance; dispatches on the row's type.
- `removeFromGroup(tx)` -- deletes that member's row **and rewrites `groupPeople` on every surviving row**;
  when they were the last member, deletes the group instead.
- `deleteGroup(tx)` / `deleteGroupById(groupId, knownMembers)` -- the whole transaction. A group save with an
  EMPTY member list does the same thing, which is how the editor's "unselect everyone" works.
- `deleteTransaction(tx)` -- a plain row, and it REFUSES a group row.
- `needsGroupDeleteConfirm(groupId, selection)` -- the rule behind the editor's confirmation, in Java: it
  publishes the `confirmGroupDelete` ajax callback param and the page opens its dialog.

Each of those drops the row's `TRANSACTION->TRIP` and `TRANSACTION->TRIP_EVENT` bindings and writes an audit
record (`AuditCommands.transactionDeleted`, plus one `groupTransactionDeleted` naming the transaction when the
group itself goes). A delete used to be the only ledger mutation with no trail at all.

**The bug this replaced, because the shape of it recurs.** `trip/transaction.xhtml`'s Delete button
soft-deleted one row and stopped. The survivors kept dividing by a person who no longer had a row, so a $150
payment split three ways still reported $50 shares and $50 of it appeared in **no** balance, total or report.
The stale list also made the group editor offer the removed person again, and saving there recreated their row
under a new `txId` -- silently undoing the delete. Rows already corrupted this way are repaired by
`scripts/migrate-group-tx-membership.sh --repair` (`docs/migrations/group-tx-membership.md`); it makes the
surviving rows agree about who is in the group, and the shares follow. It cannot recover money nobody recorded.

Note that `getGroupTransactionForUser` returns only LIVE rows -- `TransactionDAO` filters `deleted` out of
every partition load and evicts a deleted row from the cache. That is why a re-added member comes back under a
new `txId` rather than having their old row revived, and why a group save can never "find" the row it just
deleted.

REST: `DELETE /api/transactions/people/{personId}/{txId}` runs the same dispatch, and needs
`?confirmUndo=true` to remove the last member of a Shared group (409 `CONFLICT` otherwise).
`POST /api/transactions/groups` accepts an empty `people` list as "delete this group" when a `groupId` is
supplied; an empty list with no groupId is still a 400, since that would store nothing under an id the client
could never use.

## Priced checkout rides this pipeline (2026-11)

A registration checkout (`docs/checkout.md`) is an ordinary `Payment` with a `PendingParty` (`Payment.checkout`,
`hasCheckout()`): `CheckoutCommands` builds it through `newPayment`/`startPrepared` (split out of `startPayment`), and
`recordNow` calls `CheckoutCommands.finalizeParty` right after the ledger write and before `CAPTURED -> RECORDED`, in
the same guarded step, so every completion door (return page, Stripe webhook, Finish) registers the party and a
failure leaves the row CAPTURED for Finish. A checkout payment mails `checkout-confirmation` instead of
`payment-confirmation`, and may also be completed by the trip's `registrationAdmin`s. `ProcessorType.OFFLINE` (not
configurable, no processor) is a payment taken by hand or a $0 party: built already CAPTURED, its capture id the
method's label ("CHECK 1042", "COMP", "FREE"), recorded through `PaymentCommands.recordOffline` along the same path.
The label is a DISPLAY form, not the record: the same facts are stored structured in `Payment.offline`
(`Payment.OfflineReceipt`: method, reference, received-on), read through `getOfflineReceipt()`, which parses the
label for rows that predate it. `PaymentCommands.methodOf`, `paymentMethodOf`, `paymentReferenceOf`,
`paymentReceivedOn` and `paidWith` are the one spelling of "how was this paid" for every page and export (the
processor's name in the reader's language; the ledger keeps the English `ProcessorType.getLabel()`), and
`Completion` carries the payment id and receipt back to the REST caller.

## Per-trip amounts on the payment page (2026-12-09; owner decisions)

A payer often owes on several trips of one organization. The page used to show the payer's ORGANIZATION balance
beside one amount box per person and recorded the whole payment on the page's trip, so paying everything from one
trip's page left that trip overpaid and the others still due.

- **One box per payer per trip** (`PaymentCommands.payForm`, read once per payer by `LedgerCommands.payTrips`).
  The page's own trip always comes first, at whatever balance it has, so a deposit can be paid early. After it,
  newest first, comes every other trip of the organization on which that person has an amount due. A trip whose
  shortfall a credit elsewhere covers keeps its box, with the Balance page's "Covered by a credit" note. Rows on no
  trip and store purchases never get a box. **Nothing is ever spread across trips** (owner, 2026-12-09: "The user
  should be explicit about what they are paying for"); a box left blank pays nothing.
- **One charge, one processor, one fee rule.** A due trip that is paid through another processor config, or under
  another `feesPaidBy`, cannot ride the same charge: it gets no box, and the page says "Other trips with {Org} are
  paid on their own payment page" (`PayForm.othersApart`).
- **The start re-checks everything** (`startTripsPayment` / `parseTripAllocations`). Every trip other than the page's
  must be one `payTrips` offers that person NOW, and must be paid together (`paidTogether`). The usual
  `canAccessUserId` rule applies too. Anything else is refused (`tripNotPayableHere`; REST 400): nothing a client
  sends widens what may be paid.
- **`Payment.Allocation.tripId`.** Null means the payment's own trip. That is every allocation stored before this,
  and every checkout allocation. The field is omitted from the JSON when null, so those rows read and write byte for
  byte as before. `Payment.tripId` stays the page's trip: the return URL, the effective config, the mail's
  `tripTitle`, the push, the reconciliation title and the registration-admin gate all read it, and it may itself
  take $0.
- **Recording** (`PaymentRecorder.tripParts`). The money rules above are applied to EACH trip's credits on their own:
  two or more equal credits from distinct people form a Shared group, and one person paying two trips is two plain
  rows. Each trip's rows are bound to that trip and take ITS organization. The payment's own trip keeps the
  one-trip ids (`{paymentId}-pay`, `-pay-{personId}`); any other trip's ids carry it (`{paymentId}-t-{tripId}-pay`,
  `...-pay-{personId}`). They stay deterministic, so the concurrency guarantees in "Idempotency" hold unchanged.
  The donation stays one +D / -D pair on the payment's own trip.
- **The fee.** It is still computed ONCE on the credit total (`feesFor`), so the charged total and the gross check
  do not change. At record time the stored `creditFeeCents` (which already reflects a bank re-price) is split
  across the trips in proportion to their credits by `MoneyMath.apportion`, a largest-remainder method whose parts
  ALWAYS sum to the whole fee, with ties going to the earlier trip. Each trip's description names that trip's part
  and share ("Payment of $10.31 (minus $0.31 Stripe fee) to CFPW, part of a $1,041.13 payment for 2 trips"). A
  one-trip payment's wording is unchanged.
- **Refunds** (`PaymentRecorder.refundLines`). The cumulative, credit-capped refund (owner rule 2026-11-12) is
  split across the trips in proportion to their credits, by the same `apportion` (owner decision 2026-12-09). That
  gives one row per trip on the payer: `{paymentId}-refund` on the payment's own trip and
  `{paymentId}-t-{tripId}-refund` on each other. Every pass recomputes every row from the processor's cumulative
  figure, a zero share included, so a second refund, a reversed one or a lost race's repair rewrites them all
  consistently under the same optimistic lock.
- **Mail and dry run.** The confirmation's `amountsBlock` lists each trip's title with its people's amounts under it.
  The sandbox result panel prefixes each would-be row with its trip's title.
- **REST.** `GET /api/payments/form?tripId=` returns the same boxes. `POST /api/payments` and `/quote` take
  `tripAmounts` (trip id → person id → dollars) beside the flat `amounts`, which still means the body's own trip, so
  the shipped apps keep working. A body carrying both shapes is a 400. The apps do not use the per-trip shape yet.
- **Rollout.** During a blue/green deploy, an OLD task ignores the unknown `tripId`. If it records a multi-trip
  payment (an admin's Finish, or a webhook), every credit goes on the page's trip. If it only rewrites the row (a
  capture, a method re-price), it drops `tripId`, and a later record by the new task does the same. The window is
  minutes and is accepted, not engineered around.
- **Stripe's actual fee** (`actualFeeCents`) is on no ledger row. For a payment of several trips, the "Payment
  recorded" audit line gives it split by trip, by the same `apportion` (`PaymentRecorder.feeSharesByTrip`).
- Tests: `MoneyMathTest` (apportion: thirds, a cent across two or three trips, a single trip, a 5,000-run sum
  property), `PaymentRecorderTest` (several trips, one person on two trips, apportioned refunds),
  `PaymentCommandsTest` (the form, the refusals, the different-processor trip), `LedgerCommandsTest.payTrips...`,
  `PaymentsResourceTest.tripAmounts...`, `PaymentMailerTest`, and the webtest
  `PaymentPagePwIT.oneChargePaysTwoTripsEachOnItsOwnBooks`.

## Store orders ride this pipeline (2026-12; `docs/store.md`)

A store order is an ordinary `Payment` too, with a `PendingOrder` (`Payment.order`, `hasOrder()`, set through the
setter: never rebuild a payment through the builder without copying it) and **no trip**: `tripId` is null and
`orgId` is the selling organization. Nothing is an order until the payment is recorded (pay-first).

- **Start.** `StoreCheckoutCommands.start` builds the payment through `newOrgPayment(orgId, tripId, ...)` (what
  `newPayment(trip, ...)` now delegates to) and starts it with the `startPrepared` form that takes the RETURN BASE
  (`pageUrl?org=..&payment=..`; the trip form builds `pageUrl?trip=..&payment=..` and delegates, unchanged). Fees are
  ALWAYS `FeesPaidBy.ORGANIZATION` and there is no donation line: the organization absorbs the processing fee, so
  that the price shown is the price charged (`docs/store.md`, "Design in brief"). The charge therefore equals the
  quote's total exactly, and the capture's gross check compares against what the buyer agreed to. A $0 order is
  an OFFLINE "FREE" payment recorded at once (`recordFree`); its `Start` has no approval address and no client
  secret (`Start.isAlreadyComplete()`). The total it charges is priced by `StoreCartCommands.priced`, the cart
  page's and the REST quotes' own rule, on the rows it has just read fresh. A SANDBOX start does not empty the
  cart cookie.
- **No trip, in one place.** `tripOf(payment)` is `PaymentCommands`' one read of a payment's trip on its
  completion paths (`recordNow`, `finalizeRecorded`, the failed-payment mail) and answers null for a blank trip
  id; `targetOf(payment)` is the audit trail's "trip {id}" or "store order {number}"; `#{payment.describe(pmt)}`
  is what the reconciliation page titles a row with (the trip's title, or "Store order {number}").
- **Record.** `recordNow` calls `StoreOrders.finalizeOrderAs` right after the ledger write, in the same guarded
  step as the checkout hook: the order row (created only if absent; the loser of that create reads and adopts the
  winner's), its Bill and the inventory commit, each idempotent. A failure leaves the payment CAPTURED for Finish.
  The RECORDED winner mails through `StoreMailer` (the buyer's confirmation, the staff notice) instead of
  `PaymentMailer`, and sends no push. A RECORDED order payment whose `finalizedAt` was never stamped is finalized
  by the same repair branch as a checkout's, with no second mail.
- **Give up.** `givenUp(payment)` is called by every writer of CANCELLED or FAILED (`markCanceled`, `markFailed`,
  `startFailed`, `failFromWebhook`) AFTER its conditional put succeeds, and releases the order's inventory hold
  (`StoreOrders.released`). It never throws. A payment brought back by `paidAfterGivenUp` still finalizes:
  committing tolerates a released hold. The store's `cancel` goes through the same `giveUp` as every cancel, so a
  payment the processor already holds is finished, not canceled, and its order is written.
- **Refund.** `refundOnce` reads the processor's cumulative figure and hands it to `applyRefund`, which writes
  the recorder's `{paymentId}-refund` row and then, for an order, `StoreOrders.refundedAs` (the
  `{paymentId}-billrefund` credit, the order's refunded figures, its dated refund entry and status) on EVERY pass,
  inside the existing content-compare loop, so a loser repairs its own rows. `recordManualRefund` is the staff's
  hand entry for an order not paid through Stripe (PayPal, or a payment recorded offline) through the same
  `applyRefund`; it refuses a Stripe payment, whose refunds arrive through the webhook, and moves no money.
  `acceptsManualRefund(paymentId, orgId)` is that door's own refusals asked ahead of time, for the staff page's
  button (`StoreOrders.canRecordRefund`).
- **How it was paid.** `StoreOrders.paidWith(order)` is `PaymentCommands.paidWith` of the order's payment, for the
  order's buyer and the store's managers only: the confirmation and the order page spell it like every other page.
- **Ledger.** A paid order's rows (a $0 order writes none) are `{paymentId}-pay` (+total, the recorder's, stamped
  with `storeOrderId`), `{paymentId}-bill` (-total, category "Store", described from the stored order alone: its
  tax part reads "sales tax (Texas 8.375%) $8.38", the rate through `store/TaxRates`, which stores it in parts
  per million), `{paymentId}-refund` (-R) and `{paymentId}-billrefund` (+R): they net to zero before and after any
  refund. They carry the organization and never a trip; statements show them under "Store purchases", and no page
  or REST call may edit or delete one (`TransactionsCommands.storeRowProblem`; "The ledger's write invariants"
  above).
- **Notify address.** `orgNotifyEmail(orgId)` is the one spelling of the `payment.notify.email` rule: the payment's
  OWN organization's address, no site fallback. `StoreMailer` blind-copies the buyer's confirmation and the
  failed-payment notice to it; the store's own `notifyEmails` get a separate staff notice.

## Step 1 lists Stripe's methods (2026-12-14; the owner's design)

**Why.** The first "Two steps" (2026-12-13) chose the method before anything started, from OUR allow-list, and
guessed the wallets from the browser. Both guesses were wrong in production: desktop Chrome showed no wallet rows,
step 1 offered a bank row the organization's Stripe dashboard did not have on, and a card pick showed Link's saved bank
account on the card's step. The owner: ask Stripe for the payment methods, let the payer pick, and charge for the pick.
With Klarna off inside Link (the setup guide's step 5) there is no pricing ambiguity left, so Stripe's own list drives
the choice. Every Stripe behavior below was checked against real Stripe test mode before it was built.

**The flow (web pages only).** The host's Pay ("Pay and register", "Continue to payment") STARTS the payment as the
apps do, for every priced method, and Stripe answers which of them it offers for it: the intent's computed
`payment_method_types` (the dashboard's methods, each method's own limits such as Affirm's amount range, less the
excluded types), carried by `CreatedOrder.Inline.offeredTypes` to `PaymentCommands.Start.offeredTypes`.
`PayMethods.park` parks it in the view (`payOffered`) and answers the host's next `payMode`: `choose` (step 1) when
the processor said what it offers, `inline` (straight to the form, the old single form) when it did not.

Step 1 (`../medjugorje/webapp/WEB-INF/payMethodStep.xhtml`, `PayMethods.choices(viewScope)`) has one row per offered
method the app prices, each with its mark, its own total and its fee (unless the organization covers fees): the bank
debit, the card, then the EXPRESS rows Apple Pay, Google Pay (at the card's figures) and Link (the card's price, a row
of its own, the owner's decision), then the others by total. "Lowest fee" marks a strictly lowest total only. Express
rows are drawn hidden; `payMethodStep.js` asks Stripe's Express Checkout Element, mounted out of sight for the
organization's account and the payment's amount (Stripe's deferred mode, not the started payment, which a pick may
already have narrowed: coming back from Affirm, Stripe reported no Link for it), which ones this browser can use (its
`ready` event's `availablePaymentMethods`; a hidden mount still reports, verified 2026-12-14) and shows those: the
page never guesses from the browser. Amazon Pay and Cash App Pay are never
rows: not priced yet, they are excluded from every intent ("hide until priced").

Continue calls `PayMethods.pick`: the type must be in the offered list, then `PaymentCommands.pickMethod` prices the
payment for it (`PayMethods.priceFor`: `pricedForMethod`, the fees under who covers THIS method's fee,
`startedForMethod`, and `allowedMethodTypes` = `PricedMethod.pickedNames()`) and NARROWS the order at the processor
(`PaymentProcessor.narrow`: Stripe updates the amount and `excluded_payment_method_types` to every excludable type
but the kept ones, REPLACING the list, so a later pick narrows afresh). Kept: the method itself; for the card, its
wallets and Link, `card` (Stripe takes Link only beside a card, and cannot exclude it). A refused narrow leaves the
payer on step 1 with `feedback.payMethods.notChanged`.

Step 2 (`WEB-INF/payInlineStep.xhtml`, `payElement.js`) has two shapes. An EXPRESS pick pays with the Express
Checkout Element showing that one method's button (Stripe's Payment Element refuses Link without the card:
"please pass both 'link' and 'card'", verified 2026-12-14); its `confirm` event confirms, and Pay is hidden. Any other
pick uses the Payment Element, which offers only that method (the intent is narrowed), with every wallet and Link set
"never": a card's step is a card form and nothing else. Step 2's "1 How you pay" and "Change" return to step 1 on the
SAME payment (`PayMethods.reopen`: `back` while it is CREATED, else the host's result), and a new pick narrows it again.
Every other way off (Change amounts, Change registration, Back), on step 1 as on step 2, gives the payment up
(`PayMethods.giveUp`, the store's `storeCheckout.cancel`). The page never re-prices a picked payment, and `selectMethod`
answers it unchanged (`PricedMethod.startedFor`).

**The processor page has no method switches any more.** Which methods payers see is the organization's Stripe
dashboard alone (the owner, 2026-12-14): `PricedMethod.priced()` replaces the per-config on/off, stored
`MethodSetting.allowed` values are no longer read, and the processor page keeps only the fee overrides of the methods
with a price of their own. Klarna and Affirm therefore show wherever the dashboard has them on, organization-pays
included (accepted by the owner).

**The apps and the REST starts are unchanged** apart from that: `POST /api/payments` names no method, gets every
priced method, the card estimate, and re-prices through `/method`. The three hosts: `trip/payment.xhtml`,
`trip/joinTrip.xhtml` (a free party and a refusal as before) and `store/checkout.xhtml` (every row the order's total;
the terms tick is recorded at the start). A processor that takes the method on its own pages (PayPal, the redirect
fake, offline) says nothing about what it offers and gets no step 1. The local fake stands in for Stripe:
`FakeProcessor.offeredFor` (its stand-in dashboard: card, Link, the bank debit, Affirm, Klarna), a client secret that
names a picked payment's methods (`clientSecretOf`, refreshed into the view by the pick), and `fakeStripe.js`'s
Express Checkout Element (Link available, no wallet, unless a webtest sets `window.fakeStripeWallets`). Tests:
`PayMethodsTest`, `PricedMethodTest`, `StripeProcessorTest`, and the webtests `PaymentPagePwIT`,
`CheckoutInlinePwIT`, `StoreCheckoutPwIT`.

## The amounts step's fee range (2026-12-14; the owner's request)

The amounts step (the payment page's "Total" and the priced registration page's totals) comes BEFORE any payment
exists, and its quote (`PaymentCommands.quote`, `CheckoutCommands.quote`, the apps' `/quote`) prices the card. A bank
debit may cost the payer nothing and a pay-later method more, so on the web pages the fee line shows the range from
the cheapest method to the dearest ("$0.00 - $1.73") and the total, still the card's, says "(when paid with card)";
step 1 then shows each offered method's exact total. `PayFeeRange` prices the card and every method the processor's
account has on (`PaymentProcessor.enabledTypes`) with THE fee computation under the trip's rule (a covered bank debit
is $0.00), and the fee on a donation the same way. One figure and no label when the methods price alike (or the
organization pays, or the processor prices no methods).

Which methods are on is asked of Stripe, by the owner's choice over pricing every method the app knows: the
account's DEFAULT payment method configuration (`GET /v1/payment_method_configurations`, its `is_default` entry, each
method's `available`), the one our intents use since they name none, on the key set a start would use
(`KeySet.forStart`, so the payment page's dry-run toggle re-renders the totals). The answer is kept on the processor
instance for five minutes (one built per config version and key set, so a saved config reads afresh), a failure for a
minute, and the read gives up after 2 s to connect and 3 s to read, with no retries. The pages never wait for it (the
owner, 2026-12-14: an outside call must not hold up a public page): they render the card's figures, and a
`p:remoteCommand` fired by each render of the totals asks for the range and re-renders the fee line and the total's
label. It cannot know a method's per-amount limits (Affirm's minimum), which only the started intent applies, so the
high end may be a method step 1 does not then list. When Stripe cannot be read (an outage, a restricted key without
the permission) the figures are the card's and both lines say "(when paid with card)". The apps' `/quote` does not
ask: it would call Stripe on every amount change. The store has no fee line, so no range. Tests: `PayFeeRangeTest`,
`StripeProcessorTest`, and the webtest `PaymentPagePwIT`.

## The organization covers the bank fee (2026-12-14; the owner's request)

A trip whose payer covers fees may still make a bank debit free to the payer: `TripPaymentConfig.bankFeeCovered` (the
trip's Payment Settings, "Bank account fee: Organization covers it"; it overlays like every other setting and means
something only when `feesPaidBy` is `PAYER`: `isBankFeeWaived()`). It is fixed on each payment as it starts
(`Payment.bankFeeCovered`, set by `PaymentCommands.newPayment`), like `feesPaidBy`, so a later settings change never
re-prices a payment in flight. Who covers a fee is then per method: `Payment.isPayerPaysFeeFor(pricedFor)` is false for
a total priced for `us_bank_account` on such a payment, and `isPayerPaysFee()` reads the payment's own
`pricedForMethod`. Everything downstream already asks `isPayerPaysFee()`, so a bank debit on such a trip takes the
organization-pays paths: no fee on step 1's bank row ("No fee"), no fee in the total, the organization's Stripe fee on
the ledger, and no shortfall at capture. At capture the cover follows what PAID (`CaptureMethods.payerPaysFeeOf`, the
review of 2026-12-14): only a real bank debit gets it, so a card, Link or pay-later method paying a bank-priced total
(an app whose intent was not narrowed) keeps its own fee and is credited short by what it cost over the bank quote; the
ledger row, the receipt and the result say so in words of their own (`Payment.isCoveredBankPaidOtherwise`), since that
payer was quoted no fee. The web pick and the apps' `/method` (`selectMethod`) both price by `isPayerPaysFeeFor`, so an
app payer switching from the bank back to a card gets the card's fee back. Trips paid together (`paidTogether`) must
agree on it as on `feesPaidBy`. Before this there was no way to do it: a second processor config with a 0% bank override
would have shown $0, but the payer's credit then came up short by Stripe's actual bank fee.

## A fee higher than quoted is the payer's (2026-12-13; the owner's decision)

**The rule.** When the payer covers fees, the credit is the total paid less the processor's ACTUAL fee, never more
than the amounts entered. The owner's words: "if they paid $103.30 with an expected fee of $3.30, but the actual fee
was $6.30, their balance will show a $97 payment, not $100. The trip admin or org admin can later give them a
complimentary credit if they want to cover that cost." It replaces holding such a payment for an administrator
(2026-12-09 to 2026-12-13): the payer sees the credit at once, erring toward the organization. A fee the same or
LOWER than quoted credits the amounts entered (the owner's pick: never more than the base). An organization that
covers fees is untouched: it absorbs whatever the processor takes, as always.

- **The shortfall** (`CaptureMethods.shortfallCents`) is the actual fee over the fee the payment was QUOTED when it
  was priced (`creditFeeCents` plus the organization's `donationFeeCents`, both stored by the pick), a cent being
  rounding, capped at the credits. The quote, never the config read at capture: a rate an administrator changes while
  a bank debit settles must not move what the payer agreed to (pre-push review, 2026-12-13). The donation's fee share
  is inside the quote, so it stays the organization's: only a fee ABOVE the quote shorts the credit. Card wallets and
  Link are card-priced. An international card (+1.5% at Stripe) now credits short. Only processors that price
  methods (Stripe and the inline fake) and only a capture that reports its fee.
- **Stored once, at capture** (`Payment.feeShortfallCents`, null for none), in the same conditional put as the capture,
  so every door and every re-record writes the same rows. `Payment.getCreditedCents()` is what the payment credits:
  refunds cap at it (`PaymentRecorder.refundLines`, the manual refund's limit), and the lookup's Money tab shows it.
- **The rows** (`PaymentRecorder`): their shape (one shared group, one row, a row per person) and ids follow the
  amounts ENTERED, so a shortfall never changes which rows a payment writes; each trip part's shortfall comes off its
  credits in proportion (`MoneyMath.apportion`), and the description names the actual fee: "Stripe (id #...) Payment
  of $103.30 (minus $6.30 Stripe fee, $3.00 more than quoted) to Acme", even for a part whose quoted fee was nothing
  (a method priced at 0).
- **Everything that names the credit says the credited amount**: the receipt mail lists each person's credited amount
  (`PaymentRecorder.creditedAllocations`, split as the rows split it), names the fee the processor actually took
  (`mail.payment.feeHigher`) and measures any balance still owing against `getCreditedCents()`; the payment lookup's
  people list the same amounts; the audit trail's "Payment recorded:" line ends "; credited $97.00, $3.00 less than
  entered: the processor's fee was $3.00 over the quote".
- **The payer's words**: the received result says what went on the balance and why it is less
  (`feedback.paymentResult.received.shortBody`: "$97.00 is on your balance with Acme now, not $100.00: the
  payment method used cost $3.00 more to process than the $3.30 fee we estimated. This can happen when you switch
  payment methods, or for other unforeseen reasons. Questions? Contact Acme.").
- **Waiting for the fee.** With `automatic_async` capture Stripe may post the fee a moment after the charge succeeds
  (the `charge.updated` bullet under "Stripe" below). `StripeProcessor.capture` reads a succeeded charge with no fee
  up to twice more, 400 ms apart; a payer-pays capture still without one is not recorded yet
  (`CaptureMethods.awaitsFee`), and nothing moves but the waiting state: the row is noted `waitingOn` CHECKING (as the
  Link wait was; a value of its own would break a rollback's read), so a payer who leaves before the fee is in finds
  it under "Payments in progress" instead of paying the balance again; the payer's door answers `pending` with the
  result kind
  `recording` ("Payment received. Thank you!", the balance step current, "usually within a minute";
  `PaymentResults.RECORDING`), and the webhook's door answers 503 so Stripe redelivers. The `charge.updated` that brings
  the fee completes it through the webhook's door, and so does the payer's result page: `WEB-INF/payResult.xhtml`
  reloads a `recording` result up to five times, three seconds apart, and each load asks Stripe again; after that its
  Check status does. A hold (a gross
  mismatch, a method outside the allow-list) never waits for a fee. An administrator's Finish records with what it
  has, as does an answer that the processor already captured: with no fee, the full credit. The apps read `recording`
  as a kind they do not know yet: they show the server's words.
- **Tests**: `PaymentCommandsTest` (the shortfall at each price, the wait, the doors), `PaymentRecorderTest` (the rows
  and the refund cap), `PaymentResultsTest`, `StripeWebhookResourceTest`; the local fake's `?highFee=1` on
  `trip/fakeCheckout.jsf` reports a fee $3.00 over its rate (`FakeProcessor.markHighFee`), and `?feeLater=1` answers
  the order's next capture with no fee yet (`FakeProcessor.markFeeLater`), for the webtests.

## The flow (`action/PaymentCommands` -- Java-first, user-locked)

ALL flow logic is Java; `trip/payment.xhtml` and `api/PaymentsResource` (v2: `POST payments`,
`/quote`, `/{id}/complete`, `/{id}/cancel`; return URLs allowlisted per `payment.returnUrl.allowedPrefixes`
PLUS any organization site the live `SiteIndex` knows -- `https://{slug}.{base}/…`, whole host, https only)
are thin callers of the same methods -- that is what makes iOS/Android possible.

`Payment` rows (`payments` table, PK paymentId, **uncached**) are the durable state machine:
`CREATED → CAPTURED → RECORDED`, terminal CANCELLED/FAILED, transitions as conditional puts on the stored
status (double-submits serialize). Completion order: capture → verify (COMPLETED + real capture id/amount --
`PayPalProcessor` never reports a $0 success; ALREADY_CAPTURED recovers via getOrder) → gross==expected
check (mismatch HOLDS in CAPTURED, below) → idempotent record → RECORDED → confirmation mail (failure audited,
never blocks). `admin/payments.jsf` lists non-terminal payments with a "Finish" that reruns the same path and,
since 2026-11, an "Abandon" for a CREATED payment the payer walked away from (cancels the order at the
processor, then CANCELLED; a Stripe PaymentIntent never expires on its own).

**A capture whose answer was lost is PENDING, never FAILED (2026-11, both processors).** FAILED is terminal,
tells the payer "you were not charged" and leaves the reconciliation list. A PayPal timeout, a PayPal 5xx/429,
and an `ORDER_ALREADY_CAPTURED` whose recovery read fails all leave the row CREATED: the next return visit or
Finish converges through `ORDER_ALREADY_CAPTURED`. Only a refusal (a 4xx that says the capture did not happen)
is FAILED.

**Held payments (`Payment.heldReason`, 2026-11).** A CAPTURED payment may be HELD: the processor captured a
different amount than expected, or the webhook reported money for a payment that was CANCELLED or FAILED here
(`paidAfterGivenUp`: the payer's saved form completed it after a cancel; the row comes back as CAPTURED, but
only once the processor CONFIRMS the money; a read that fails or says "not settled yet" answers `pending`, the
webhook's 503, so the event is redelivered instead of being answered "cancelled" for good). The
reason is stored WITH the capture, because every completion door reaches the same `complete()`: the payer's
return page and REST call and the webhook answer `mismatch` for a held payment and record nothing; ONLY a site
admin's Finish (`adminComplete`) records it, and the reconciliation page's Status column shows the reason
(`payment.holdOf`). A CAPTURED row from before the field existed is told by its amounts (an OFFLINE payment's
gross is whatever was received, so it is never held).

**Giving a payment up asks the processor first (2026-11).** `cancelPayment` (the payer's Cancel, "Change
amounts", "Change registration", `POST /api/payments/{id}/cancel`) and the admin's Abandon call
`PaymentProcessor.cancel`, which answers where the order stands, and mark the row CANCELLED only on `OPEN`.
`SETTLING` (a bank debit in flight, which looks exactly like a walked-away payment here: CREATED, no capture
id) and `UNKNOWN` (the processor could not be reached) refuse with a growl; `PAID` finishes the payment through
`complete()` instead. The old order (CANCELLED first, then a processor cancel that could not fail) let an
abandoned debit clear days later into a CANCELLED row.

**Two shapes of start (2026-11).** `startPayment` answers a `Start`: `approvalUrl` for a REDIRECT processor
(PayPal, the fake checkout) or `publishableKey` + `clientSecret` (+ `scriptUrl`) for an INLINE one (Stripe):
the page then renders a second step with the processor's form mounted in place (`trip-js/payElement.js`
over Stripe.js; `trip-js/fakeStripe.js` locally) and the processor redirects to the same `?trip=..&payment=..`
completion path afterwards -- so the page's `initPage` is the one completion door for both shapes. The Pay
button is a FULL postback on purpose: the mounted iframes must never sit inside an ajax-updated region.

**PENDING has two flavors** (`CaptureResult.isSettling()`): with a processor reference, the payer's method was
ACCEPTED and settlement is outstanding (a US bank debit, 3-5 business days) and the row stays CREATED until the
webhook (or Finish) records it; without one, nothing was accepted yet, and since 2026-12-10 the processor says why in
`CaptureResult.next` (a bank account to verify, a step left unfinished, a decline after the return), or says nothing
because it could not be asked. The next section is what the payer is told in each case. A declined card inside the
Element is NOT a terminal failure: the payer retries on the same intent.

**The record race** (fixed 2026-11): the return page and the webhook can both finish one CAPTURED row. The
loser's RECORDED conditional put fails; it re-reads the row and answers the winner's outcome WITHOUT mailing,
pushing or auditing again (`adoptWinner`). Before the fix the loser mailed a second confirmation.

Audit: `AuditAction.PAYMENT` targeted at `payment:{id}` for start/complete/fail, `[SANDBOX] ` prefixed in
sandbox.

## After a payment attempt: what the payer sees (2026-12-10; owner-approved plan)

A manually entered US bank account needs micro-deposit verification: the PaymentIntent stays `requires_action` with
`next_action.type = verify_with_microdeposits` for up to 10 days. The page used to call that "try again in a moment"
under "Payment processing", with no way off the page. Every outcome now has words, a time, a timeline and a way back.

- **Words are Java's** (`action/PaymentResults`, `feedback.paymentResult.*`): `Completion.kind` (`received`,
  `refunded`, `sandbox`, `canceled`, `failed`, `bankReturned`, `verifyFailed`, `declined`, `settling`, `verifyBank`,
  `unfinished`, `checking`, `recording`, `held`, `notFound`), `headline`, `body`, `next`, `steps` (the timeline:
  label, detail, `done` / `current` / `todo` / `failed`), the receipt facts (`startedAt` as an ISO instant,
  `startedText`, amount, organization, trips, processor, the organization's contact address). Filled only for the
  payer's own door (`completePayment`, `returnFromCancel`); the payment page and the registration page read them, and so
  does REST through ONE builder, `PaymentsResource.resultBody` (`docs/api-contract.md`, "In-app checkout"), which
  `complete`, the describing cancel (`returnFromCancel`) and the checkout's at-once completion all answer: `status`,
  `message`, `dryRunLines`, `kind`, `chipSeverity`, `paymentId`; for a described outcome `headline`, `body`, `next`,
  `startedAt`, `paidAt`, `mailExpected`, `action`, `tripId`, `amountFormatted`, `orgName`, `tripTitles` (a list),
  `processorName`, `reference`, `orgContactEmail`, `recordedBefore`, `cancelRefused`, `steps`; for a checkout
  `checkout` and `registered` (`CheckoutCommands.registeredBy`). No words-in-a-zone time field goes out: the apps
  print the instants in the device's clock. `status` keeps its wire values: a new status would render nothing on a
  page or app that does not know it. The timeline's "Paid" step carries when the processor took the money
  (`capturedAt`, as `at` and in words; 2026-12-14).
- **The receipt is an itemized statement** (the owner's "Statement" design, 2026-12-14): `action/PaymentStatement`
  (`#{payStatement}`), resolved per request from the payment and never held in the `Completion`, which the apps read and
  a session may hold. Each person's credit AS CREDITED (`PaymentRecorder.creditedAllocations`) with its trip, the
  donation, the fee (what is left of the total after the credits and the donation, so the lines always add up and a fee
  over the quote shows as a larger fee and a smaller credit), whose the fee was (chosen as the confirmation mail's
  `PaymentMailer.feeNote` chooses: "added to the total", "$0.00, covered by {org}", "taken from the credit" for a
  covered bank fee paid another way, nothing for an offline payment, which shows no fee line), the total, any refund,
  and "Paid by" when the reader is not the payer. Only where money moved (captured or recorded): a canceled, failed or
  pending payment charged nothing, so it shows the references alone. Under both panels, the reference numbers with Copy:
  the processor's own (Stripe's Payment ID, PayPal's order id), PayPal's transaction id (its capture id, what PayPal's
  activity and receipts show; a Stripe capture id is not shown, Stripe being searched by Payment ID) and ours; for staff
  who may look the payment up (`PaymentLookup.mayView`), Stripe's dashboard and "Look up this payment". Who sees it at
  all: the payer and whoever may act on the payment (`mayComplete`), and those staff; anyone else gets the receipt as
  before. REST sends the same as `statement` in the result body.
- **`StripeProcessor.verified`** branches on `next_action.type`, never on `requires_action` alone (Stripe's
  lifecycle guide): `verify_with_microdeposits` is `NextStep.verifyBank(hosted_verification_url, arrival_date,
  microdeposit_type)`; any other action and `requires_confirmation` are unfinished; `requires_payment_method` with a
  `last_payment_error` is a decline (its message), without one unfinished. `cancel` still releases a
  `requires_action` intent: no money moves before verification.
- **The hosted verification page, not `stripe.verifyMicrodepositsForPayment`**: it is where Stripe's own email
  sends the payer (live mode, when the payment method has a billing email, which the Payment Element collects), it
  handles both deposit kinds and the attempt counting in Stripe's languages, and the intent is `processing` for days
  after verification either way. **The URL is never stored**: it is read from the intent on each visit (the capture
  read the page already makes). Stripe's ACH customer emails must stay ON (setup-instructions.txt, Stripe step 7).
- **What a payment waits on is stored** the first time a door sees it (`Payment.waitingOn` VERIFY_BANK / SETTLING /
  CHECKING, `waitingSince`, `depositsBy`; `PaymentCommands.noteWaiting`, an optimistic replace, CHECKING never
  replacing a known state). The hosted page never returns to us, so the `payment_intent.processing` webhook
  (`settlingFromWebhook`) moves VERIFY_BANK to SETTLING. A failure stores Stripe's `last_payment_error.code`
  (`Payment.failureCode`): the micro-deposit codes read as `verifyFailed`, any other bank code as `bankReturned`.
  These fields are also the hook for the bank verification email, below.
- **The bank verification email** (2026-12-15, email plan phase 3; `action/BankVerifyMail`): the first time a door
  notes a trip payment waiting on VERIFY_BANK, two jobs of the scheduler are scheduled, keyed by the payment
  (`payment.bank-verify:first:{id}` at once, `payment.bank-verify:nudge:{id}` two days before the last day to
  confirm at the hour scheduled messages go, never after that day ends; no nudge without a `depositsBy` or once its
  time has passed). `depositsBy` is the day the deposit ARRIVES; the last day is ten days later
  (`PaymentMailer.verifyLastDay`, the window the result page states). A payment noted again (its deadline moved)
  schedules nothing new. Each run re-reads the payment and mails only while it is still CREATED and still waiting
  on the bank, so a payer who confirmed hears nothing more.
  The mail is the `bank-verify` MAIL starter (`PaymentMailer.sendBankVerify`, from the payments' From, no office
  copy): what is coming, a link to the payment's own result page (`resultUrlOf`, on the trip's organization's base
  URL), which reads Stripe's hosted page fresh, and "by {last day}" (`mail.payment.verifyBy`), written in the
  language of the version actually sent (`MailCommands.writtenLocale`: English until a `bank-verify@es`/`@hr` row
  is installed, so no English email carries one translated sentence). Delivery is at least
  once, so a runner that dies between the send and its "done" can mail a second copy; accepted for a notice. A
  sandbox payment and a store order's payment get neither mail (neither gets a trip confirmation either).
  Stripe's own ACH emails still go out beside it.
- **Coming back**: the result URL (`/trip/payment.jsf?trip=..&payment=..`) re-reads the live state on every visit.
  `openPaymentsOf(orgId)` lists the caller's OWN payments that are CREATED with a `waitingOn`, or CAPTURED and held,
  of that organization and site reach (sandbox ones included, marked, so a payments admin can rehearse): the Balance
  page's "Payments in progress" and the payment page's notice. It reads the payments table's `payerId-createdAt`
  index (`PaymentDAO.BY_PAYER`; every put writes `payerId` and `createdAt` top level through one item builder; older
  rows by the pages repo's `scripts/payments-payer-index.sh`; a missing index answers nothing, logged once), then each
  row strongly. A CREATED row never seen waiting is a form the payer walked away from and is not listed; a decline or
  a step left unfinished clears what a payment was noted waiting on, so it leaves the list. Recorded rows link back
  through `paymentLinksOf(txIds)` (the recorder's deterministic ids, `PaymentRecorder.paymentIdOfRow`, matched
  against the caller's own payment ids from the same index, each payment read once per page), for the payer only.
  A registration checkout's links open the registration page (`PaymentCommands.resultUrlOf`), the rest the payment
  page. The apps read both through REST: `GET /api/payments/open?org=` is `openPaymentsOf` (the caller's own, never
  another person's), and a ledger row's `paymentId` / `paymentCheckout` are `paymentRefsOf(txIds)`, the payment
  behind each row for its payer, on which `paymentLinksOf` is built (`TransactionsResource.forPerson` reads it once
  per ledger). A recorded payment refunded later reads `refunded`, never "a receipt is on its way"; and that promise is
  made only on the visit that recorded the payment (`Completion.recordedBefore` says "was emailed" after that).
- **The way back to the balance** (2026-12-12): every result carries it. For a received payment it reads "See your
  trip balance" (it read "See your updated balance", which was wrong for a payer opening the result again later), for
  the rest "Back to your balance". On the website it is `PayPageCommands.balanceUrl`, the organization's statement
  (never the `?trip=` form, which turns a payer who is not on the roster away) with `&card={tripId}`, which gates
  nothing: the statement opens that trip's card, scrolls it to the top and outlines it for a moment (on a family
  with several trips the paid one was otherwise far down the page). The apps land the same way on the statement
  that opened the payment (iOS `OrgLedger.groupId(of:)`, Android its equivalent).
- **The cancel return** (`returnFromCancel`) answers where the payment really stands when the cancel was refused (a
  debit settling, the processor unreachable, the money already in), with the reason on the result itself
  (`Completion.cancelRefused`); it used to say "canceled" whatever happened. It never CAPTURES: a PayPal capture is
  a write, and the payer asked to cancel, so a cancel that could not be confirmed answers the stored state.
  **"Try again"** (`startOver`) gives an open payment up first, quietly, so an intent left waiting cannot be
  confirmed later and charge twice.
- **Mail is promised only when it goes out** (`mailExpected`): never for sandbox, and otherwise exactly when
  `PaymentMailer.willSend` says so for the send that runs (`PaymentCommands.mailOf`): a payer address, plus a
  confirmation template and a From for the plain confirmation, a From alone for a registration checkout's
  confirmation and for the failure notice of a FAILED payment (each the test its send itself makes). Nothing is
  mailed when a payment starts settling or needs verification; the confirmation goes when it is recorded, the
  failure notice from `failFromWebhook`.
- Tests: `PaymentResultsTest`, `PaymentCommandsTest` (verify, listing, the processing event, the failure codes, the
  cancel return, a refused cancel of a verification, try again, row links), `StripeProcessorTest`,
  `FakeProcessorTest` (`markVerify`, `verifyBank`, `refuseCancel`), `PaymentDAOTest` (the index through every put),
  `StripeWebhookResourceTest`; the REST shapes in `PaymentsResourceTest` (result body, open list, describing cancel,
  destination), `TransactionsResourceTest` (row links, the statement) and `RegistrationsResourceTest`; the webtests
  in `PaymentPagePwIT`.

## Idempotency (reviewed 2026-11-02; holds across concurrent ECS tasks)

Every guard is a DynamoDB conditional write, never an in-process lock, because a blue/green deploy runs two
tasks and the webhook, the return page and an admin's Finish can hit different ones at the same moment:

- **Create**: `createPayment` is `attribute_not_exists` (one row per start; a double-submitted Pay button makes
  two payments, two orders, and the one the payer never confirms is abandoned, never charged).
- **Capture / record**: `transitionPayment` is conditional on the EXACT stored status, so of two writers moving
  CREATED→CAPTURED or CAPTURED→RECORDED one loses and `adoptWinner`s (no second mail, push or audit). The
  ledger rows are written BEFORE that put, by both writers, which is only safe because every row id is
  DETERMINISTIC and the write is a put: `{paymentId}-pay` (single credit), `{paymentId}-pay-{personId}` (each
  member of a SHARED group or an unequal split), `{paymentId}-don` / `-donx`, `{paymentId}-refund`. The SHARED
  rows were the hole (fixed 2026-11-02): the generic group writer looked a member's row up by group and minted
  a RANDOM id when none existed, so two concurrent recorders each created a row per member and the ledger
  double-credited. `PaymentRecorder` now writes group rows itself with the deterministic id (an existing
  group row keeps its old id). Processor captures are idempotent on their side (PayPal answers
  ORDER_ALREADY_CAPTURED → ALREADY_CAPTURED; Stripe's capture is a read).
- **Refunds**: `Payment.refundedCents` is an optimistic lock. Each delivery writes the ledger row (a put on the
  deterministic id) and then `replacePaymentIfUnchanged`, conditional on the stored row's CONTENT being
  byte-for-byte what it read; a lost race re-reads the payment AND the processor and goes again, so the
  stale-read interleaving (A read $25 before the second refund, B read $100 and finished first, A's row lands
  last) ends with A repairing its own row to $100. Four attempts, then `pending` → 503 so Stripe redelivers.
  Exact duplicates converge on their own (same total, same row). The content compare, not a version
  attribute, so rows written by older builds lock correctly too.
- **FAILED / CANCELLED and their mails** happen only after the conditional put succeeds: once.
- **Re-pricing** (`selectMethod`): the PaymentIntent is updated first, then the row (status-conditional). Two
  overlapping picks could leave the two disagreeing, which the capture's gross-vs-expected check turns into a
  `mismatch` HELD for an administrator rather than a wrong charge; the page serializes its requests and keeps
  Pay disabled while one is in flight, so this needs two browsers on one payment.

## Sandbox mode

The ORG-scoped `paymentsAdmin` privilege -- `paymentsAdmin@the-trip's-org`, granted on the org People page;
site admins implicitly qualify, and the retired global variant grants nothing -- shows a toggle on the
payment page (`PaymentCommands.isSandboxAllowed(trip)`, which is `isPaymentsAdmin(trip)`; an org-less legacy
trip offers sandbox to site admins only). The same grant opens the trip editor's Payment Settings row (2026-11-02)
and the org's Payment Processors page (`ProcessorSetupCommands.mayManage`, "Who manages an org's processors" above),
and since 2026-11-12 it is also what `POST`/`PUT /api/trips` require to change a trip's `paymentConfig` and what a
`GET /api/trips/{id}` requires to read it back (a trip manager or an `addTrip` creator without the grant gets 403
on a changing write and no `paymentConfig` on the read; an unchanged or empty one passes).
Sandbox runs the SAME pipeline against the config's TEST key set (whatever the config's mode), but the recorder
**dry-runs** --
no ledger rows, no mail, and the would-have-written rows render in the result panel. Sandbox payments are
excluded from balances and the reconciliation list.

## Finding a payment (2026-12; `action/PaymentLookup`, `#{paymentLookup}`)

Staff looking at a payment in a processor's dashboard find it here with one box, Admin, "Find a payment"
(`admin/paymentLookup.jsf`, `?q=` reproduces a lookup). The input is trimmed and may be: our payment id (Stripe's
metadata `paymentId`; a point read), a ledger row id a payment wrote (the recorder's, `PaymentRecorder.paymentIdOfRow`,
or a Bill row its recording wrote: a registration's `{paymentId}-bill-{personId}`, a store order's `{paymentId}-bill`
and `-billrefund`; `PaymentLookup.paymentIdOfRow`, then a point read), or anything else, matched against every
payment's `orderRef` (Stripe's `pi_...`, a PayPal order id),
`captureId` and store order number. The match is a Java filter over a scan of the payments table, as the
reconciliation list does: no processor call and no index (an `orderRef` index can come if the table grows). The shape
of the input only picks the hint under the box and the audit's words; a Stripe charge id (`ch_`, `py_`) is never
stored, so it gets the hint to paste the Payment ID instead.

- **Access (owner's decisions):** a site admin sees every payment, an organization's `paymentsAdmin` that
  organization's, a `tripFinAdmin` a payment on their trip: its own trip, or the trip of ANY of its credits (one charge
  may pay several trips, `Payment.Allocation.tripId`); a store order's payment (no trip) needs one of the first two.
  A `tripFinAdmin` who is neither a site admin nor the organization's `paymentsAdmin` is shown only the credits and
  the ledger rows on trips where they hold `tripFinAdmin`: another trip's are left out entirely, not masked and not
  counted (the Ledger tab's count is theirs). When that leaves their Ledger tab empty while every credit, or a row it
  really wrote, is on another trip, the tab and the "On our ledger" tile say the lines are on trips they do not
  manage, never "nothing recorded yet": the payment's own trip admits its finance admin even when every credit is
  elsewhere, and that admin must not record it again by hand. The header, the money and the references stay the
  payment's own. Like every money read, only payments of organizations the request's site reaches ("Money is
  site-scoped on read").
  Access is checked before a match is chosen, and a payment out of reach answers EXACTLY like none, in the page and
  in the audit trail: the lookup never confirms that a payment exists. The page gate admits a site admin and anyone
  holding `paymentsAdmin` somewhere or `tripFinAdmin` on one of the site's 500 most recent trips (there is no index
  of a person's trip grants, so an older trip's finance admin is refused the page).
- **Audit:** each lookup (Find, a recent row, the first visit with `?q=`) writes one PAYMENT record: the actor, the
  KIND of input (never the text typed) and the payment id (on that payment's organization's trail) or `none`.
  Re-rendering the same result writes nothing.
- **Read-only:** `PaymentCommands.staffOutcome` gives the chip and timeline from the stored status alone (it never
  asks the processor and never changes the payment); a held payment reads the administrator's wording of its hold.
- **What it shows:** amount, the result page's status chip, Dry run / Test keys / Live keys / Offline payment (a check,
  cash, a comp, a free registration or store order: no processor, so no key set), and how it was found; the payer
  (the email only where the payer's privacy shows it), what it paid for, the organization, the processor and the
  method; problems (a hold, a bank to verify, a debit settling, a failure, a dry run); and tabs for the credits, the
  money and fees, our ledger rows with the Bill rows written beside them, the references with Copy and "View in
  Stripe" (`dashboard.stripe.com/` plus `test/` for test keys or a dry run, plus `payments/{pi}`; PayPal shows the ids
  only), and the timeline.
- **Links only where the page admits the reader:** a ledger row links to the row on that trip's books only for a
  reader `trip/transaction.jsf` admits: a site admin, the row's own person, or the trip's finance admin for a row on
  its books (`TripFinanceGate.mayWriteRow`, the rule `tripStaffMayOpen` applies) whom the page's `?trip=` resolves
  for (on the roster, managing someone on it, or `tripFinView` on it). "Paid for" links the trip's ledger only for a
  reader `TripFinanceGate.seesMoney` admits. Anyone else, an organization's `paymentsAdmin` among them, reads plain
  text instead of a link that lands on "not allowed".
- **Not found** lists the likely reasons: a run on a local or development server (same Stripe sandbox, records
  on that server), another Stripe account, a payment outside the caller's reach, or a reference we do not keep.

## Processors (`pay/`)

`PaymentProcessor` SPI (createOrder → a redirect `approvalUrl` OR an inline client secret; capture → verified
result, naming the method that paid when the processor says; cancel → release the order and answer where it
stands: `OPEN`, `SETTLING`, `PAID`, `UNKNOWN`), built per config by `PaymentProcessors.forConfig(config, sandbox)`
(the second argument is "use the TEST key set", `KeySet`; memoized per config id+version+set -- rotation without
restart). `FakeProcessor` + `trip/fakeCheckout.xhtml`
drive the whole flow locally (webtest: `PaymentPagePwIT`): the CFPW org default is the REDIRECT fake, and the
INLINE fake (`publicConfig.inline=true`, `FakeData.CFPW_INLINE_PROCESSOR_ID`) is what the Summer Demo trip's
own payment config points at for laptop runs and what the webtest points its OWN trip at through the trips
API's `paymentConfig` (2026-11). The fake checkout page doubles as the inline fake's back end (`?async=1` =
pay as bank, `?verify=1` = pay as a bank account that needs micro-deposit verification, whose `?verifyBank=1` page
stands in for Stripe's hosted one, `?settle=1` = the webhook stand-in, `?captureShort=1` = a capture one cent short of
the order, which
takes the real HELD path for the reconciliation page, `PaymentReconciliationPwIT`, `?refuseCancel=1` = every cancel
of the order answers UNKNOWN, so a payment waiting on verification keeps "Cancel and pay another way" and its refused
path can be walked); `FakeProcessor.refund` /
`PaymentCommands.fakeRefund` stand in for a dashboard refund, and the fake carries Stripe's bank pricing so
re-pricing is exercised locally.
Zeffy: a future record-only kind.

### Stripe (shipped 2026-11)

- **One place for fees** (2026-11): `PaymentCommands.feesFor(config, payerPays, credits, donation, bank)` is the
  only computation of a payment's fee shares and total; the live quote, `newPayment`, `selectMethod` and
  `CheckoutCommands.quote` all read it. Processor names come from `ProcessorType.getLabel()`.
- **Shape**: `StripeProcessor` creates a PaymentIntent (`automatic_payment_methods`, so the org's Stripe
  dashboard decides which methods the form offers: cards, Link, US bank account, Apple Pay, Google Pay) and
  answers its client secret; the website mounts Stripe's **Payment Element** in `trip/payment.xhtml`, the
  apps present the native PaymentSheet's **FlowController** with the same secret (`POST /api/payments` →
  `clientSecret`, `publishableKey`, `merchantName`, `paymentId`; since 2026-12, so a pick can be re-priced before
  Pay, below). Card data is Stripe's iframes / native sheet, never ours:
  the org's PCI scope is SAQ A. Hosted Checkout was considered and rejected (the owner wants an on-page form).
- **Ids**: `orderRef` = `captureId` = the PaymentIntent id (`pi_...`), what Stripe's dashboard, refunds and
  disputes key on; `capture` is a verification READ of the intent (`succeeded` + a positive USD
  `amount_received` is the ONLY success; `processing` = the settling PENDING; `canceled` = FAILED; a transport
  failure = plain PENDING, never FAILED, because FAILED is terminal and would strand paid money). The fee comes
  from the expanded balance transaction when present.
- **Keys**: per org, pasted on `admin/orgProcessors.jsf` (by whoever `ProcessorSetupCommands.mayManage` admits), a
  setup checklist per config (`pay/ProcessorSetup`, the
  rule of which step is done, next or not yet; through `#{procSetup}`): Name and type, Test keys, Test webhook, Live
  keys, Live webhook, Go live (locked until the live steps are done, DONE once live), Wallets (optional). The test
  keys are entered once; the live keys can be pasted and tested while still in Sandbox. A Stripe key of the other
  mode (StripeProcessor refuses it), the publishable key or the secret judged by its hint's prefix, counts as
  missing, and the page says so. `publicConfig.clientId` /
  `sandboxPublicConfig.clientId` = the live / test publishable key; a STRIPE config needs at least one (a new org
  rehearses on the test set before Stripe verifies it), and a set without its key fails "not configured" at
  checkout and in Test until it is pasted. Secret-store `clientSecret`/`clientSecretSandbox` = secret key,
  `webhookSecret`/`webhookSecretSandbox` = the two endpoints' signing secrets. The test set is Stripe TEST mode; the
  processor refuses a key whose `_test_`/`_live_` segment disagrees with the set. Every SDK call passes the
  key in `RequestOptions`; `ArchitectureTest` bans the process-global `Stripe.apiKey`.
- **Webhook**: `api/StripeWebhookResource`, `POST /api/webhooks/stripe/{configId}` (the page shows the URL),
  deliberately not `@TripApi`: the body's HMAC (`Stripe-Signature`) is verified against THAT config's live and test
  secrets before anything is read (both verify only while the two slots hold the same secret, between the key-set
  migration's apply and cleanup; the event's livemode then says which endpoint sent it). It reads only
  `metadata.paymentId`, the intent id, `status` and the failed method's type from the RAW event JSON (the SDK's typed
  object is empty when the endpoint's API version differs), checks the event belongs to the stored row (config, intent
  id, the endpoint of the key set the payment was made with, livemode) -- a mismatch is audited and answered 200 -- then
  calls the trusted `PaymentCommands.*FromWebhook` paths under the system actor: `payment_intent.succeeded` →
  `completeFromWebhook` (re-reads the intent; 503 when the read answers pending so Stripe redelivers), `payment_failed`
  with a `us_bank_account` → `failFromWebhook` (FAILED + the `payment-failed` mail; a card decline is `noteFailure`,
  audit only), `canceled` → `cancelFromWebhook`, `processing` → 200. Re-delivery is a no-op through the state machine;
  there is no event-id table.
- **The fee arrives later: `charge.updated` (2026-12-13).** Stripe captures asynchronously by default
  (`automatic_async`, docs.stripe.com/payments/payment-intents/asynchronous-capture): when `payment_intent.succeeded`
  fires, the charge's `balance_transaction`, which holds the fee, may still be null. Stripe fills it in later (its SLA
  is an hour; usually seconds) and says so with `charge.updated`. Before this event was handled the capture stored
  whatever its one read found, so most payments kept `actualFeeCents = null` (an Apple Pay card payment in production,
  2026-12-13) and nothing ever filled it: the lookup's Money tab, the "Payment recorded" audit line's per-trip fee note
  and the Link fee check all read that field. Now the webhook answers a `charge.updated` whose charge has a balance
  transaction through `PaymentCommands.feeFromWebhook`: a RECORDED payment, or a HELD one (which stays held), with no
  fee gets the fee re-read from Stripe with the organization's key (`PaymentProcessor.feeCents`, the intent's latest
  charge, never the event's figure), under the same optimistic lock as a refund, and one audit line on the payment's
  organization trail, "Processor fee recorded: $X". Nothing else changes: not the status, the ledger or what paid; a
  stored fee is left as it is, so a redelivery reads nothing, and a RECORDED payment's rows are never rewritten for a
  fee that came late. A CREATED payment whose charge succeeded is one `CaptureMethods.awaitsFee` left waiting for its
  fee (a payer-pays credit follows it, "A fee higher than quoted is the payer's" below; before 2026-12-13 only a Link
  capture waited): it completes through `completeFromWebhook`, the door a redelivered `payment_intent.succeeded`
  takes. A payment still being recorded is answered 503 so Stripe redelivers once it is RECORDED: a CAPTURED one that
  is not held. The record writes the whole row
  from the copy the capture holds (the RECORDED put conditions on the status only), so a fee stored in that moment
  would be erased and the audit line would name a fee the row no longer holds. The cost: a CAPTURED row left by a
  failed ledger write gets its fee only from a redelivery after an administrator's Finish, within Stripe's retry
  period (about three days). A CREATED payment whose charge has not succeeded (a bank debit settling) is answered 200
  unchanged, never 503, so Stripe does not redeliver for days. A charge with no balance transaction yet is answered
  200 and read nothing; a fee read that fails is a 503. A payment recorded before this shipped keeps no fee:
  `../medjugorje/scripts/payments-fee-report.sh` lists them. `charge.updated` is in `StripeProcessor.WEBHOOK_EVENTS`,
  so Check endpoint and Go live flag an endpoint that does not send it.
- **Refunds (2026-11)**: the org refunds in its Stripe dashboard; `charge.refunded` and `charge.refund.updated`
  (a refund that changes later, such as a bank refund that fails) reach the same endpoint. Both are in
  `StripeProcessor.WEBHOOK_EVENTS`, so Check endpoint flags an endpoint missing either (until 2026-12-13 it skipped
  `charge.refund.updated`, which the guides asked for). The event's object is the CHARGE (or the refund), so the
  row is found by `metadata.paymentId` (Stripe copies the intent's metadata onto its charge) or by the intent
  id (= `orderRef`). `PaymentCommands.refundFromWebhook` re-reads the charge's cumulative `amount_refunded`
  from Stripe (`PaymentProcessor.refundedCents`, never the event's number) and
  `PaymentRecorder.recordRefund` writes ONE row on the PAYER, `{paymentId}-refund`, category `Refund`
  ("Stripe (id #pi_…) Refund of $100.00 (partial, of the $984.87 payment) from CFPW"). **The amount is the
  cumulative refund, credits first, CAPPED at what the payment credited (owner's decision 2026-11-12):** Stripe's
  figure is of the gross charge, which also carried the payer-paid fee (never a ledger row) and the donation (a
  balance-neutral +D / -D pair), so taking the gross back left a fully refunded payer owing the fee and the
  donation. A $153.20 charge ($100 credit, $3.20 fee, $50 donation) fully refunded writes -$100.00, and the
  description says so ("Refund of $153.20 from CFPW ($100.00 of it had been credited to this account; the
  processing fee and the donation never were)"). A second partial refund or a redelivery rewrites that same row;
  the original credit rows are never touched (money rows are never destroyed). Only a RECORDED payment is refundable
  against the ledger;
  anything else is audited and answered `unchanged`. An unreadable Stripe answers 503 so Stripe redelivers.
  Sandbox computes and writes nothing. No mail: Stripe's own refund receipt covers it, and the org knows.
  PayPal refunds stay a hand entry (no refund read; the SPI default is "unknown").
- **The method allow-list and price table (owner's decision 2026-12-12).** `pay/PricedMethod` is THE list of the
  methods an inline processor (Stripe, and the local fake) may take, each with what it costs when the payer covers
  fees. CARD-PRICED: `card` (Apple Pay and Google Pay are cards with a wallet; a pick may name `apple_pay` or
  `google_pay`), `link`, `amazon_pay`, `cashapp`: the config's card estimate. A PRICE OF ITS OWN, Stripe's US
  standard rate as the default (stripe.com/pricing/local-payment-methods, read 2026-12-12), overridable per config
  part by part: `us_bank_account` 0.8% capped at $5.00, `klarna` 5.99% + $0.30, `affirm` 6% + $0.30 (Stripe's
  Standard rate; Enhanced is 7.99% + $0.30, an override; both from a summarized read of the pricing page, so the
  override is the safeguard), `afterpay_clearpay` 6% + $0.30, `zip` 4.5% + $0.30. The
  international (+1.5%) and currency-conversion (+1%) surcharges are not modeled (US payers, USD); some businesses
  get a temporary 2.9% + $0.30 on Klarna and Affirm, which is what the override is for. Which methods are offered
  is the organization's Stripe dashboard alone since 2026-12-14 ("Step 1 lists Stripe's methods"): every method
  here is allowed but Amazon Pay and Cash App Pay, not priced yet (`PricedMethod.priced()`), and the processor page
  stores only price overrides (an older config's on/off is no longer read). A rate
  of 100% or more (10000 basis points) is refused on save, the card's or a method's: the gross-up divides by what is
  left (a stored one keeps the method's default rather than throw inside a capture). Enforced in three places:
  - **At Stripe**: the intent EXCLUDES every type Stripe knows (stripe-java's `ExcludedPaymentMethodType`) that the
    payment's own list does not name (a web payment started for one method, "Choosing the method before the payment
    starts" above; the card is excluded from the bank's intent) or else the config does not allow
    (`excluded_payment_method_types`, `StripeProcessor.excludedTypes`), keeping
    `automatic_payment_methods`, so the dashboard still turns methods on and the app only takes some away. Link is
    not an excludable type. Stripe accepts the whole list beside `automatic_payment_methods` (a sandbox create
    with all of it, 2026-12-12: no 400, and an enabled Affirm gone); still to be verified: whether excluding `klarna`
    hides Klarna reached THROUGH Link (one account showed that tab with Klarna off, and such a charge reports its method
    as `link`, with Klarna only as Link's funding source). It does not: 2026-12-13, a CFPW payer was offered "Klarna,
    powered by Link" with Klarna off, so the web pages hid Link for a day. The cause (found by the owner, 2026-12-13):
    the dashboard's Link entry has advanced settings that turn Klarna on INSIDE Link by themselves, apart from the
    Klarna method's own switch; the setup guide (step 5) now says to turn it off there, and Link shows again on the
    card's step (until 2026-12-14, when Link became a step-1 row of its own: "Step 1 lists Stripe's methods" above).
  - **At the pick**: `/method` refuses a type the payment was not offered, or one the list does not know, with 409
    `PAYMENT_METHOD_NOT_ALLOWED` ("This payment method isn't available; please choose another."); the page and the
    apps keep Pay off and say so. No method named is the card, as it always was. "Offered" is the capture's own
    test (`CaptureMethods.offers`), so the pick never refuses what the capture would take, nor takes what it would
    hold.
  - **At capture**: a charge whose method was not allowed, or the list does not know, is HELD (`heldMethodNotAllowed`)
    whoever covers fees, beside the price check below. "Allowed" is what the processor was told when the payment
    STARTED (`Payment.allowedMethodTypes`, kept at the start and stored as `allowedMethods`, the comma-joined string
    it always was, which a rollback can still read; a payment from before it is judged by the config): a bank debit
    settles days later, and an admin turning the bank off meanwhile must not hold a debit that was offered. For the
    same reason a BANK DEBIT the processor already accepted (settling, or waiting on its deposits) is not held for a
    price changed on the processor page while it settles; any other method completing such a payment is judged as it
    pays.
- **Method-aware re-pricing (2026-11 on the web until 2026-12-13, 2026-12 in the apps; the price table 2026-12-12)**:
  THE WEB PAGES NO LONGER RE-PRICE: they price the payment once, for the method picked on step 1 ("Step 1 lists
  Stripe's methods" above); what follows is the apps' path, and any
  caller's that starts with no method. When the payer covers fees, the apps post every pick in FlowController's
  options sheet to `POST /api/payments/{id}/method` (as the web's Payment Element `change` event once did, through
  `trip-js/payElement.js`; that code was removed 2026-12-14, since every web start now carries its pick);
  `PaymentCommands.selectMethod` recomputes the gross-up at the pick's price under the config
  (`PricedMethod.creditFeeCents`: `MoneyMath.creditFeeCents` with the method's rate and fixed part, then its cap,
  `MoneyMath.cappedFeeCents`), re-prices the PaymentIntent (`PaymentProcessor.reprice`, the amount only) and only
  then the `Payment` row, and the page rewrites every `[data-pay-total]` and calls `elements.fetchUpdates()`. A
  card-priced method prices it back to the card estimate. The pay-later methods pay the organization in full up
  front and take their fee at once, like a card, so nothing else about such a payment differs. Whoever may act on
  the payment (`PaymentCommands.mayComplete`: its payer, a site admin, a checkout's registration admins), CREATED
  only, payer-pays only, processors that take methods in their own form only (`ProcessorType.pricesMethods`); a
  processor refusal keeps the quoted total (the page must never show a figure the processor will not charge). The
  started payment tells the page (`data-trip-own-priced`) and the apps (`ownPricedMethods`) which allowed methods
  have a price of their own. Before 2026-12 the apps' PaymentSheet had no method callback and kept the card estimate
  (the org kept the difference); an older app build still does, and `actualFeeCents` records the truth either way.
- **A Link capture was judged by the processor's fee (owner's decision 2026-12-12; SUPERSEDED 2026-12-13 by "A fee
  higher than quoted is the payer's").** Link pays with whatever funds it, a saved card, a bank account or a pay-later
  method (Stripe offered Klarna through Link even where Klarna itself was off, through Link's own advanced settings),
  and the charge then names only `link`: one organization's sandbox Klarna charge read
  `{"link": {"country": "US", "funding_source_group": "lfsg_004"}, "type": "link"}`, its PaymentMethod only `link`, at
  Klarna's fee ($0.38 on $1.34, one `stripe_fee` in `fee_details`). The group id is undocumented and never read. From
  2026-12-12 such a capture was HELD when its fee was higher than the priced method's (`CaptureMethods.linkReason`,
  removed); now it is recorded, and the payer's credit carries the difference like any method's. A recorded Link
  capture at exactly a method's fee is still stored as that method through Link (`CaptureMethods.throughLink`,
  `PaidBy(klarna, wallet link)`: "Klarna (via Link)"). The local fake reports its Klarna the same way (`link`, Klarna's
  fee).
- **A method at another method's price was held at capture (owner's decisions 2026-12-09, bank; 2026-12-12, the
  price table; SUPERSEDED 2026-12-13 by "A fee higher than quoted is the payer's").** The page's word about the picked
  method is not proof of what pays: a payer could take the bank total and pay by card. `Payment.pricedForMethod`
  records what the stored total is priced for. Until 2026-12-13 a method paying a total priced for another at a HIGHER
  fee (a card at the bank price, Klarna at the card estimate, a method the processor did not name) was CAPTURED and
  HELD for an administrator's Finish or refund (`heldWrongMethod`, `heldMethodPrice`; a fee the same or lower was
  recorded from the morning of 2026-12-13). Now such a capture is recorded and the payer's credit is short by the
  difference, so nothing waits on an administrator. Still HELD: a capture whose gross differs from the total, and a
  method outside the allow-list (`heldMethodNotAllowed`: a fault at the processor, not a price). The apps keep Pay
  disabled while a re-priced pick disagrees with the answer's `pricedFor` (`MethodPrice.agrees`); the web page, which
  no longer re-prices, dropped its copy of that check (`payElement.js`, 2026-12-14).
  **History:** from 2026-11-12 the re-price also narrowed the intent to `us_bank_account`
  (`allowed_payment_method_types`) so Stripe would refuse a card, and the capture check only recorded the
  payment and audited the shortfall. Sandbox testing on 2026-12-09 showed Stripe refuses that parameter with
  a 400 on every intent created with `automatic_payment_methods` (ours are), so the lock never engaged and
  each bank pick left a failing call in Stripe's logs; it was removed, and the capture check became the
  guard. **Rejected:** creating intents with explicit `payment_method_types` so the lock would work. It
  takes the choice of methods away from the Stripe dashboard (`admin/help/stripe.xhtml`, Step 5, tells
  admins what to turn on), and our code would have to repeat Stripe's currency and amount filtering (Affirm,
  for one, shows only between $35 and $30,000). The allow-list (above) EXCLUDES instead, which leaves both
  to Stripe; the remaining gap needs a race or deliberate tampering, and the money is still caught at capture.
  Step 1 repeats none of that filtering: its rows ARE what Stripe computed for the created intent ("Step 1 lists
  Stripe's methods" above).
- **Wallets**: "Register this site for wallets" (`OrgCommands.registerPaymentDomain`, Stripe's
  PaymentMethodDomain API) once per host per org account; `WellKnownServlet` serves Stripe's
  `apple-developer-merchantid-domain-association` on every host. The iOS app's Apple Pay certificate is per
  org account and user-run (setup-instructions.txt, "Stripe").
- **Fees**: `ProcessorType.STRIPE(290, 30)` is the card rate, the quote; a method with a price of its own
  (`PricedMethod`, above) applies once the payer picks it, on the website or in an app of 2026-12 or later; in an
  older app the card estimate stands for a bank debit and the org keeps the difference, and a pay-later method at
  the card estimate credits the payer short by its higher fee. `actualFeeCents` records the truth either way.
- **Paid with (2026-12-12)**: the capture's one read of the intent (`latest_charge`, already expanded for the fee)
  also carries `payment_method_details`, stored as `Payment.paidBy` (`Payment.PaidBy`: the kind, a card's brand,
  last four and wallet, a bank debit's bank and last four; codes, never words, and never a full number, which Stripe
  never sends). `pay/PaymentMethods.label` is the ONE place the words come from (`labels.paidBy.*`, one sentence key
  per shape, brand, wallet and method names as proper names), in the reader's language: the result page's "Paid
  with" fact (`Completion.paymentMethodLabel`), the REST result's `paymentMethod` + `paymentMethodLabel`
  (`docs/api-contract.md`, "In-app checkout") and the confirmation mail, where it leads the `feeNote` token ("Paid
  with Visa ending in 4242. Includes a ..."), which the plain and the checkout confirmation templates already print,
  so no organization's installed copy needs a new token. A payment captured before 2026-12-12, a PayPal one (the
  processor does not say) and an offline one show nothing; so does a kind the bundle has no words for. A non-card
  method reached through a wallet reads "Klarna (via Link)" (`common.nameVia`). A capture
  that names no method keeps what an earlier read stored. The fake processor reports Stripe's test data (the 4242
  Visa, STRIPE TEST BANK 6789, and after `?klarna=1` Klarna through Link: `link` at Klarna's fee).
- **No new AWS cost**: same Secrets Manager secret, same ALB (no path rules touch `/api/*`), same tables.

## Local mode seeds

CFPW org (`FakeData.CFPW_ORG_ID`, same UUID as `org-migrate.sh`) holds every fake person; payment defaults
= FAKE processor + payer-pays + donations on, so the Spring Demo seed (`FakeData.FAKE_TRIP_ID`) is
payable out of the box. "Acme Inc" +
Kevin/user3 as its NON-site-admin org admin is the tenant-isolation demo.

## Go-live (user-run, in order)

1. `cdk deploy TripApp` (4 new tables: organizations, org_members, payment_processors, payments + payment
   secret grants + `TRIP_PAYMENT_SECRET`) -- then PITR by hand on all four.
2. `aws secretsmanager create-secret --name trip/payment-processors --secret-string '{}'` (us-west-2).
3. Deploy the app build.
4. `scripts/org-migrate.sh --profile cdk-deploy` (report) → review → `--apply` at quiet time → clear caches
   from admin Settings.
5. `scripts/install-starter-templates.sh` (the `payment-confirmation` MAIL starter).
6. Grant org admins on `/admin/organizations.jsf`, and `paymentsAdmin` on the org People page
   (`/admin/orgPeople.jsf?orgId=…`) to whoever is to manage the org's processors or needs sandbox: an org admin
   holds no processor by being one, and may grant it to themselves (bounded by the org's allow-list --
   `docs/org-admin.md`).
7. As a Payments Admin (or a site admin): enter processor configs + paste credentials on the org's Payment
   Processors page; Test connection; set the trip/org payment config; Send Test Email.
8. Stripe, per organization (2026-11): the numbered steps under "Stripe" in `medjugorje/setup-instructions.txt`
   (keys, the two webhook endpoints with the four `payment_intent.*` events plus `charge.refunded`,
   `charge.refund.updated` and `charge.updated`, wallet
   domain registration per host, the iOS Apple Pay certificate, Stripe's own receipt off); the same steps in
   admin-facing words are the help pages `/admin/help/stripe.jsf` and `/admin/help/paypal.jsf` (medjugorje,
   linked from the processor page, the org hub and the trip editor's Payment Settings dialog); re-run
   `install-starter-templates.sh` for
   the `payment-failed` MAIL starter; ship the app builds that carry PaymentSheet BEFORE switching an org whose
   travelers pay from the apps (an older app gets no `approvalUrl` from a Stripe org and cannot pay).

Recurring cost: ≈$0.45/mo (one secret + four KB-scale tables) -- under the $1 approval line.
