# Trip budget

A per-trip planning budget that a trip administrator creates and keeps revising as conditions change: shared
costs, lodging, per-person extras, and the figures derived from them. Web only for now
(`admin/reports/budget.xhtml` in the private repo); it is built the way every app-reachable feature is (a
bean plus a thin REST wrapper), so the apps can read it later without a second implementation.

## Why it exists

Trip administrators planned budgets in a Google Sheet (the "Budget" tab of `2026-09-HolyAngels`). The sheet
is the oracle for everything below: its lines, inputs and derived figures are reproduced to the cent by
`BudgetMathTest` and `TripBudgetPwIT`. What the sheet could not do is read the trip's own lodging, so the
budget's lodging comes from the trip's lodging options instead of a typed nightly rate.

## The model

| Type | What it is |
|------|------------|
| `model/TripBudget` | ONE row per trip: `people`, `tripNights`, `perPersonBudgetCents`, `toBillCents` (the four typed inputs), `lines`, `lodging`, `orgId`, `createdBy`, `created`, `version` |
| `model/BudgetLine` | A typed line: `kind` (`BudgetLineKind`), `category` (a `SpendCategory` id of the trip's organization, SHARED only; see "Categories" below), `name`, `amountCents`, `perNight` (INDIVIDUAL only), `note`, `payee`, `percentOf` + `percentBps` (a percentage of another line), `offSite`, `sharedTripCents` (a split line's shared trip costs; null = not split) |
| `model/BudgetLodgingLine` | A lodging line: `offerId` (one of the trip's `ReservationOffer`s), `label` (hotel and option name captured at save), `nights`, `people`, `rooms`, `singles`, `payee`, `note`, `offSite` |
| `BudgetLineKind` | `SHARED` (a whole-group cost, divided across everyone) or `INDIVIDUAL` (each participant pays it) |
| `model/SpendCategory`, `SpendCategories` | The organization's categories, shared with the expense report: "Categories" below. Shown in the Shared Expenses table's Category column; no per-category subtotal |

Money is `long` cents in the model and `Double` dollars in forms (USD only). The constructors normalize, so
Jackson, the builders and the no-arg constructors all produce valid rows: a SHARED line always has a category
and is never per night, an INDIVIDUAL line has no category, amounts and counts never go negative, `singles`
never exceeds `people`, and blank text is null.

**Percent lines.** A line with `percentOf` takes `percentBps` basis points (1250 = 12.5%, capped at 1000%) of
another line OF THE SAME KIND (Tips = 10% of Guide; a per-person line only of another per-person line). Its
`amountCents` is derived, not typed: `BudgetMath.resolvePercents` recomputes every percent line on every save
(recursively, so a percent of a percent works), so an edit of the base reaches its followers in the same put
and every reader keeps using `amountCents`. A save is refused when the base is missing, of the other kind,
itself, or would close a cycle (`BudgetMath.percentProblem`); a line others follow cannot be deleted or switch
kind until they change.

**Split lines: shared trip costs and individual costs** (owner, 2026-12-19). A scholarship or a leader's
expenses is not one direct cost: part of it pays for that person's share of costs the budget ALREADY lists (the
coach, the guide, the lodging) and part for costs bought only for them (airfare). Counted whole, the first part
is counted twice wherever real payments are listed: once in the lodging and coach lines, again in the
scholarship. So a typed SHARED line of a two-part category (`SpendCategory.twoPart`, which the organization sets; the
old list has it on Scholarships and Leader expenses) may be entered as two parts. `BudgetLine.canSplit` is only
the line's half (SHARED, not a percent); the category's half needs the organization's list, so
`BudgetCommands.splittable(tripId, form)` and `couldBeSplit(line, categories)` ask it. A line already saved in two
parts keeps them when its category is later made one-part: an edit never merges them quietly. `amountCents`
stays the WHOLE amount and `sharedTripCents` records the part already in the other lines;
`BudgetLine.payableCents` is the rest, the individual costs.

- **The per-person figures keep the whole amount** (`sharedTotal`, `estimatedPerPerson`, `budgetLeftOver`,
  `overall`): the group still has to raise all of it, because that person pays nothing.
- **The estimated money to collect leaves the shared trip costs out too** (`BudgetMath.coveredTripCents`): those
  people are counted in `people` but pay nothing, so their bill is never collected. With both sides adjusted,
  money to collect less the trip total equals the overall figure (owner, 2026-12-19, after a trip showed a
  surplus on one line and a deficit on the card).
- **Whatever lists money paid to someone uses `BudgetMath.payableCents`**: the payee totals, the Other Payments,
  the estimated trip total, and the expense report's budgeted amount (`ExpenseMath.budgeted`).
- **Null means "not split"** and counts in full everywhere, so a line written before the field existed changes
  nothing until someone edits it; the pages mark such a line "Not split" (`BudgetCommands.couldBeSplit`). A line
  entered as two parts with nothing shared is still split (`sharedTripCents` 0), so the hint goes away.
- The constructor refuses the split where it means nothing: any other category, a per-person line, and a percent
  line (its amount is derived on every save, so a typed part of it would go stale); and clamps it to the amount.
- The parts are typed, not computed. The dialog offers the basic ground budget ("One person is billed $1,000.00",
  **Use**, from `BudgetPage.toBillDollars`) for the shared trip costs, but stores the number: nothing follows a
  later change of the price.
- `BudgetLine.canSplit` is THE rule (the constructor, the dialog's `splittable(form)` and the "Not split" hint
  all ask it), so widening it to another category is one edit.

**Paid during the trip or before it.** Every line, lodging lines included, is either paid during the trip, on
site (the default; the "Payments During Trip" checkbox; listed with the Payees) or before it (Other Payments:
flights, insurance, a hotel paid ahead). Both kinds still count in the shared totals and the overall figure:
paid before the trip is still a cost of the trip. The flag is stored INVERTED as `offSite`, the way an option
stores `disabled`: a row written before it existed, a builder that never mentions it, and a form revived from a
session all read as paid during the trip. The forms expose it as `onSite` for the checkbox.

### One row, one put

`trip_budgets` (PK `tripId`, no sort key, no index) holds the whole budget inline, behind one `PointCache`
(`CacheKeys.BUDGET_PREFIX`, `DAO.CacheScope.BUDGET`). `dynamo/BudgetDAO` is the `FamilyDAO` shape: version 0
may only create (`attribute_not_exists`), any other version only replaces that exact stored version, and a
lost race throws `ConditionalCheckFailedException` with the version restored. Why one row rather than a row
per line: a budget is tens of lines, the page always reads all of it, and one put keeps a save atomic, so
"Saved by someone else: reload the page and try again." refuses the whole sheet instead of half-merging it.
The bean caps lines at 200 and lodging lines at 50; the DAO refuses a serialized row over 350 KB before the
store does. Trip delete removes it with one `deleteItem` (`TripDeleteCommands`, `docs/trip-delete.md`).

## Lodging comes from the trip's lodging options

A lodging line points at one of the trip's lodging options and reads its two schedules LIVE: `price` (what
participants are charged) and `cost` + `costExtras` (what the hotel charges). Not rate plans directly: a
`RatePlan` carries the hotel's cost side only, and the participant price is set on the option when the plan
is attached, so only the option has both sides. A plan-linked option shows its plan's name.

Nothing is snapshotted: change a rate on the Lodging tab and the budget follows. An option that is later
deleted reads "(deleted option)" (after its captured label) and counts $0; an option with no price or no
cost counts $0 on that side and raises a warning. Per-date overrides are ignored: the flat `nightlyCents` is
used, because a budget plans a stay in aggregate and has no particular nights to look them up by.

The dialog asks for **nights** and **people** always, **rooms** only when either schedule is PER_ROOM or a
cost extra is per room-night or per stay, and **of which single** only when a PER_PERSON side has a single
supplement (`BudgetMath.needsRooms` / `needsSingles`). Fields the option does not need are hidden, and a save
zeroes them.

## Formulas (`pay/BudgetMath`, long cents, divisions HALF_UP to the cent)

One lodging line L on option O (P = price, C = cost, X = cost extras):

| Quantity | Formula |
|---|---|
| guestNights / roomNights / stays | people × nights / rooms × nights / rooms |
| revenue(L) | P null → 0 and `priceMissing`; PER_PERSON: people × nights × P.nightly + singles × nights × P.singleSupplement; PER_ROOM: rooms × nights × P.nightly |
| hotelCost(L) | C null → 0 and `costMissing` (extras count nothing then either); else the same shape on C plus Σ `CostExtras.amountCents(x, guestNights, roomNights, stays)` |
| margin(L) | revenue − hotelCost (signed) |
| perPersonPrice(L) | PER_PERSON: nights × P.nightly; PER_ROOM: revenue / people (0 when people = 0) |
| singleAddOn(L) | PER_PERSON: nights × P.singleSupplement; PER_ROOM: none, a single occupant pays the whole room |

The whole budget:

| Quantity | Formula | Sheet oracle |
|---|---|---|
| sharedTotal(category) / sharedTotal | Σ SHARED lines in the category / all | 5,940.00 · 3,848.53 · 6,113.66 / 15,902.19 |
| estimatedPerPerson | sharedTotal / people (0 when people = 0) | 345.70 |
| individualExtras | Σ over INDIVIDUAL lines of (perNight ? amount × tripNights : amount) | 0 |
| perPersonCost(L) | hotelCost(L) / people(L), HALF_UP (0 when people = 0): cost extras and cost-side supplements spread over everyone | 304.61 |
| totalPerPersonGround(L) | estimatedPerPerson + perPersonCost(L) + individualExtras: a COST, so the hotel cost, never the participant price | 650.31 |
| toBillReference(L) | perPersonBudget + perPersonPrice(L) + individualExtras | 1,000.00 |
| budgetLeftOver | perPersonBudget × people − sharedTotal ("should be a positive number") | 2,497.81 |
| lodgingRevenue / lodgingCost / lodgingMargin | Σ over the lodging lines | |
| overall | budgetLeftOver + lodgingMargin | |
| tripCents(line) | SHARED → amount; INDIVIDUAL → per-person total × people | |
| payableCents(line) | tripCents, less a split line's shared trip costs: what is actually paid to someone | |
| payee totals | lines paid during the trip only: lodging line → its hotelCost under its payee (default: the hotel's name); a typed line → payableCents under its payee, or under its own name in brackets ("[Badges]") when it has none; grouped case-insensitively on the trimmed payee, first spelling kept; Category lists the lines' categories, distinct ("Guide, Tips"; lodging is "Lodging", a per-person line "Per-person extra") | |
| Payments During Trip | Σ payee totals | 29,914.19 with the lodging oracle |
| Other Payments | the lines paid before the trip, one row each with its category, the same amounts (a split line's row says "including shared trip costs: $1,850.00" under its amount, as a payee's does) | |
| estimated trip total | Payments During Trip + Σ Other Payments | |
| estimated money to collect | (perPersonBudget + individualExtras) × people + lodgingRevenue (what participants are charged for lodging: per person, people × nights × nightly + singles × nights × supplement; per room, rooms × nights × nightly). The extras count whether paid during the trip or before it. Less `coveredTripCents`, the shared trip costs of every split line: the bill of someone the group covers, counted among the people but never collected (owner, 2026-12-19), so that money to collect less the estimated trip total is the overall figure | 48,000.00 with the lodging oracle (no extras) |
| basic ground budget range | toBill, or toBill to toBill + max singleAddOn + individualExtras when either is positive | 1,000.00 to 1,200.00 |
| estimatedGroundPerPerson | (sharedTotal + lodgingCost) / people | 650.31 |

The sheet's "Budget left over" (shared only) is still computed but no longer has a card: the **Overall
surplus** or **Overall deficit** card (named by its sign, green or red, the amount unsigned beside the label)
is budgetLeftOver plus the lodging margin. The single-room add-on is shown per option and never folded
into a per-person total. The per-person budget and the to-bill figure stay single TYPED inputs: the
per-option table shows each option's computed reference beside them, flagged above or below.

**Lodging oracle** (the seeded rate plan's shape): price PER_PERSON $60 + $20 single, cost PER_ROOM $50 +
FIXED $12 "City tax"; nights 10, people 46, rooms 28, singles 10 → revenue 29,600.00, hotel cost 14,012.00,
margin 15,588.00, per-person price 600.00, per-person hotel cost 304.61, single add-on 200.00, total per-person
ground 650.31, to-bill
reference 1,000.00, overall 18,085.81. (The sheet's "Money to Huanita" cell, $32,600, includes something it
does not itemize; the inputs alone give $29,600, so the tests use the formulas, not that cell.)

## Cloning

**Clone budget from...** is offered while this trip's budget has no lines at all (`canClone`), so a clone never
overwrites anything. The menu (`cloneChoices`, looked up when the dialog opens, not on every render) lists the
other trips of the SAME organization, among the 400 most recent, whose budget the caller may read and that has
at least one line; another organization's budget is never offered or accepted (the tenancy rule). The clone
copies every typed line with fresh ids (percent links re-pointed at the copies), the per-person shared budget
and the basic ground budget. People and nights stay this trip's, and lodging lines are not copied: they point
at the source trip's own lodging options, and the growl says so.

## Pre-fills

A budget that has never been saved renders with `people` from the roster and `tripNights` from the trip's
dates (`LodgingPricing.nights`); the first save stores them. Typed values stick: the page shows the live
roster count and date nights beside the inputs with a **Use** button whenever they differ. A new lodging
line takes `people` from the budget and `nights` from the budget; choosing an option resets nights to the
option's default stay (else the trip dates).

## Privileges

No new privilege. Both gates live in `action/TripFinanceGate`, shared with the expense report so the two pages
can never disagree. Edit (`BudgetCommands.canEditBudget`): site admin, `tripMgr@trip`, `tripFinAdmin@trip`.
View (`canViewBudget`, `TripFinanceGate.canView`): an editor, `tripFinView@trip`, or `viewFinances` scoped to
the organization that owns the trip (`PrivilegeCommands.VIEW_FINANCES`; org-scoped since 2026-11, a global row
grants nothing: `docs/org-admin.md`, "Finance viewers"). Both answer false for an unknown trip or nobody signed
in. The Reports
tab and dashboard admit `tripMgr` and `tripFinAdmin` too, so a trip manager with no other role still reaches
the Budget card (`docs/reports.md`, "Admission").

## The page (`admin/reports/budget.xhtml`, private repo)

Reached from the Reports dashboard's **Budget** card (`toBudget`, its number is `budgetHeadline`: the overall
surplus, or "No budget yet"); `reportsDone` back, `toLodging` to the trip's Lodging tab, and a print view
(`?print=true`) that edits nothing. Sections: Clone budget from... (empty budgets only), warnings
(`bgMissing`), Inputs (people, trip nights, Per-person shared budget, Basic ground budget (shared + lodging)),
Shared Expenses (one table with a Category column), Lodging, Individual extras, Per person by lodging option,
Payees (with a Category column, totalled as "Payments During Trip"; a line paid before the trip wears a "paid
before trip" chip), Other Payments (also with Category), the estimated trip total and the estimated money to
collect, and the Summary last.

The Summary has three cards and a fourth on its own line: **Per-person shared budget** (the typed figure, the
estimated per-person shared cost under it), **Basic ground budget (shared + lodging)** (the typed figure, as a
range when a single add-on or per-person extras can raise it, the estimated shared + lodging hotel cost per
person under it), **Lodging revenue** (hotel cost under it, a rule, then the lodging margin in green or red),
and the **Overall surplus / deficit** card.

State follows `docs/page-state-and-identity.md`: `requestScope.bp = budget.budgetPage(tripId)` every request
and again after every write (`SessionScopePolicyIT` lists `budget.budgetPage` as domain-valued); only the
scalar forms (`inputsForm`, `lineForm`, `lodgingForm`) live in viewScope. Row commands carry the line id in an
`f:param`: `editLine` / `lineUp` / `lineDown` / `deleteLine` (`WEB-INF/budgetLineActions.xhtml`, shared by the
shared and individual tables), `editLodging` / `deleteLodging`, plus `addLine` (`kind`, `category`),
`addIndividual` and `addLodging`. Moves stay within the line's own group. The line dialog has NO Shared / Per
person choice (owner, 2026-12-19): each opener fixes the kind (the Add of a table opens a line of that table's
kind, Edit keeps the kind the line has) and the title says which, "Shared expense" or "Per-person extra". A
line of a two-part category that is a dollar amount offers **Two parts**: Shared trip costs and
Individual costs, with their sum shown as the Amount. In the Shared Expenses table such a line shows both parts
under its amount, and one that could be split and is not wears a "Not split" chip. The two dialogs show a refused save
INSIDE the dialog (`lineProblem`, `lodgingProblem`, the 2026-10-26 rule) and stay open through the lodging
pages' `keepOpen` idiom; Cancel clears the form.

## Categories (owner, 2026-12-23)

The categories a budget line and an expense line are filed under are the ORGANIZATION's, one list for both pages
and every trip of the organization (`Organization.spendCategories`, a list of `model/SpendCategory`: `id`, `name`,
an optional accounting `code`, `twoPart` with an optional `sharedPartId` and `ownPartId`, and `hidden`). Every read
goes through `model/SpendCategories`, a snapshot built once per page, PDF or API call
(`SpendCategoryCommands.of(trip)`); nothing caches it above the organization row.

- **Lines store the id**, never the name, so a rename renames every line. The ids of the categories that were fixed
  before organizations had their own are the old enum names (`TRANSPORTATION`, `GENERAL`, ...): no stored line was
  rewritten. An organization that never saved a list reads `SpendCategories.legacy()`: the old list, plus Airfare,
  with Scholarships and Leader expenses two-part as Lodging and Airfare; nothing is written until an admin saves.
  A new organization is created with `SpendCategories.newOrganization()` stored: Airfare, Lodging, Leader (two-part,
  Lodging and Airfare) and Misc.
- **`GENERAL` is the catch-all** ("Other", "Misc"): a line with no category, or one whose id the list does not know
  (a trip moved between organizations), reads as it. It can be renamed but never hidden or made two-part.
- **Names are shown exactly as typed, in every language** (owner, 2026-12-23): the old translated labels are gone,
  so a Spanish or Croatian reader now sees the English names of the old list until an admin renames them.
- **Never deleted, only hidden**: a hidden category leaves the menus, and the lines filed under it keep its name and
  code. A menu still offers it as the form's own value (a menu without its value posts its first option).
- **The expense report offers each part**: a two-part category is followed by "Leader : Airfare" and "Leader :
  Lodging" (menu value `LEADER:AIRFARE`), stored as `ExpenseLine.categoryPart`. The part chosen is kept, so a later
  change to the category's parts never re-files an expense. The row shows the accounting code under the category:
  the part's code, else the category's (owner, 2026-12-23), and the PDF prints it in the Category cell.
- **Editing** (`WEB-INF/categoryEditor.xhtml`, `#{spendCategories}`): "Edit categories" under the Category menu of the
  budget line dialog and of the expense dialog opens the list in place. Who may edit is who may record payments on the
  trip whose page it is (site admin, the trip's finance admins) or an admin of the trip's organization (owner,
  2026-12-23); the organization is always the trip's own. Save reads the row uncached, refuses a list whose categories
  someone else changed since it was opened (or opened for another organization), sets the list alone, and saves
  through `OrgCommands.saveAuthorized` (audited: "spending categories changed"). The editor sits in the two dialogs,
  so an org admin reaches it only on a trip whose budget or expense dialogs they may open (a trip role or a finance
  grant): the pages' own gates are unchanged. The owner accepted this on 2026-12-23 (no separate way in from the
  organization's settings).
- The REST APIs take `category` by id or by name, and the expense API also `category:part`.
- **The accounting code shows on the page and in the PDF only**: the expense report has no CSV export (the owner
  asked for one too, 2026-12-23; there was none to put it in, and the owner then decided that the page and the PDF
  are enough, 2026-12-23).
- **Rollback limit.** The build before this one read `category` as a closed enum. Once a line is saved under an id it
  never had (Airfare, Lodging, Postage or Meals on a budget line, or any category an admin added), that build
  cannot parse the trip's budget or expense report row and shows it as absent until the roll forward; and an
  organization it saves drops its stored list (lines under an added category then read as the catch-all). So this
  release is not safely rolled back once a new category is used: roll forward instead. The owner accepted this
  limit on 2026-12-23, in place of shipping a tolerant reader first.

## PDF

"Download PDF" on the page (`GET /reports/budget?trip=`, `web/TripMoneyPdfServlet`, the budget's view gate) and
`GET /api/budget/trips/{id}/pdf`: `action/BudgetPdf` draws the page's own `BudgetPage` in the page's order, with
long cells wrapped and table headings repeated on a new page (`action/PdfSheet`, shared with the expense report).
A split line prints its two parts after its amount, and an unsplit line of a two-part category prints
"(not split)" after its name, as the page's chip says (the expense report's PDF prints "(not split: counted in
full)" on its budget row).

## REST (`api/BudgetResource`, `application/vnd.trip.budget.v1+json`)

| Method | Path | Body / answer |
|---|---|---|
| GET | `budget/trips/{tripId}` | `{inputs, lines, lodging, summary}` (summary = the page's `BudgetPage`) |
| PUT | `budget/trips/{tripId}/inputs` | `{people, tripNights, perPersonBudget, toBill}` → `{ok:true}` |
| POST / PUT / DELETE | `budget/trips/{tripId}/lines[/{lineId}]` | `{kind, category, name, amount, perNight, note, payee, onSite, percent, percentOf, sharedTrip, individual}` → `{id}` (`percentOf` makes it a percent line; `onSite`, paid during the trip, defaults to true; `sharedTrip` and/or `individual` make a SCHOLARSHIP or LEADER line a split one whose amount is their sum, and are ignored on any other line) |
| POST / PUT / DELETE | `budget/trips/{tripId}/lodging[/{lineId}]` | `{offerId, nights, people, rooms, singles, payee, note, onSite}` → `{id}` |
| POST | `budget/trips/{tripId}/clone` | `{fromTripId}` → `{ok:true}`; 400 unless this budget is empty and the source is one this trip may clone |

Writes need the CSRF header (403) and the edit gate (403); a refusal is 400 `VALIDATION_FAILED` carrying the
bean's reason; an unknown trip is 404. Deleting a line that is already gone succeeds; deleting one a percent line
follows is refused.

## Tests

Unit (`trip/`): `TripBudgetTest`, `BudgetLineTest`, `BudgetLodgingLineTest` (normalization, builder parity, Jackson),
`BudgetMathTest` (both oracles, PER_ROOM shares, missing schedules, extras per basis, HALF_UP, nobody counted, payee
grouping and the bracketed fallback, on-site vs other items, percent chains and their refusals, the basic ground budget
ceiling and estimate), `BudgetDAOTest`, `BudgetCommandsTest` (gate matrix, pre-fills, `pickOffer`, the oracles on the
page rows, refusals, caps, moves, deletes, a deleted option, percent lines, off-site lines, and cloning within one
organization only), `BudgetResourceTest`, plus cases in `AuditCommandsTest`, `TripDeleteCommandsTest`,
`ModelSerializationTest`, `SerializationCompatibilityTest` and `ApiSurfaceTest`.

Browser (`medjugorje/webtest`): `TripBudgetPwIT` (both oracles rendered in the new summary, the print view,
a percent line set in the dialog and following its base, a line paid before the trip under Other Payments, the clone
dialog, pre-fills and Use,
the lodging dialog's fields per option, a plan-linked option, a cost-less option's warning, line dialog and
row commands by identity, negative figures, the gate matrix), with the Budget card and page added to
`ReportsDashboardPwIT`, `AdminReportsPwIT` and `AuthGatePwIT`.

## Out of scope

Currencies other than USD, several budgets per trip, snapshotting prices. Actuals are the trip's expense report
([expense-report.md](expense-report.md)), which shows every budget line's spent and remaining amounts.
