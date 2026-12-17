# The Store -- read before touching a store's catalog, cart, checkout, orders, refunds, tax or reports

An organization can sell its own goods (trip gear, gifts, books) to its members and visitors: a catalog with
pictures and variants, a cart, checkout through the organization's own payment processor, sales tax, orders that
show on the buyer's balance with that organization, and staff pages for products, orders, settings and reports.
Landed 2026-12. This doc is the design in brief with the owner's decisions and their reasons, then the tables, the
models, the pure logic with its three plug-in seams, and each bean's public methods as the pages (in the private
pages repo) and the REST resources call them. Adding a method is free; renaming one breaks a page bound to it.

Read `payments.md` and `org-admin.md` first: the store rides the existing payment pipeline and the existing
org-scoped privileges. The rules an edit must not break are `.claude/rules/store.md`.

## Design in brief

The legal reasons below are the owner's reading when the store was designed (2026-12), to be confirmed with
counsel. They are recorded because they are WHY the code has this shape, not as advice.

- **The organization is the seller.** The platform provides software and is never a party to a sale. Every order,
  mail and page says "Sold by {organization}" with the seller's address and contact, and a store cannot open
  without an address.
- **One organization per page and per API call.** Every table is partitioned by `orgId`, every read is keyed by
  it, and nothing lists, sums or mixes across organizations: no cross-organization catalog, search, chooser, cart
  or count. Organization is the tenancy boundary everywhere (`org-admin.md`); the store has a second reason: a
  catalog or a cart that spans sellers is what makes a platform a marketplace facilitator, which would owe the
  sales tax itself and the seller checks that come with it. Two reads look past one organization, and neither
  shows one organization's data beside another's: the `by-buyer` index reads one person's own orders (the bean
  above it still answers one organization at a time), and `StoreAccess.soleOpenOrgId` asks each organization the
  host reaches whether its store is open, to answer ONE organization id or none.
- **Off by default; opted in per organization by a site administrator, outside the allow-list** (owner decision
  2026-12-09). `Organization.grantablePrivileges` reads null as "everything", so a store privilege inside the
  allow-list would have handed the store to every organization whose list was never set. The store is therefore
  ONE separate switch (`Organization.optInFeatures`), and the two store privileges follow it alone. See "Access".
- **Sign in to pay** (owner decision). Anyone browses and fills a cart; paying takes an account. The platform has
  no anonymous payer, and a `Person` comes into being through exactly five paths (`CLAUDE.md`): guest checkout
  would be a sixth. The cart is a cookie so that it survives sign-in and sign-up. Buying does not make the buyer a
  member of the organization; the order snapshots the buyer's name and email for the staff.
- **The organization absorbs the processing fee.** A store payment is always `FeesPaidBy.ORGANIZATION` with no
  donation line: the price shown is the price charged. A fee added at the payment step is a surprise fee
  (California's SB 478, the surcharge bans of several states, the card networks' debit rule), so payer-pays is
  not offered in the store at all. It also makes the charge equal the quote's total to the cent, which is what
  the capture's gross check compares.
- **Trip-specific means visibility and reporting, nothing more** (owner decision). A product names trips
  (`tripIds`): it can be limited to those trips' travelers (`TRAVELERS`), is badged as trip gear, and feeds the
  sales-by-trip report. Its money stays OFF the trip's books: an order's ledger rows carry the organization and
  `Transaction.storeOrderId` and never a trip, because a trip-bound row would put merchandise into
  `TripFinanceGate.onBooks`, the Trip Contacts balances and the trip payments report.
- **Tax is computed here, by a rate per pickup location.** A sale handed over in person is taxed where it is
  handed over, so with pickup only, one rate per pickup location is the correct model, and the store admin enters
  it. Not Stripe Tax: it charges the organization per order, answers only for the states the organization
  registered in, and exists only for Stripe, while the store must also run for a PayPal organization and the
  local fake processor; and no free, reliable, permissively licensed source of US rates exists. Nothing assumes a
  nonprofit is exempt: "collects sales tax" is a store switch, each product has a tax category, and the
  organization's accountant decides. **A rate is whole parts per million** of the taxable amount (`ratePpm`: 82500
  = 8.25%, 83750 = 8.375%, 63125 = 6.3125%), so a percent with up to four decimals is exact; `store/TaxRates` is
  the one conversion and the one "rate as percent text". Tax is its own line everywhere, every order line
  snapshots its category, rate, taxable and exempt amount, and a stored order's tax is never computed again.
- **Pay-first, on the existing `Payment` pipeline.** The order rides its payment as a `PendingOrder`
  (`Payment.order`), as a priced checkout's party does (`checkout.md`), and nothing is an order until the payment
  is RECORDED: the one completion path every payment has writes it, so the return page, Stripe's webhook and an
  admin's Finish complete an order the same way. Not Stripe Checkout Sessions or Stripe's own catalog: that would
  be a second payment pipeline, for Stripe only, that the apps' payment sheet cannot drive.
- **Pickup only, US dollars, card or bank through the organization's own processor.** Shipping, tracked
  inventory and a tax service are later modules behind the seams below ("Not built yet").
- **One price.** `StoreQuotes.quote` is the only code that prices a cart, and `StoreCartCommands.priced` is its
  only caller: the rule around it (the sole pickup location, the closed-store problem) is written there once.
  The cart page, both REST quotes and checkout all go through it; checkout snapshots its answer into the pending
  order and nothing recomputes afterwards.
- **Money is `long` cents**, rounded half up once, at the order level.
- **No JVM lock and no `CompletableFuture`**: conditional puts only, blocking calls on virtual threads (two tasks
  run during a deploy). The one `synchronized` in the store guards the product editor's heap map of drafts
  (`StoreProductDrafts`), never a stored row. Orders are never deleted.

## Access: privileges and gates

`StoreAccess` (`#{storeAccess}`) is the one place every page, bean and resource asks. Four separate facts:

| Fact | Meaning | Asked by |
|---|---|---|
| available | a SITE administrator turned the store on: `Organization.optInFeatures` holds `store` | page 404s, the Store card on the org hub, the People page chips |
| open | available AND `StoreSettings.enabled` AND an enabled processor config resolves | the menu row, the storefront, checkout (re-checked at use) |
| can manage store | available AND (site administrator or `storeAdmin@org`) | settings, tax, policies, orders, reports |
| can manage items | can manage store, or available AND `storeItems@org` | products and pictures |

The two privileges are org-scoped (`PrivilegeCommands.STORE_ADMIN`, `STORE_ITEMS`): `storeAdmin@org` (Store
Admin) runs the store (the open switch, settings, tax, policies, orders, refunds, reports) and implies the items;
`storeItems@org` (Store Items) edits products and their pictures only.

Rules that follow, each decided here and not to be re-derived elsewhere:

- Availability has **no site-admin bypass**. It is a fact about the organization: nobody manages, sees or
  buys from a store that is not available. A site administrator manages any AVAILABLE store.
- Every answer for a null, blank or unknown organization is "no".
- The organization's own admins are NOT implied store admins. They grant themselves the privilege.
- `storeAdmin` and `storeItems` are in `PrivilegeCommands.ORG_SCOPED_BASES` and in `OPT_IN_BASES` (derived from
  `Organization`'s map of each opt-in base to its feature). An opt-in base is OUTSIDE the allow-list
  (`Organization.grantablePrivileges`): `Organization.mayGrant(base)` answers `hasFeature("store")` for both,
  whatever the allow-list says. `allGrantableBases()`, the allow-list checkboxes and `setGrantablePrivileges`
  exclude them; the People page's "Add privilege" list and `SitePageCommands`' "who may see this page" choices
  include them exactly when `mayGrant` (a page already restricted to one keeps that choice listed). A site
  administrator cannot grant one to an organization whose store is off either. A chip already HELD always shows
  and stays removable (`heldOrgPrivs` and `revokeOrgPrivilege` are deliberately not allow-list-checked).
- `optInFeatures` has ONE writer: `StoreAccess.setStoreAvailable(orgId, on)`, site administrators only, one
  field on a fresh read, audited as an `ORGANIZATION` change. `OrgCommands.saveAuthorized` (the door of every
  edited-copy save, `OrgSaveScope` included) copies the stored value over whatever the edited copy holds.
  Every other writer saves a row it just read. The local-only rehearsal seed (`migrate/ImportSnapshot.seed`)
  writes a production snapshot as it was read, the field included.
- Turning the store off closes it at once. Orders, ledger rows and grants stay; the grants are inert:
  `canManageStore` and `canManageItems` answer false, and the privilege rows vanish from the org's Privileges
  tab. Two generic consumers still see an inert grant, by decision: `canViewOrgHub` opens the hub for its holder
  (the hub then shows no Store card), and `PrivilegeSummaries` names it on the person's summary.
- A sandbox dry run of checkout is for `canManageStore` or the organization's `paymentsAdmin`, and only of an
  available store (`StoreCheckoutCommands.isSandboxAllowed`). `viewFinances` does not read the store's reports:
  every report asks `canManageStore`.

## Tables

Names are code constants in `StoreDAO` (no environment variable). All three are registered in
`InMemoryPersistence.TABLES`. CDK declares them in the private repo; a new table needs PITR enabled.

| Table | PK | SK | Row | Cache |
|---|---|---|---|---|
| `store_settings` | `orgId` | none | one `StoreSettings` | `PointCache`, misses cached |
| `store_products` | `orgId` | `productId` | one `StoreProduct`, variants and picture list inline | per-org `PartitionCache` |
| `store_orders` | `orgId` | `orderId` | one `StoreOrder` | none: the read by key is strongly consistent, the queries are not |

- `store_orders` has the sparse GSI `by-buyer` (PK `buyerId`, SK `orderId`).
- `orderId` is `{yyyyMMddHHmmss UTC}-{paymentId}`, so a partition sorts by time and a date range is one
  `BETWEEN` on the sort key. `orderNumber` is what people read: `MMdd-XXXX` (the store zone's date and four
  characters derived from the payment id), unique enough to find an order by, never a key.
- Settings and products are versioned conditional puts (`version`; a lost race throws
  `ConditionalCheckFailedException` and the row's version is put back). An order is CREATED once
  (`attribute_not_exists`, answering false when it exists, which is how a second finalize knows it lost) and then
  updated by versioned puts. Orders are never deleted: no DAO method deletes one, and the production role is granted
  no `DeleteItem` on the table (declared in the private repo).
- Ids of products, variants and pickup locations are `StoreIds.newId()`: 10 characters of Crockford base32,
  unique within the organization.
- `CacheKeys.STORE_SETTINGS_PREFIX`, `STORE_PRODUCT_PREFIX`; `DAO.CacheScope.STORE` clears both.

`DAO` facade (every read takes `Cached`; orders take none because they are never cached):
`getStoreSettings(orgId, cached)`, `saveStoreSettings(row)`, `getStoreProducts(orgId, cached)`,
`getStoreProduct(orgId, productId, cached)`, `saveStoreProduct(row)`, `deleteStoreProduct(orgId, productId)`,
`createStoreOrder(order)`, `getStoreOrder(orgId, orderId)`, `saveStoreOrder(order)`,
`queryStoreOrders(orgId, fromInclusive, toExclusive)` (UTC `LocalDateTime`s, either may be null),
`queryStoreOrdersPage(orgId, from, to, beforeOrderId, limit)` (newest first; `StoreDAO.MAX_PAGE` at most),
`getStoreOrdersOfBuyer(personId)` (ALL organizations: filter by `orgId` before showing anything).

## Models (`model/store/`)

All `Serializable` with a pinned `serialVersionUID = 1L`, a Jackson creator that normalizes (null lists become
empty, null enums their default), a builder on that same creator (so a field the builder was never handed gets
the creator's default, not a zero; `TaxLevel` and `OrderRefund` have the creator alone) and a golden file in
`trip/src/test/resources/serialized/`. Derived getters are `@JsonIgnore`. Times are `LocalDateTime`: UTC for
stamps (`created`, `createdAt`, `updated`), the STORE's zone for the order window.

**`StoreSettings`**: `orgId`, `enabled`, `name`, `introHtml`, `timeZone` (default `America/New_York`),
`categories`, `collectsTax`, `taxMode` (`NONE`, `MANUAL`), `inventoryMode` (`NONE`), `fulfillmentMode`
(`PICKUP`), `pickupLocations`, `processorConfigId` (override; else the organization's payment default),
`notifyEmails`, `accounts` (`StoreAccounts`), `updatedBy`, `updated`, `version`. Helpers: `blank(orgId)`,
`zone()`, `taxModeInForce()` (`NONE` unless `collectsTax`), `pickup(id)`, `getOpenPickups()` (not retired).
Three more are setter-populated like `Payment.checkout` (NOT in the creator or the builder: set them after
`build()`): `sellerAddress` (the seller's postal address as printed, lines separated by newlines, at most 300
characters), `sellerEmail` and `sellerPhone` (both optional). Trimmed by their setters; blank is none.

**`PickupLocation`**: `id`, `name`, `address`, `instructions`, `jurisdictionLabel`, `ratePpm` (parts per
million: 82500 = 8.25%, 83750 = 8.375%), `levels` (`TaxLevel(label, ppm)`, an optional breakdown for the tax
report), `taxableOverrides` (`TaxCategory` to Boolean; absent = the category's default), `retired`.
`taxes(category)` answers the rule.

**`StoreAccounts`**: the QuickBooks account names of the export: `clearing` ("Payment Processor Clearing"),
`sales` ("Merchandise Sales"), `salesTaxPayable` ("Sales Tax Payable"), `refunds` ("Sales Refunds").

**`StoreProduct`**: `orgId`, `productId`, `title`, `subtitle`, `descriptionHtml` (cleaned by the writer), `pictures`
(`TripPicture`, at most `MAX_PICTURES` = 8), `status` (`DRAFT`, `ACTIVE`, `ARCHIVED`), `kind` (`PHYSICAL`, `SERVICE`,
`DIGITAL` reserved), `category`, `tags`, `taxCategory` (`GENERAL`, `CLOTHING`, `BOOK`, `FOOD`, `DIGITAL`,
`SERVICE_ADMISSION`, `NON_TAXABLE`), `options` (at most 3), `variants` (at most 200), `availableFrom`,
`availableUntil`, `minPerOrder` (at least 1), `maxPerOrder` (0 = no limit of its own; a cart line still stops at 99),
`featured`, `sortOrder`, `slug`, `pickupNote`, `finalSale`, `tripIds`, `visibility` (`EVERYONE`, `SIGNED_IN`,
`TRAVELERS`), `firstActiveAt` (set the first time it goes ACTIVE, never cleared), `createdBy`, `created`, `updated`,
`version`. Helpers: `variant(id)`, `getActiveVariants()`, `getFromCents()` (lowest active price), `isTripGear()`,
`getCover()`, `isDeletable()` (DRAFT and never active; anything once sold from is archived, not deleted).

**`ProductOption`**: `name`, `values`, `swatches` (value to CSS color), `swatchOf(value)`.

**`StoreVariant`**: `variantId`, `optionValues` (one per option, in option order), `priceCents`,
`compareAtCents` (nullable), `sku`, `barcode`, `weightGrams`, `lengthMm`, `widthMm`, `heightMm`,
`pictureIndex` (all nullable; the size fields are collected now for a later shipping module), `active` (true
when absent). Helpers: `isOnSale()`, `getOptionLabel()` ("M / Navy").

**`OrderLine`** (a snapshot; nothing on it is read back from the catalog): `productId`, `variantId`, `title`,
`options` (option name to value), `sku`, `category`, `unitCents`, `quantity`, `taxCategory`, `taxableCents`,
`exemptCents`, `exemptReason` (a stable code from `TaxResult`, not a sentence), `ratePpm`, `taxCents`,
`finalSale`, `tripIds`, `pickupNote`, `pictureKey`. Helpers: `getLineCents()`, `getOptionLabel()`.

**`PickupSnapshot`**: `locationId`, `name`, `address`, `instructions`, `jurisdictionLabel`, `ratePpm`,
`levels`; `PickupSnapshot.of(location)`.

**`OrderAcceptance`**: `termsDocId`, `termsVersion`, `termsSha256`, `refundDocId`, `refundVersion`,
`refundSha256`, `acceptedAt`, `ip`, `userAgent`.

**`PendingOrder`** (rides the payment: `Payment.getOrder()`, `Payment.hasOrder()`): `orderId`, `orderNumber`,
`lines`, `pickup`, `subtotalCents`, `taxCents`, `totalCents`, `taxMode`, `acceptance`, `createdAt`,
`finalizedAt`. `getItemCount()`.

**`StoreOrder`**: everything on `PendingOrder` except `finalizedAt`, plus `paymentId`, `orgId`, `buyerId`,
`buyerName`, `buyerEmail`, `sellerName`, `sellerAddress`, `sellerEmail` (snapshots: what the buyer was shown, kept
when the settings change), `status` (`NEW`, `READY_FOR_PICKUP`, `PICKED_UP`, `CANCELLED`, `PARTIALLY_REFUNDED`,
`REFUNDED`; nothing writes `CANCELLED` today, since an order exists only once it is paid), `readyAt`,
`pickedUpAt`, `pickedUpBy`, `refundedCents`, `refundedTaxCents`, `version`. Helpers: `getItemCount()`,
`getNetCents()`, `isPickedUp()`. `refunds` is a list of **`OrderRefund`**`(at, cents, taxCents)`: WHEN each part
of the two cumulative refund figures was given back, UTC. It is setter-populated like `Payment.checkout`, absent
from the row when empty, never null from the getter. Whoever changes `refundedCents` / `refundedTaxCents` calls
`order.addRefund(nowUtc, cents, taxCents)` with the same two differences, new figure less old (negative when a
refund is reversed), so the entries always add up to the cumulative figures. The reports date a refund by it.

Existing models: `Payment.order` (setter-populated like `checkout`; it is `hasOrder()`, never `isOrder()`,
which Jackson and EL would read as a property), `Transaction.storeOrderId` (nullable; set by the setter, so a
copy made through a `Transaction` constructor DROPS it: copy with the setter), `Organization.optInFeatures`
(never null from the getter, absent from the row when empty), `Organization.FEATURE_STORE`, `hasFeature`,
`isOptInBase`.

Enum labels: `getLabel()` on `ProductStatus`, `ProductKind`, `TaxCategory`, `ProductVisibility` and
`OrderStatus` reads `labels.enum.{Enum}.{CONSTANT}` (underscores left out) through `EnumLabels`.
`OrderStatus.CANCELLED` is the one exception, written out as its own whole key
(`labels.enum.OrderStatus.CANCELED`): the constant keeps the spelling `Payment.Status` stores and the pages
compare with, a bundle key is US English.

## Pure logic and plug-in seams (`org.paulsens.trip.store`)

No DAO, no request, no bean: everything here is golden-testable. (It is not under `model/` because
`ModelSerializationTest` requires every class there to be `Serializable`.)

| Type | What it is |
|---|---|
| `StoreIds` | `newId()`, `isId`, `orderId(createdAtUtc, paymentId)`, `orderNumber(createdAtUtc, zone, paymentId)` |
| `StorePaths` | the store pages' addresses, each naming its organization (`org=`; the two admin pages `orgId=`) |
| `CartLine(variantId, qty)` | one cart line |
| `CartCodec` | `cookieName(orgId)`, `parse(text)`, `format(lines)`, `normalize(lines)` |
| `Viewer(personId, tripIds)` | who is looking; `maySee(product)` is THE visibility rule |
| `Quote`, `QuoteLine`, `QuoteProblem`, `QuoteNotice` | the quote's shape |
| `StoreQuotes.quote(settings, products, lines, pickupId, viewer, now)` | THE price |
| `TaxRates` | a rate in parts per million: `percent(ppm)`, `percentText(ppm)` ("8.375"), `ppm(percent)`, `MAX_PPM` (25%) |
| `TaxCalculator`, `TaxInput`, `TaxResult`, `TaxDestination` | the tax seam |
| `NoTax` | collects nothing |
| `ManualTax` | the pickup location's rate; `orderTaxCents`, `levelTaxes` |
| `InventoryModule`, `NoInventory` | the stock seam; `NoInventory` always has stock |
| `FulfillmentModule`, `FulfillmentOption`, `PickupFulfillment` | the delivery seam |
| `StoreModules.tax/inventory/fulfillment(settings)` | the one switch from a mode to its module |
| `StoreReports` | the reports' fold over `List<StoreOrder>` (under `StoreReportCommands` below) |

### Plug-in seams and their call sites

Tax, stock and delivery are each an interface, chosen by a mode on `StoreSettings` (`taxMode`, `inventoryMode`,
`fulfillmentMode`) through `StoreModules`. Each hook is called from ONE method (`release` from the two that give
stock back):

| Hook | Called from |
|---|---|
| `StoreQuotes.quote` | `StoreCartCommands.priced` (the cart, both REST quotes, checkout's start) |
| `TaxCalculator.compute`, `InventoryModule.availability`, `FulfillmentModule.options` | `StoreQuotes.quote` |
| `InventoryModule.reserve` | `StoreCheckoutCommands.startOutcome`, before the processor order is created (a sandbox run holds nothing) |
| `InventoryModule.commit` | `StoreOrders.finalizeOrderAs` (tolerates an expired or released reservation) |
| `InventoryModule.release` | `StoreOrders.released` (a given-up payment) and `StoreOrders.refundedAs` (a full refund) |

The inventory contract (`InventoryModule` javadoc has it whole): every call names the order id, which is decided
before the payment starts, and a second `reserve`, `commit` or `release` of one order id changes nothing, because
the return page, the webhook and an admin's Finish may each finalize the same order on different servers at once.
A reservation carries its own expiry (`StoreCheckoutCommands.RESERVATION`, 60 minutes), because an abandoned
`CREATED` payment never changes state and nothing would ever release it. `commit` never refuses a paid order: it
commits what it can and answers false, which `finalizeOrderAs` audits for staff as a failed `STORE` event.

### Adding a module

1. Add the constant to its enum in `model/store/` (`TaxMode`, `InventoryMode` or `FulfillmentMode`) and write the
   implementation in `org.paulsens.trip.store`: `TaxCalculator.compute(TaxInput)`, `InventoryModule`'s four
   methods, or `FulfillmentModule.options(cart, settings)`.
2. Add its case to the matching switch in `StoreModules`. The switches have no `default`, so the compiler names
   the place. Add NO second call site: the table above is the whole wiring.
3. Give the settings a way to choose it. Today nothing writes `inventoryMode` or `fulfillmentMode`, and
   `StoreSettingsCommands.setCollectsTax` writes `MANUAL` or `NONE` and nothing else.
4. A **stock** module keeps its own rows and gets its correctness from conditional writes on them, idempotent by
   order id, never from a lock. A full refund's `release` runs only in the refund pass whose order save lands.
5. A **shipping** module is a second `FulfillmentMode` whose options carry a cost and a `TaxDestination` (the
   buyer's address resolved to a jurisdiction), which is the input `TaxCalculator` already takes. Three places
   still assume pickup and change with it: `StoreQuotes.quote` does not add an option's `costCents` to the total,
   `StoreCartCommands.priced` names the sole option from `StoreSettings.getOpenPickups()`, and
   `StoreCheckoutCommands.startOutcome` refuses a quote with no `pickup()`.
6. A **tax** calculator that asks a service must fail closed (an exception, never a silent zero). `quote` has no
   problem code and no catch for that yet: add both with the calculator.
7. Golden-test it (the package is pure), and put its sentences in all three languages.

### The quote

The quote in one paragraph (`StoreQuotes` javadoc has the whole rule): each cart line resolves to a product and
variant of THIS organization, is checked (known, ACTIVE, variant active, visible to the viewer, inside its
order window in the store's zone, min and max per order, stock), priced at the variant's current price, and
taxed at the chosen pickup location. A line with a problem stays in the quote with `problems()` and counts for
nothing; `payable()` is true only with lines, no problem anywhere and a final tax. `taxKnown()` is false while
the store collects tax and no pickup location is chosen. The pure function cannot know whether the store is
OPEN (that takes the organization and a processor): `StoreCartCommands.priced` adds `STORE_CLOSED` through
`Quote.withProblem` for a store that is not open, and names the pickup location itself when the store has
exactly one open. That is the ONE place either rule is written (see "One pricing rule" under `StoreCartCommands`).

The rules in detail (each is in its class's javadoc too):

- **The cart text is hostile input.** `CartCodec.parse` looks at no more than `MAX_TEXT` (1024) characters and
  never throws. A whole value that is too long, blank or of another version is an empty cart; a piece that is
  not `id:quantity`, has an id outside `StoreIds.isId`, or a quantity that is not a whole number of at least 1
  is dropped (a 0 is NOT raised to 1); a quantity over 99 is clamped to 99; duplicates merge, capped at 99; the
  thirty-first line is dropped. `format` writes letters, digits, `|` and `:` only. `normalize(lines)` is the
  same rule for lines that never were text, and `quote` runs every cart through it.
- **A line the viewer may not be shown is WITHHELD.** For `NOT_VISIBLE`, and for `NOT_FOR_SALE` on a DRAFT,
  the `QuoteLine` has no product and no variant and its amounts are 0, exactly like `UNKNOWN_ITEM`: the
  anonymous REST quote answers any variant id a caller sends, and must not name a hidden product. So
  `known()` means "this line shows its product". An ARCHIVED product the viewer may see keeps its title.
- **Checks, in order**: unknown; not visible; not ACTIVE; then variant off and the order window (both may
  stand together); stock only for a line with no problem so far; then minimum and maximum, held against the
  product's quantity over ALL its variants, counting and flagging only lines that could otherwise be bought.
  A window is open from `availableFrom` and closed from `availableUntil` on. `closesAt` is the earliest
  `availableUntil` among the buyable lines.
- **Notices**: `ORDER_BY` (detail: the closing time as ISO text) while the product's closing time has not passed (so
  also beside `NOT_OPEN_YET`), `FINAL_SALE`, `TRIP_GEAR`, `PICKUP_NOTE` (detail: the note itself, the organization's
  words), `LOW_STOCK` (detail: how many) when a stock module reports 5 or fewer.
- **Tax** (`ManualTax`): a line is taxed when its category is not `NON_TAXABLE` and the pickup location taxes the
  category; a location's override cannot make `NON_TAXABLE` taxable. The exempt reasons are `TaxResult.NOT_COLLECTED`
  (the store collects none: `NoTax`), `NO_DESTINATION`, `CATEGORY_EXEMPT` and `NON_TAXABLE`. The order's tax is
  `taxable cents x ratePpm / 1,000,000`, rounded half up once ($100.00 at 83750 is 837.5 cents, so $8.38), and
  allocated to the lines by largest remainder (ties to the earlier line: three $0.33 lines at 82500 owe 8 cents,
  allocated 3, 3, 2). When the location's `levels` add up to its `ratePpm`, the same tax is allocated to the levels
  the same way: `TaxResult.levels()` and `Quote.taxLevels()`; `ManualTax.levelTaxes(taxableCents, ratePpm, levels)` is
  that allocation on its own (the reports never call it: they divide a tax they SUMMED, with `StoreReports`' own
  allocation). Levels that do not add up are ignored. All `long` arithmetic: a $1,000,000.00 order at the highest rate
  the settings accept (25%) multiplies to 2.5e13, and at any `int` rate to at most 2.2e17, against 9.2e18.
- **Showing a rate** is `TaxRates.percentText(ratePpm)` everywhere ("8.25", "8.375", "10": no trailing zeros, a dot in
  every language, no sign), handed to bundle text as an argument (`mail.store.taxLine` carries the "%"); the two
  English record texts, the ledger Bill's description and the settings audit line, append the "%" in Java. Pages call
  `#{store.ratePercent(ratePpm)}` or a report row's `ratePercent()`; nobody divides a rate.
- **A store that collects no tax is `payable()` with no pickup named** (its tax is final wherever it is handed
  over), so `quote.pickup()` may be null on a payable quote of a store with several locations. Whoever starts
  a payment requires the pickup location itself.
- The total is goods plus tax: a `FulfillmentOption`'s cost is 0 for a pickup and is not added. A calculator
  that can fail (a tax service) needs a problem code and a catch in `quote`; neither exists yet.

## The cart

One cookie per organization, read by the server, no session and no table: `trip_cart_{orgId}` =
`v1|variantId:qty|...`, at most 30 lines, quantity 1 to 99. HttpOnly, `SameSite=Lax`, `Secure` on https and always
outside local mode (`SecureCookies.flagFor`), 30 days, no `Domain`. (`Strict` would drop it on the processor's
return.) The organization is in the cookie's NAME: a cart is always ONE organization's. `StoreCartCookies` (static,
`action/`) is its ONE reader and writer:

```java
static String text(String orgId)                 // this request's write, else the cookie; null for none
static List<CartLine> lines(String orgId)        // CartCodec.parse(text(orgId))
static boolean write(String orgId, String text)  // blank deletes; false outside a page request
static boolean store(String orgId, List<CartLine> lines)
static boolean clear(String orgId)
```

- NEVER written on an anonymous GET (the deploy's green check fails on a `Set-Cookie` answered to one), and never
  while a page renders. Stale lines are shown with a notice and removed by a command. The ONE sanctioned write on
  a GET is the signed-in checkout return page putting a given-up payment's cart back (`storeCheckout.complete`, or
  `storeCheckout.cancel` on the processor's cancel address, from `initPage`, before the response commits; `write`
  answers false once it has). `write` does not look at the HTTP method: the rule is its callers', and its callers
  are the cart's own commands and checkout, nobody else.
- What a command wrote is what the rest of its request reads.
- Tampering is harmless: the server re-prices every line.
- Checkout clears it when the payment starts (the pending order on the payment is then the record) and puts it
  back from `payment.getOrder().getLines()` when the buyer cancels or the payment fails, unless the buyer has a
  cart again already (a newer cart is never overwritten). A SANDBOX start does not clear it: a dry run writes no
  order, so the tester's real cart is still to be bought. A REST client keeps its own cart: outside a page
  request every write answers false.

## Bean contract

All are `@Named @ApplicationScoped` in `org.paulsens.trip.action`, keep nothing per user, and resolve the caller
through a `Supplier<Caller>` (`Caller::bound` by default; the REST resources and tests hand in their own). Rules
for every method below:

- **EL**: no two public methods of a bean share a name and an arity; no method is named after an EL operator
  or keyword (`empty`, `not`, `and`, `or`, `div`, `mod`, `eq`, `ne`, `lt`, `gt`, `le`, `ge`, `true`, `false`,
  `null`, `instanceof`); a record's components are called as METHODS from EL (`#{line.variantId()}`,
  `#{quote.totalCents()}`); a `get*` never returns null.
- **Ids in, objects out**: commands take ids and scalars (the `f:param` values baked in at render) and never a
  row position. Lists and objects are resolved per request and belong in `requestScope`
  (`docs/page-state-and-identity.md`).
- **Refusals**: a command answers `false` (or null) after saying why through `PageFeedback`, and says nothing on
  success unless its section says otherwise: the page says its own "Saved". A read for a caller who may not see
  it answers null or an empty list, never somebody else's data.
- **Every method that reads or writes a row starts from `orgId`** and re-checks its gate (`storeAccess`); a row
  is read by `(orgId, id)`, so an id from another organization finds nothing. Helpers that only word a label or
  list an enum's names (`statusChoices`, `reportNames`, `periodLabel`, ...) ask no gate.

### `StoreAccess` (`#{storeAccess}`)

```java
boolean isAvailable(String orgId)
boolean isOpen(String orgId)                       // kept for the request
boolean canManageStore(String orgId)
boolean canManageItems(String orgId)
boolean setStoreAvailable(String orgId, boolean on)   // site administrators only
StoreSettings settingsOf(String orgId)             // cached; blank settings when none; never null
PaymentProcessorConfig processorConfig(String orgId)  // the enabled config an order is paid through, or null
String orgIdFor(String paramOrg)                   // THE organization of a store page, or null (answer 404)
String soleOpenOrgId()                             // the one open store this host reaches, or null
Viewer viewer(String orgId)                        // the caller as this organization's products see them
void settingsChanged(String orgId)                 // Java-only: forget this request's isOpen after a write
```

`StoreSettingsCommands` calls `settingsChanged(orgId)` after every save, and `setStoreAvailable` calls it itself,
or the page drawn by that same request would still show the old answer (it forgets the request's `isOpen` and
`soleOpenOrgId`). The organization's processor-config and payment-default saves in `OrgCommands` do NOT call it,
so the page drawn by one of those requests can show the store's old open state once.

`orgIdFor`: on an organization's own site, that organization (the parameter is ignored); elsewhere the named
organization when the host reaches it; with no parameter, `soleOpenOrgId()`. The answer is an organization whose
store is AVAILABLE; a page then shows its "closed" panel when `!isOpen`.

The top bar's cart: on an org site its own organization on every page; on any other host the store page's
organization (`orgIdFor(param.org)` on `/store/` views), else `soleOpenOrgId()`.

### `StoreCatalog` (`#{store}`): the storefront's reads

```java
String orgIdFor(String paramOrg)                   // delegates to storeAccess.orgIdFor
StoreSettings settings(String orgId)               // delegates to storeAccess.settingsOf
String storeName(String orgId)                     // the settings' name, else the organization's; never null
String sellerName(String orgId)                    // the organization's name ("Sold by ...")
List<String> categories(String orgId)              // settings order, only those with a product this viewer sees
List<StoreProduct> catalog(String orgId, String category)  // blank category = all
StoreProduct product(String orgId, String productId)       // null: unknown, not ACTIVE, or not visible
StoreVariant variantFor(StoreProduct product, String variantId)
StoreVariant variantWith(StoreProduct product, StoreVariant selected, int optionIndex, String value)
String windowState(StoreProduct product)           // "OPEN", "NOT_YET" or "CLOSED", in the store's zone
WaiverVersion policy(String orgId, String kind)    // kind "STORE_TERMS" or "STORE_REFUND"; null when unpublished
boolean hasPolicies(String orgId)                  // both are published
String money(long cents)                           // MoneyMath.formatCents: "$1,234.56"
String storeUrl(String orgId)                      // StorePaths.index
String categoryUrl(String orgId, String category)
String productUrl(StoreProduct product)
String variantUrl(StoreProduct product, String variantId)
String cartUrl(String orgId)
String checkoutUrl(String orgId)
String ordersUrl(String orgId)
String orderUrl(String orgId, String orderId)
String policyUrl(String orgId)
// read helpers the storefront draws with
String introHtml(String orgId)                     // the intro, cleaned again on the way out; "" for none
String descriptionHtml(StoreProduct product)       // the same for a description (escape="false" outputs)
StoreProduct featured(String orgId)                // first featured product seen whose window is OPEN; or null
List<StoreProduct> tripGear(String orgId)          // products tied to a trip THIS viewer travels on
long priceLabelCents(StoreProduct product)         // lowest price among the variants on sale
boolean hasPriceRange(StoreProduct product)        // those prices differ: the card says "From"
boolean isOnSale(StoreProduct product)             // the cheapest variant has a "was" price above its price
long compareAtCents(StoreProduct product)          // that "was" price; 0 for none (ask isOnSale first)
String closesLabel(StoreProduct product)           // "Mar 1" in the reader's language; null with no closing time
String opensLabel(StoreProduct product)            // the same for availableFrom; null for none
Integer daysLeft(StoreProduct product)             // calendar days to closing in the store's zone; null: none/closed
List<String> badges(StoreProduct product)          // "SALE", "ORDER_BY", "TRIP_GEAR", "FINAL_SALE", in card order
List<String> optionValues(StoreProduct product, int optionIndex)
boolean isSelected(StoreVariant selected, int optionIndex, String value)
boolean isOptionAvailable(StoreProduct product, StoreVariant selected, int optionIndex, String value)
String swatch(StoreProduct product, int optionIndex, String value)   // "#1f2a44", or "" for a text pill
TripPicture pictureFor(StoreProduct product, StoreVariant variant)   // the variant's picture, else the cover
String policyHtml(String orgId, String kind)       // policy(...)'s text through PageHtml.clean; "" unpublished
String adminUrl(String orgId, String tab)          // StorePaths.admin
String productEditUrl(String orgId, String productId)   // StorePaths.adminProduct; blank id = a new product
// the seller's identity, a rate as text, the order sheet
String sellerAddress(String orgId)                 // the settings' address, lines by newline; "" for none
String sellerEmail(String orgId)                   // the settings' email, else the org's contact email, else ""
String sellerPhone(String orgId)                   // the settings' phone; "" for none
String ratePercent(int ratePpm)                    // a rate as percent text: 82500 "8.25", 83750 "8.375"
StoreVariant variantAt(StoreProduct product, String first, String second)   // exactly those option values
String sheetUrl(StoreProduct product)              // the product page on its order sheet (StorePaths.sheet)
static String sellerEmailOf(StoreSettings settings, Organization org)   // Java-only: the fallback, once
```

Every method answers for ONE organization.

- `catalog`: ACTIVE products `storeAccess.viewer(orgId).maySee`, with at least one active variant, featured
  first, then `sortOrder`, then title. A product outside its order window IS listed (the card says so); empty
  when the store is not open.
- `product` answers a product whose store is closed too (the page shows the closed panel), never one the
  viewer may not see.
- `variantFor`: the named variant when it exists; else the first active variant; null for a product with none.
- `variantWith`: the variant reached from `selected` by changing option `optionIndex` to `value`, or null when
  the store has no such combination. The pill is unavailable when the answer is null or `!active`.
- The URL builders are context-relative and all go through `StorePaths`.
- `product` also answers a product by its SLUG (the id is tried first), and null for a store that is not
  available.
- `windowState` judges the window exactly as the quote does: NOT_YET before `availableFrom`, CLOSED at or after
  `availableUntil`. `ORDER_BY` is a badge only while the window is open and has a closing time. `TRIP_GEAR` is a
  badge only while the product names a trip of its organization that still exists (see "A lost trip's id" under
  Traps).
- `policy` and `hasPolicies` answer nothing for a store that is not available (`publishedPolicy` refuses the two
  store kinds there).
- **The seller's identity** is the organization's name (`sellerName`) plus these three. A buyer is shown the
  seller's name, address and contact before paying, on the confirmation, on the order and in the mail, so a
  store cannot OPEN without an address (`storeSettings.openProblems`). All three answer for a CLOSED store too
  (`sellerEmail` is the contact the "store is closed" panel shows) and answer "" for a store that is not
  available; none is ever null. An ORDER shows its own snapshot (`order.sellerAddress`, `order.sellerEmail`),
  falling back to these only for an order that holds none.
- `ratePercent` is `TaxRates.percentText`: no trailing zeros, no sign, a dot in every language. The page's
  bundle text takes it as an argument and adds the "%". Never divide a rate in EL: `ratePpm / 10000.0` is a
  double, and a number converter would show 8.375 as 8.38.
- `variantAt` is the order sheet's cell: the first option's value down the side, the second across the top;
  `second` is "" for a one-option product and both are "" for a product without options. Null when the store has
  no such combination (and for a product with more than two options); the cell can be ordered when the answer is
  `active`. `sheetUrl` is `productUrl` plus `sheet=1`.
- **A manager previews a closed store.** `catalog`, `categories`, `featured` and `tripGear` answer nothing while
  the store is closed, EXCEPT to a caller who `storeAccess.canManageItems(orgId)`: they get the shelf as THEY may
  see it (the page puts "Preview: your store is closed" above it). The preview still goes through
  `viewer.maySee`, so a manager who is not a traveler of the trip sees no `TRAVELERS` product there. Customers
  still get nothing, and nobody gets anything from a store that is not available. The cart and checkout stay
  closed for everyone (`add` needs the store OPEN).

### `StoreCartCommands` (`#{storeCart}`): the cart and the pricing rule

```java
List<CartLine> lines(String orgId)                 // StoreCartCookies.lines
int count(String orgId)                            // total quantity, from the cookie ALONE (no DAO read)
Quote quote(String orgId)                          // the cart priced with no pickup location named
Quote quoteAt(String orgId, String pickupId)       // priced for one pickup location
boolean add(String orgId, String variantId, int qty)
boolean setQty(String orgId, String variantId, int qty)   // 0 removes the line
boolean remove(String orgId, String variantId)
boolean removeUnavailable(String orgId)            // drops every line the quote flags
boolean clear(String orgId)
boolean addAll(String orgId, String cartText)      // several variants at once, CartCodec text; all or nothing
int qtyOf(String orgId, String variantId)          // "In your cart: 2"; 0 for none
int qtyOfProduct(String orgId, String productId)   // over all the product's variants (one cached product read)
StoreCartCommands.Added lastAdded(String orgId)    // what THIS request added, or null: the "Added" panel
String linesText(String orgId)                     // the cart as CartCodec text; "" when empty
String problemText(QuoteProblem problem)           // one whole sentence per code, naming no product
String noticeText(QuoteNotice notice)              // a sentence or a badge label; PICKUP_NOTE is the note itself
String exemptText(String reason)                   // a TaxResult exempt reason as a sentence; "" when unknown
static String problemTextIn(Locale locale, QuoteProblem problem)   // Java-only: a reader who is not the caller
Quote quoteOf(String orgId, List<CartLine> lines, String pickupId)   // any lines, priced for the CALLER
Quote quoteFor(String orgId, List<CartLine> lines, String pickupId, Viewer viewer)   // for a viewer handed in
boolean addSheet(String orgId, String productId, Map<String, Object> qtyByVariantId)   // the order sheet's add
static Quote priced(settings, products, lines, pickupId, viewer, now, open)   // Java-only: THE pricing rule
```

- `quote` and `quoteAt` are kept for the request and are recomputed after a write of the same request. The
  viewer is `storeAccess.viewer(orgId)`, the clock the store's zone.
- `add` merges into an existing line (capped at 99), refuses a 31st line, an unknown or unbuyable variant and
  a quantity over the product's maximum, and says what it did through `PageFeedback` (the `aria-live` status).
- Every writer writes the cookie through `StoreCartCookies` and answers the just-written cart for the rest of
  the request. They work for an anonymous visitor.
- `Added(variantId, productId, title, optionLabel, qty, lineQty, unitCents, lineCents, pictureKey, picture)`:
  `qty` is what the request added, `lineQty` and `lineCents` what the cart now holds of it, `picture` the
  variant's own `TripPicture` or the product's cover (null with `pictureKey` for none). After an `addAll` of
  several variants it is their sum, with a blank `optionLabel`.
- The quote is kept for the request under the cart's own TEXT (and the viewer and the pickup), so a write by anybody
  in the same request, checkout putting a cart back included, is priced afresh with nothing to forget. For an
  organization whose store is not available the quote never reaches `priced`: it has no lines at all, only
  `EMPTY_CART` and `STORE_CLOSED`.
- `add`, `addAll` and `addSheet` need the store OPEN; `setQty`, `remove`, `removeUnavailable` and `clear` need it
  available (a closed store's visitor may still empty a cart). `count`, `lines`, `linesText` and `qtyOf` read the
  cookie alone.
- `add` says how many really went in: a line stops at 99, and the sentence says so when part was left out;
  a line already at 99 is refused. Under the product's MINIMUM is added with a warning (checkout refuses it);
  every other line problem refuses the add with that problem's sentence. `addAll` refuses the whole command
  when any one line would be refused or would pass 99, and when the text holds no line.
- `setQty` refuses a variant the cart does not hold, and refuses RAISING a quantity into `ABOVE_MAXIMUM` or
  `OUT_OF_STOCK`; lowering is never refused. `remove` of a line that is not there answers true and says
  nothing. `removeUnavailable` drops every flagged line, quantity problems included.
- Every sentence is in the `feedback` bundle under `feedback.storeCart.`: the commands' own, then `problem.{CODE}`,
  `notice.{CODE}` and `exempt.{REASON}` (underscores left out; the keys are built at run time, so `BundlePolicyTest`'s
  literal-key scan does not see them: a new code needs its line in all three files).
- **One pricing rule.** `priced` is the only caller of `StoreQuotes.quote` and the only place the two rules
  around it are written: with no pickup location named, the store's only open one; and `STORE_CLOSED` added to
  the quote of a store that is not open. It takes the settings and catalog it prices FROM. `quoteFor` hands it
  the cached rows; `quote` and `quoteAt` are `quoteOf` over the cookie's lines, and `quoteOf` is `quoteFor` for
  `storeAccess.viewer(orgId)`. `StoreResource` calls `quoteOf`; the anonymous `StorefrontResource` calls
  `quoteFor(..., Viewer.anonymous())`, and nothing under `quoteFor` ever asks who the caller is (that
  resource's caller source throws), so it cannot be shown a SIGNED_IN or TRAVELERS product.
  `StoreCheckoutCommands.startOutcome` calls `priced` itself, on the rows it has just read UNCACHED and with the
  open rule it has just re-judged on them: the same rule, on fresh data. So the page, the two APIs and checkout
  cannot disagree about a price, and a new rule about pricing has one place to go.
- `addSheet` is the product page's order sheet (a grid of quantities by size and color for a group order):
  `qtyByVariantId` is the grid as the page holds it, variant id to whatever was typed in the cell. Only variants of
  THAT product are read (the map is the browser's). A cell is read tolerantly: null, blank, text that is not a whole
  number, or below 1 is no order for that cell; more than 99 is 99; a fractional number is cut to its whole part.
  Refused with one sentence when no cell holds a quantity (`feedback.storeCart.sheetEmpty`) and when the cells would
  not all fit in the cart's 30 lines (`sheetTooManyLines`, which names the limit); otherwise exactly `addAll`: all or
  nothing, one sentence, `lastAdded` filled. `addAll` stays.

### `StoreCheckoutCommands` (`#{storeCheckout}`): checkout and the completion doors

```java
PaymentCommands.Start begin(String orgId, String pickupId, long expectedTotalCents, boolean accepted,
        boolean sandbox, String pageUrl)
PaymentCommands.Start start(String orgId, List<CartLine> lines, String pickupId, long expectedTotalCents,
        OrderAcceptance acceptance, boolean sandbox, String pageUrl)
PaymentCommands.Completion complete(String orgId, String paymentId, String token)
PaymentCommands.Completion cancel(String orgId, String paymentId)
boolean isSandboxAllowed(String orgId)             // canManageStore, or paymentsAdmin of the organization
StoreOrder orderOfPayment(String orgId, String paymentId)   // the caller's own, once recorded; else null
// Java-only
OrderAcceptance acceptanceFor(String orgId, String ip, String userAgent)   // null while a policy is unpublished
StartOutcome startOutcome(...same arguments as start...)   // start, answering WHY it refused (REST)
```

- `begin` is the page's Pay: the lines are the cookie's, the acceptance is built from the published policies'
  versions and hashes plus the request's address and user agent (`accepted` must be true), then `start`.
- `start` is `startOutcome` without the reason; the REST resource calls `startOutcome`. In order, it: requires a
  signed-in caller; requires an OPEN store, then re-reads the organization, settings, catalog and processor
  config UNCACHED and judges "open" again on them; refuses an assent that does not name BOTH policies as
  published (version and hash; the policies' cached read); refuses a sandbox run the caller may not make; prices
  with `StoreCartCommands.priced` on the fresh rows; refuses a quote with no pickup location (an order is always
  picked up somewhere, a store that collects no tax included), one that is not `payable()`, and one whose total
  differs from `expectedTotalCents`: **the buyer pays only a total they saw**. Then it builds the `PendingOrder`
  (the lines, the pickup snapshot, the tax and the assent, as quoted), holds stock for `RESERVATION` (60
  minutes), starts the `Payment` and clears the cart cookie.
- `StartOutcome(start, refusal, message, orderId, orderNumber)` carries a `Refusal` code: `NOT_SIGNED_IN`,
  `STORE_CLOSED`, `TERMS_REQUIRED`, `SANDBOX_NOT_ALLOWED`, `PICKUP_REQUIRED`, `NOT_PAYABLE`, `TOTAL_CHANGED`,
  `OUT_OF_STOCK`, `NOT_STARTED`.
- **The payment** is built by `PaymentCommands.newOrgPayment(orgId, null, ...)`: no trip, the selling
  organization as `orgId`, fees `FeesPaidBy.ORGANIZATION`, no donation, so the charge is the quote's total to the
  cent. It is started with the `startPrepared` form that takes a return base (`pageUrl?org=..&payment=..`).
- **A $0 order** takes the existing OFFLINE "FREE" path (`recordFree`) and is recorded at once: its `Start` has
  no approval address and no client secret, `start.alreadyComplete` is true, and the page goes straight to its
  return address (`complete` answers the recorded outcome). It writes the order and no ledger rows.
- **Sandbox** is a dry run: no order, no ledger rows, no stock held, and the cart cookie is left as it is.
- **The completion doors.** A started checkout is an ordinary payment from there on, and its order is written by
  `PaymentCommands.recordNow` whichever door records the payment: the return page, Stripe's webhook, an admin's
  Finish, or the payments API's complete (`StoreOrders` below). `complete` is the return PAGE's one door (its
  `initPage` calls it once per arrival): it delegates to `completePayment` and, when the answer is canceled or
  failed, puts the cart back. `cancel` is the buyer's Cancel and the processor's cancel address: it gives the
  payment up through the pipeline, which asks the PROCESSOR first, and puts the cart back once the payment is
  given up. `cancel` itself pushes nothing forward, but when the processor already holds the money the pipeline's
  give-up finishes the payment instead (`PaymentCommands.giveUp`: the order is recorded and `cancel` answers
  `recorded`); while a bank debit is settling, or the processor cannot be asked, it answers `pending`. Both doors
  answer "not found" for a payment that is not this organization's, not an order's or not this caller's, an
  administrator's included: an admin finishes a payment on the reconciliation page.
- `Start` and `Completion` are the payment page's own types, so `WEB-INF/payInlineStep.xhtml` and
  `payElement.js` are reused as the payment page uses them. For an inline processor "Continue to payment" runs
  `begin` (the terms tick recorded there), then asks how the buyer pays (`WEB-INF/payMethodStep.xhtml`,
  `PayMethods.choices`: the methods Stripe offers for the order's payment, every row the order's total, since the
  organization keeps the fee), and `PayMethods.pick` narrows the payment to the picked method (`docs/payments.md`,
  "Step 1 lists Stripe's methods").

### `StoreOrders` (`#{storeOrders}`): orders, ledger rows and refunds

```java
List<StoreOrder> myOrders(String orgId)            // the caller's orders in THIS organization, newest first
StoreOrder order(String orgId, String orderId)     // the buyer, or canManageStore; else null
boolean recordRefund(String orgId, String orderId, long shownRefundedCents, long amountCents,
        String note)                                                              // canManageStore
// Java-only: the payment pipeline's hooks
boolean finalizeOrder(Payment payment)             // order row if absent, Bill, inventory commit; idempotent
void released(Payment payment)                     // a given-up payment: release inventory
void refunded(Payment payment, long refundedCents) // a processor refund: bill reversal, order totals, status
// Java-only: the same hooks with the actor handed in (the webhook's is the system's)
boolean finalizeOrderAs(Payment payment, AuditActor actor)
void refundedAs(Payment payment, long refundedCents, AuditActor actor)
static String billTxId(String paymentId)           // {paymentId}-bill
static String refundBillTxId(String paymentId)     // {paymentId}-billrefund
String paidWith(StoreOrder order)                  // "Stripe (id #pi_123), 10/30/2026"; "" when it may not be read
boolean canRecordRefund(StoreOrder order)          // whether "Record a refund" would be taken: show the button
```

- **Finalize.** `PaymentCommands.recordNow` calls `finalizeOrderAs` right after the payment's ledger write, in the
  same guarded step as the priced-checkout hook (`payments.md`). In order: the order row, created only if absent
  (`attribute_not_exists`; the loser of that create reads and adopts the winner's); the Bill; the inventory
  commit. Each is idempotent, so a second door changes nothing, and a failure leaves the payment CAPTURED for
  Finish. The row snapshots the buyer's name and email and the seller's name, address and contact email (from the
  cached settings and organization through `StoreCatalog.sellerEmailOf`). It audits `order:{id}` only when THIS
  call created the row; a lost create still writes the Bill and commits. A commit that answers false (the hold
  ran out and the stock went) never fails the order: it is audited for staff as a failed STORE event.
- **Ledger rows.** A paid order writes two rows on the buyer, both stamped with the organization and
  `Transaction.storeOrderId` and bound to NO trip: the recorder's `{paymentId}-pay` (+total) and the Bill
  `{paymentId}-bill` (-total, category "Store", described from the stored order alone, its tax part as "sales
  tax (Texas 8.375%) $8.38"). A refund adds the recorder's `{paymentId}-refund` (-R) and
  `{paymentId}-billrefund` (+R). The four net to zero before and after any refund, so a refunded order does not
  leave the buyer owing. A $0 order writes none. Statements show them in the "Store purchases" group
  (`LedgerStatements.isStoreRow`: a non-blank `storeOrderId`).
- **Store rows are system rows.** `TransactionsCommands.storeRowProblem` refuses a hand edit or delete at every
  door a person reaches a row through (the transaction page, the group editor, each delete, REST `PUT` and
  `DELETE` with 409), and it is asked BEFORE `tripProblem`, which would tell the person to choose a trip. Nobody
  loosens `tripProblem` for them: the rows' owners (`pay/PaymentRecorder`, `pay/Bills`) write through
  `saveTransaction(tx, null)`, which asks neither. The ledger-binding migration and the conference import planner
  skip store rows.
- **Refund arithmetic.** `refunded` / `refundedAs` take the CUMULATIVE refunded figure and rewrite from it on
  every call, upward or downward: the `{paymentId}-billrefund` credit is `+min(refunded, credited)`,
  `refundedTaxCents` is `round(refunded x tax / total)`, the status is REFUNDED at the total, PARTIALLY_REFUNDED
  below it, and back to the pickup's own status (from `pickedUpAt` / `readyAt`) when a refund is reversed to
  nothing. Each change of the figures adds one dated `OrderRefund` of new less old, worked out from the fresh
  read inside the versioned-write loop, so a redelivery adds none and a retry adds one. A full refund releases
  inventory, in the pass whose save lands.
- **Where a refund comes from.** A Stripe refund is made in Stripe and arrives through the webhook
  (`PaymentCommands.refundOnce`, then `applyRefund`). `recordRefund` is the staff's "Record a refund" for an order
  that was not paid through Stripe (PayPal, or a payment recorded offline): it goes through
  `PaymentCommands.recordManualRefund` and the same `applyRefund`, writes the same rows, and says plainly that it
  moves no money. `amountCents` is THIS refund, and `shownRefundedCents` the ORDER's refunded figure the page
  showed (the dialog bakes it on Record a refund and again on Review): an entry made from a figure that has moved
  since (another staffer, or another tab, recorded a refund first) is refused with "changed, check and enter it
  again", because a refund is relative and the same one entered twice minutes apart would otherwise be added
  twice. The check reads the payment FIRST and the order after it, both strongly consistent: the order is written
  before the payment, so an order that still matches proves the payment read came before any other refund reached
  it, and the payment's content-compare catches one that lands later. When the order and the payment disagree (a
  store error landed a refund on the order and the ledger but not on the payment), the entry is NOT added: the
  rows are brought to the higher figure and the person gets the same sentence, so one consistent figure is shown
  before anything new is added on top. Otherwise the cumulative figure is worked out once, and a submit that
  loses the content-compare (two that overlap in time) repairs the rows from the winner's figure and answers the
  same sentence.
- `canRecordRefund` is true only when the caller manages the store, the order is not `CANCELLED` or `REFUNDED`,
  and its payment is one the hand entry accepts (`PaymentCommands.acceptsManualRefund`, the door's own refusals:
  not a Stripe payment, recorded, not a sandbox run, something left to refund). The page shows the button on it;
  `recordRefund` still judges for itself on a fresh read. One payment read, kept for the request.
- `paidWith` is `PaymentCommands.paidWith` of the order's payment, the one spelling of "how was this paid"
  (`docs/payments.md`): the offline receipt ("Check 1042, received 10/30/2026") or the processor with its
  reference and day. For the order's BUYER and the store's managers only, the gate of `order(orgId, orderId)`;
  anyone else, an order whose payment cannot be read, and a payment that does not name this order answer "".
  Never null; one payment read, kept for the request. A LIST that calls it reads one payment per row.
- `released` gives the stock hold back for a payment that was given up (`PaymentCommands.givenUp`, called by
  every writer of CANCELLED or FAILED after its put). A payment brought back afterwards still finalizes: `commit`
  tolerates a released hold.
- `myOrders` reads the `by-buyer` index, which holds the person's orders with every organization, and keeps this
  organization's. `order` reads by `(orgId, orderId)` for the buyer or a `canManageStore` caller. Orders stay
  readable while the store is closed or switched off: an order is the record of a sale that happened.
- The reconciliation page labels a payment with `#{payment.describe(pmt)}` ("Store order {number}" for an
  order's payment, else the trip's title): `pmt.tripId` is null for an order.

### `StoreSettingsCommands` (`#{storeSettings}`): settings, pickup locations, tax, policies

```java
StoreSettings forEdit(String orgId)                // uncached; blank when none; null unless canManageStore
boolean save(StoreSettings edited)                 // name, intro, zone, categories, notify, processor, accounts,
                                                   // and the seller's address, email and phone
boolean setEnabled(String orgId, boolean on)
List<String> openProblems(String orgId)            // why the store cannot open, as sentences; empty when ready
PickupLocation pickupForEdit(String orgId, String pickupId)   // a copy; a blank id = a new location
boolean savePickup(String orgId, PickupLocation location)     // adds (blank id) or replaces by id
boolean retirePickup(String orgId, String pickupId)
boolean restorePickup(String orgId, String pickupId)
boolean setCollectsTax(String orgId, boolean on)   // on = MANUAL at each location's rate
List<PaymentProcessorConfig> processorChoices(String orgId)
List<String> timeZones()
String categoriesText(StoreSettings edited)        // the categories, one per line
boolean setCategoriesText(StoreSettings edited, String text)   // onto the edited copy, before save
String notifyText(StoreSettings edited)            // the notify addresses, one per line
boolean setNotifyText(StoreSettings edited, String text)
BigDecimal ratePercent(PickupLocation location)    // 82500 ppm reads 8.25, 83750 reads 8.375: no trailing zeros
boolean setRatePercent(PickupLocation location, BigDecimal percent)   // onto the copy, before savePickup
String levelsText(PickupLocation location)         // "State 6.25", one level per line
boolean setLevelsText(PickupLocation location, String text)
String taxableChoice(PickupLocation location, String category)   // "DEFAULT", "TAXED" or "EXEMPT"
boolean taxedByDefault(String category)            // what DEFAULT means for a TaxCategory name
boolean setTaxable(PickupLocation location, String category, String choice)
Map<String, String> taxableChoices(PickupLocation location)   // every TaxCategory name -> its choice: the dialog's
boolean setTaxableAll(PickupLocation location, Map<String, String> choices)   // menus and Save, never a hand list
List<String> policyKinds()                         // "STORE_TERMS", "STORE_REFUND"
String policyTitle(String kind)                    // "Terms of Sale", "Refund Policy"
WaiverDocument policyDocument(String orgId, String kind)   // the live document to edit; null for none yet
String defaultPolicyText(String kind)              // the platform's starting text (HTML), reader's language
List<String> openProblemCodes(String orgId)        // openProblems as codes, same order, same length
```

- Every write is a versioned put on a FRESH read with one field (or one list entry) changed, refuses without
  `canManageStore`, and audits through `AuditCommands.store(orgId, "settings", ...)` naming old and new values
  for a rate, the tax switch and the open switch.
- `setEnabled(orgId, true)` refuses while `openProblems` is not empty (no processor, no open pickup location, a policy
  unpublished, no seller address).
- A pickup location is retired, never removed: orders snapshot it, and a retired one stays editable.
- **The general form.** The page resolves `forEdit(orgId)` per REQUEST (requestScope) and binds into it; `save` copies
  only the general fields onto a fresh read, so no view holds the settings and nothing else the copy carries is looked
  at. Categories and notify addresses are lists: the page binds a text area to a view scalar and calls
  `setCategoriesText` / `setNotifyText` on the copy before `save`. `save` refuses an unknown time zone, an address
  that is not one, and a CHANGED processor that is not one of this organization's ENABLED configs
  (`processorChoices(orgId)` reads them from its own partition after the `canManageStore` gate, not through
  `OrgCommands.getProcessorConfigs`, which a Store Admin does not pass). A blank processor is "the organization's
  default"; a blank account name reads as its default again.
- **A pickup location** is edited as a copy the dialog may keep in its view (a small `Serializable` edit buffer).
  The rate is typed as a percent with up to FOUR decimals (8.375, 6.3125): `setRatePercent` stores parts per
  million (`TaxRates.ppm`) and REFUSES, with a sentence, a negative percent, one over 25 and anything finer than
  four decimals, rather than rounding or clipping: the store never charges a rate nobody entered. A rate input
  must therefore allow four decimals. `levelsText` writes "State 6.25" with no trailing zeros and
  `setLevelsText` reads the same range. Levels, when given, must add up to the rate. `savePickup` never takes
  `retired` from the form.
  `retirePickup` refuses the LAST open location of an open store (close the store first).
- `setCollectsTax(orgId, false)` also sets `taxMode` NONE; `true` sets MANUAL.
- **Policies.** `WaiverCommands.canManage(orgId, kind)` is the per-kind gate of every document read and write,
  page and REST: for the two store kinds it is `canManageStore`, or the documents gate while the store is
  available; for a store that is NOT available both kinds are refused for everyone, a site administrator
  included, and `publishedPolicy` answers nothing. `canManageSome(orgId)` (either gate) is only the first refusal
  before a row is read; `documents(orgId)` lists per kind. The settings tab edits a policy with
  `storeSettings.policyDocument(orgId, kind)` and `waiver.saveFromPage(orgId, id, kind, '', bodyHtml, note)`
  (blank id creates version 1). `defaultPolicyText(kind)` is the starting text
  (`feedback.storeSettings.defaultTerms` / `defaultRefund`, en, es, hr): short, plain, with bracketed blanks
  (organization name, state, return window, contact) the admin fills in before publishing.
- **The seller's identity.** `save` carries `sellerAddress` (at most 300 characters), `sellerEmail` (checked by
  `EmailAddresses`, at most 254) and `sellerPhone` (at most 40) from the edited copy, trimmed; a blank one is
  saved as none, and a bad one refuses the save with a sentence. Saving does not require the address; OPENING
  the store does.
- **Why it cannot open, twice over.** `openProblems` and `openProblemCodes` are read from ONE list of (code,
  sentence), so they cannot disagree: `NO_PROCESSOR`, `NO_PICKUP`, `NO_TERMS`, `NO_REFUND_POLICY`,
  `NO_SELLER_ADDRESS`, in that order (constants on the bean). The page links each sentence to the section that
  fixes it by its code, never by comparing sentences.
- **`processorChoices` lists the stored config even when it is no longer enabled**, labeled "{label} (not enabled)"
  (`feedback.storeSettings.processorNotEnabled`; a display copy, so the page's `displayLabel` shows it). `save` keeps
  an UNCHANGED stored processor whatever became of it (turned off, even deleted, though a deleted one can no longer be
  listed); only a change must be one of the ENABLED configs. The store stays closed while its config is not enabled
  (`storeAccess.isOpen`).

### `StoreProductCommands` (`#{storeProducts}`): the product editor

```java
List<StoreProduct> products(String orgId, String status)   // "ACTIVE", "DRAFT", "ARCHIVED"; blank = all
String openDraft(String orgId, String productId)   // a heap draft token; blank id = a new product; null refused
StoreProduct draft(String orgId, String token)     // the working copy; null when expired or not the caller's
boolean saveDraft(String orgId, String token)      // validates, cleans the description, versioned put
boolean discardDraft(String orgId, String token)
boolean addOption(String orgId, String token, String name, String values)   // values: one per line or comma
boolean removeOption(String orgId, String token, int optionIndex)
boolean setVariantActive(String orgId, String token, String variantId, boolean active)
boolean setStatus(String orgId, String productId, String status)
boolean duplicate(String orgId, String productId)  // a DRAFT copy with new ids and no pictures
boolean delete(String orgId, String productId)     // only isDeletable(); otherwise archive
boolean move(String orgId, String productId, int delta)   // sort order, by delta, clamped to the list
List<String> taxCategories()                       // enum names, for a select
List<String> visibilities()
String productId(String orgId, String token)       // null for a new product until its first save
boolean isDirty(String orgId, String token)        // unsaved changes; false for no draft
List<StoreProductCommands.Problem> problems(String orgId, String token)   // p.tab(), p.message()
boolean tabHasProblem(String orgId, String token, String tab)   // "details", "pictures", "variants",
                                                   // "availability", "trips": the tab's validity dot
List<TripPicture> pictures(String orgId, String token)   // the STORED pictures; URLs via storePictures.url
List<StoreProductCommands.VariantRow> variantRows(String orgId, String token)   // row.priceDollars,
                                                   // row.compareAtDollars (BigDecimal), row.variant, row.label
boolean updateOption(String orgId, String token, int optionIndex, String name, String values)
boolean renameOptionValue(String orgId, String token, int optionIndex, String from, String to)
boolean setSwatch(String orgId, String token, int optionIndex, String value, String color)   // "#1f2a44"
boolean setAllPrices(String orgId, String token, long cents)
boolean setAllCompareAt(String orgId, String token, long cents)   // 0 clears
boolean setPriceDollars(String orgId, String token, String variantId, BigDecimal dollars)
boolean setCompareAtDollars(String orgId, String token, String variantId, BigDecimal dollars)   // null clears
BigDecimal priceDollars(StoreVariant variant)
BigDecimal compareAtDollars(StoreVariant variant)  // null for none
long dollarsToCents(BigDecimal dollars)            // for the "set all" inputs
boolean setTripIds(String orgId, String token, List<String> tripIds)   // keeps this organization's only
List<BudgetViews.Choice> tripChoices(String orgId) // THIS organization's trips (id, label), upcoming first
List<String> categoryChoices(String orgId)         // the store's categories, settings order
List<String> statuses()                            // enum names
List<String> kinds()                               // "PHYSICAL", "SERVICE" (DIGITAL is reserved)
String taxCategoryLabel(String name)               // and visibilityLabel, statusLabel, kindLabel
```

- The editor is a page with a heap draft (the `TripEditDrafts` shape): the view holds the TOKEN only.
  Inputs bind into `draft(orgId, token)`; changing the options regenerates the variant grid, keeping the id,
  price and SKU of every combination that survives.
- All need `canManageItems` (`discardDraft` asks only the draft's own binding to the organization and the person).
  `saveDraft` refuses an ACTIVE product with no active variant, a price below 0, a `TRAVELERS` product with no trip,
  and a trip that is not this organization's. Going ACTIVE sets `firstActiveAt` once. Each save audits `product:{id}`,
  naming price changes.
- **The draft** (`StoreProductDrafts`, a heap registry, not a bean) is bound to the organization AND the person who
  opened it, idles out after two hours (the registry holds at most 200 drafts and drops the one least recently
  touched), and keeps a baseline (`isDirty`). `saveDraft` keeps it OPEN on the saved row: the working copy is then a
  NEW object, so re-resolve `draft(orgId, token)` (or redirect) before drawing, and read a new product's id from
  `productId(orgId, token)`. `saveDraft` is one versioned put from the version the draft was opened at: another save
  of the product since then is refused ("saved by someone else"). The page's validation is `problems`, the same list
  `saveDraft` refuses on (its first sentence).
- **Money inputs** bind `BigDecimal` dollars: a `p:inputNumber` over `#{row.priceDollars}` in a table over
  `variantRows(orgId, token)` (rows are made per request around the draft's own variants, so what an input
  writes lands in the draft). Never a `Double`.
- **The variant grid** (`StoreVariantGrid`). A product's variants are every combination of its option values,
  the first option changing slowest; a product without options has one variant. A change of the options keeps a
  variant WHOLE (id, price, compare-at, SKU, barcode, picture, active) for each combination that survives:
  adding an option keeps every variant on the new option's FIRST value and copies it (new id, same price, no SKU)
  for each other value; removing one keeps the first variant of each group that collapses; `updateOption`
  keeps every combination whose values are all still listed, and a new value's combinations are new variants at
  the product's first price; `renameOptionValue` respells a value and loses nothing. More than 3 options or 200
  variants is refused with a sentence. At save every NEW product and variant id is checked against the whole
  organization's catalog (a cart line names a variant id alone).
- **What the draft never decides:** `pictures`, each variant's `pictureIndex`, `firstActiveAt`, `created`,
  `createdBy`, `orgId` and `productId` are taken from the stored row at save. `StorePictureCommands` writes
  pictures straight to the stored row and carries pictures, picture references and the new version into every
  open draft of that product that was current (`StoreProductDrafts.pictureWrite`), so an upload neither makes
  the editor's Save conflict nor is undone by it.
- **Validation** beyond the list above: a title, lengths, a category from the store's list, prices from $0.00
  to the site's largest amount, no SKU shared by two variants, a window that closes after it opens, min and max
  per order, and (ACTIVE only) a description for every picture.
- **Slug:** from the title unless one was typed; lowercase letters, digits and dashes; a number is appended
  while another product of the organization has it. `setStatus(..., "ACTIVE")` runs the same validation on the
  stored product. `move` renumbers the whole list 1..n (products may share a sort order) and saves the rows
  whose number changed. `delete` also removes the product's stored picture objects.
- `tripChoices` reads `DAO.listTrips` over `OrgSet.one(orgId, caller, MEMBER)`: one organization's own index. It
  offers the 200 most recent.
- **A trip id that no longer names a trip of this organization** (the trip was deleted: nothing takes its id out
  of the product, `trip-delete.md`) fails validation ("A product can name only this organization's own trips"):
  `setStatus(..., "ACTIVE")` refuses the stored product, and so does a `saveDraft` whose draft still holds the
  id. The editor's Save posts the whole form, and its trip checkboxes offer only this organization's existing
  trips (`tripChoices`), so the stale id is not among what that Save posts; `setTripIds` drops it for a Java
  caller. `duplicate`, `move` and a change to DRAFT or ARCHIVED keep it. While it is there, a `TRAVELERS` product
  whose trips are all gone is visible to no buyer (`Viewer.maySee`), the trip gear badge stays (`isTripGear` asks
  only whether the list is empty), and the sales-by-trip report keeps the trip's row with a blank title.

### `StorePictureCommands` (`#{storePictures}`) and `StorePictureUploadBean` (`#{storePhotoUpload}`)

```java
String url(TripPicture picture, int width)         // 480, 960 or 1920; the CDN, or the local servlet
String coverUrl(StoreProduct product, int width)   // null when the product has no picture
boolean remove(String orgId, String productId, String key)
boolean move(String orgId, String productId, String key, int delta)
boolean setAlt(String orgId, String productId, String key, String alt)
boolean setVariantPicture(String orgId, String productId, String variantId, String key)   // blank key clears
StorePictureCommands.Added add(String orgId, String productId, byte[] original, CropRect rect, String alt)
List<TripPicture> picturesOf(String orgId, String productId)   // stored, fresh, kept for the request
boolean isFull(String orgId, String productId)     // already 8
String srcset(TripPicture picture)                 // every rendition with its real width
String srcsetUpTo(TripPicture picture, int maxWidth)   // a card stops at 960
String altOf(TripPicture picture, StoreProduct product)   // the description, else the product's title
Optional<byte[]> localGet(String key)              // local mode: the servlet's read
String getDialogHeader()                           // on storePhotoUpload: the dialog's title
int deleteAllFor(StoreProduct product)             // Java-only: the product delete's sweep of stored objects
```

`StorePictureUploadBean extends PhotoUploadBean` and is handed to `WEB-INF/photoUploadDialog.xhtml`; its
target id is `{orgId}/{productId}` and derives from the same seam its authorization (`canManageItems`) uses.
The shared part of `TripPictureCommands` and `TripPictureServlet` is extracted, not copied (`DuplicationTest`).
A product has to be saved once (it needs its id) before it takes a picture.

- **Shape and keys.** Square (1:1), three JPEGs (480, 960, 1920), at most 8, under
  `storePictures/{orgId}/{productId}/{millis}-{width}.jpg`; a description is at most 200 characters.
- **The upload dialog's page contract.** The editor keeps `viewScope.storeOrgId` and `viewScope.storeProductId`
  (scalars: the organization and the SAVED product) and, optionally, `viewScope.storePicAlt` (the description
  typed for the next picture, cleared when a picture takes it). It mounts `photoUploadDialog.xhtml` with
  `uploadBean="#{storePhotoUpload}"` and `cropAspectSquare="true"`. A low-resolution warning comes back as the
  `picWarn` callback param, the outcome as `cropStored`.
- **Every write** (`add`, `remove`, `move`, `setAlt`, `setVariantPicture`) is a fresh read, the gate and the
  limit asked of that read, one change and a versioned put, tried three times when another write wins; there
  is NO JVM lock. `add` cuts and stores its renditions first and deletes them when the row never took them.
- **`pictureIndex` is a position**, so every change of the list re-points the variants by the picture's key:
  a removed picture clears its variants, a moved one keeps them.
- **Shared code:** `action/PictureStore` (store, remove, sweep, URL, srcset, key stamp, alt) is what
  `TripPictureCommands` and this bean both call; `web/PictureKeyServlet` is the base of `TripPictureServlet` and
  `StorePictureServlet`. Local mode serves the bytes from `org.paulsens.trip.web.StorePictureServlet`, which the
  pages repo maps at `/store-pictures/*` (GET only, no multipart-config).
- **"Choose from Albums" is not offered** for product pictures: `AlbumChooser` dispatches by an exhaustive `Use`
  with one injected host per use and a 3:2 batch flow, so adding a square store use is a change to that
  dispatcher and its dialog, not a line here.
- `Added(picture, warning, refusal)` is `add`'s answer (`isOk()`). The upload bean growls "Picture added." (and
  any low-resolution warning) itself, the one command here that speaks on success: the dialog has no page of its
  own to say it.

### `StoreOrderAdminCommands` (`#{storeOrderAdmin}`): the staff's orders

```java
List<StoreOrder> orders(String orgId, String status, String search, String before)
List<StoreOrder> pickupList(String orgId)          // paid and not picked up, oldest first
boolean markReady(String orgId, String orderId)
boolean markPickedUp(String orgId, String orderId)
boolean undoPickedUp(String orgId, String orderId)
String nextCursor(List<StoreOrder> page)           // the "before" of the next page, or null at the end
List<String> statusChoices()                       // every OrderStatus name, for the filter
String statusLabel(String status)                  // a status name in the reader's language
int countToHandOut(String orgId)                   // the hub card's number; one bounded read
boolean canMarkReady(StoreOrder order)             // which of the three buttons an order's row shows
boolean canMarkPickedUp(StoreOrder order)
boolean canUndoPickedUp(StoreOrder order)
```

- Every read and step needs `canManageStore`. `orders`: newest first, one page of `StoreDAO.MAX_PAGE`; `status` is an
  `OrderStatus` name or blank; `search` matches the order number, the buyer's name or email; `before` is the cursor
  (an order id) or blank.
- Each mutation is a versioned put on a fresh read, stamps `readyAt` or `pickedUpAt` + `pickedUpBy`, never touches
  money, and audits `order:{id}`. Refunds are `storeOrders.recordRefund`.
- **The staff page reads one order through `storeOrders.order(orgId, orderId)`** (which admits `canManageStore`); this
  bean has no second reader.
- **Search.** With a status or a search the list is a SCAN of this organization's partition, newest first, that stops
  after `MAX_SEARCH_PAGES` (5) pages of `StoreDAO.MAX_PAGE` (200): 1,000 orders per request. The list it answers
  carries its own cursor, so hand `nextCursor` the list AS `orders` RETURNED IT (not a copy, not a filtered view). A
  cursor under an EMPTY list means the search stopped at its bound with nothing found yet: show "Look further back". A
  whole order number (`1209-7K3Q`) is not scanned for: it is read from the key range around its own day (the day
  before to the day after), this year and last, so an old order is found by its number.
- **Status and pickup are two things.** `status` moves NEW, READY_FOR_PICKUP, PICKED_UP only while it IS one of those;
  a `PARTIALLY_REFUNDED` order keeps its status while it is made ready and handed over, and whether an order was
  picked up is `isPickedUp()` (the stamp), never the status. `CANCELLED` and `REFUNDED` take no step. A step that is
  already done (a second click) answers true and writes nothing; `markReady` on an order already picked up is refused.
- **A lost race** (a refund arriving from the processor between the read and the put) is read again once and
  decided again; a second one is refused ("someone else changed the order just now") and audited as failed.
- `pickupList` looks through the newest 1,000 orders, `countToHandOut` through the newest 200 (one read).
  Both are kept for the request.
- A step says what it did through `PageFeedback.info` ("Picked up: order 1209-7K3Q."), so the page needs no
  message of its own.

### `StoreReportCommands` (`#{storeReports}`): reports and the QuickBooks journal

```java
StoreReports.Summary summary(String orgId, String from, String to)
List<StoreReports.ProductRow> byProduct(String orgId, String from, String to)
List<StoreReports.TaxRow> taxByJurisdiction(String orgId, String from, String to)
List<StoreReports.TripRow> byTrip(String orgId, String from, String to)
String ordersCsv(String orgId, String from, String to)       // one row per order
String linesCsv(String orgId, String from, String to)        // one row per order line
String taxCsv(String orgId, String from, String to)
String quickBooksCsv(String orgId, String from, String to)   // journal rows by StoreAccounts name
void download(String orgId, String report, String from, String to)   // "orders", "lines", "tax", "quickbooks"
StoreReports.OrderSheet orderSheet(String orgId, String productId, String from, String to)   // never null
List<StoreReports.RosterRow> roster(String orgId, String productId, String from, String to)  // blank id = all
String rosterCsv(String orgId, String productId, String from, String to)
String periodLabel(String orgId, String from, String to)   // "Dec 1, 2026 to Dec 31, 2026", reader's language
String periodStart(String orgId, String from, String to)   // ISO: what a blank "from" was read as
String periodEnd(String orgId, String from, String to)
List<String> reportNames()                         // "orders", "lines", "tax", "quickbooks", "roster"
String reportTitle(String report)                  // labels.storeReports.title.{name}
String reportSummary(String report)                // labels.storeReports.summary.{name}: one sentence
String exemptReasonLabel(String reason)            // an ExemptRow's code, worded
StoreReportCommands.Export export(String orgId, String report, String from, String to)   // Java-only
```

- `from` and `to` are ISO dates (`yyyy-MM-dd`) in the STORE's zone, `to` inclusive; blank = the current month. Every
  report needs `canManageStore` and reads `DAO.queryStoreOrders` (one organization's partition).
- `org.paulsens.trip.store.StoreReports` is the pure fold over `List<StoreOrder>`; its row types are records
  (`Summary(orders, items, grossCents, taxCents, refundedCents, netCents)`,
  `ProductRow(productId, title, optionLabel, quantity, salesCents)`, `TaxRow(jurisdictionLabel, ratePpm, taxableCents,
  exemptCents, taxCents)`, `TripRow(tripId, tripTitle, quantity, salesCents)`), called as methods from EL.
- **The period rule** (`StoreReports` javadoc has it whole). A period is calendar days in the STORE's zone,
  both ends included. A SALE (items, sales, tax collected) counts on the day its order was placed, whatever
  became of the order. A REFUND counts on the day it was MADE (`StoreOrder.refunds`), even when its order is
  older: a sales tax return takes a refund off the period it was given back in. So every report reads from
  `StoreReports.REFUND_LOOKBACK_DAYS` (366) before the period to its end, one key query, kept for the request;
  a refund made more than that long after its sale is not found by its own period. A refunded amount no
  `OrderRefund` dates counts on the day of its sale, and a refund taken back is a negative refund on the day it
  was taken back. The page says the rule with `labels.storeReports.periodRule`.
- The local days become a UTC key range through the store's zone (`Period.fromUtc`, `toUtcExclusive`: midnight
  in the zone, so a daylight-saving day is 23 or 25 hours), which is exactly an order-id range.
- A blank or unreadable date is filled from the other one's month, both blank is the current month, and dates the
  wrong way round are swapped. `periodLabel` takes the organization because the current month depends on the store's
  zone.
- **Nothing is recomputed**: reports SUM what the orders stored. `Summary.grossCents` is the orders' total less their
  tax; `netCents` is sales plus tax less the period's refunds (money received and kept). The records carry more than
  the sums: `Summary(..., refundedTaxCents)` with `receivedCents()`, `netSalesCents()`, `netTaxCents()`;
  `TaxRow(..., refundedSalesCents, refundedTaxCents, exempt, levels)` with `grossCents()`, `netTaxCents()`, where
  `exempt` is `ExemptRow(reason, cents)` and `levels` is `LevelRow(label, ppm, taxCents, refundedTaxCents)` (the row's
  tax divided over the pickup snapshot's levels so that the parts add up exactly; a level with a blank label is the
  part of the rate no level names). Rates are parts per million; `TaxRow.ratePercent()` and `LevelRow.ratePercent()`
  are the text to show ("8.375"), and the files' "Tax Rate %" column holds exactly that. A tax row is one jurisdiction
  label at one rate with one set of levels, from the ORDER's pickup snapshot (a location whose levels were edited
  during the period gives two rows); an order of a store that collected nothing reports at rate 0. `TripRow`s overlap
  when a product names several trips: never add them up. A trip that was deleted, or is not this organization's, keeps
  its row with a blank title.
- `OrderSheet(productId, title, rowName, columnName, rows, columns, quantities)`: the first option down the side and
  the second across the top, in the product's own value order (every value gets a row, bought or not; a product with
  three or more options gets joined "a / b" columns in the order they were first bought); read cells with
  `quantity(row, column)`, `rowTotal(row)`, `columnTotal(column)`, `total()`, and draw the second dimension only when
  `hasColumns()`. Canceled and fully refunded orders are left out. `RosterRow(orderId, orderNumber, buyerName,
  buyerEmail, productId, title, optionLabel, quantity, status, pickedUp, pickedUpAt)` is by buyer and keeps every
  status (the row shows it).
- **Files.** RFC 4180 through `util/Csv` (the ledger migration's writer, lifted), CRLF line ends, a header row, UTF-8
  behind a byte order mark, money as plain decimals (`1234.56`), dates ISO in the store's zone, enum values as their
  names. Typed text (names, titles, labels) goes through `Csv.typed`, which puts an apostrophe before a value that
  starts with `=`, `+`, `-`, `@`, a tab or a carriage return (a spreadsheet would read it as a formula); computed
  cells do not, so a negative amount stays a number. **The headers stay English in every language**: an accountant's
  import and a saved spreadsheet key on them. The orders file reads each order's `Payment` for the method and the
  processor's reference (one uncached read per order, in that file only).
- **The QuickBooks file** is QuickBooks Online's journal entry import (`JournalNo, JournalDate, AccountName,
  Debits, Credits, Description, Name`), by the account names in `StoreSettings.accounts`. Per store day: ONE
  entry `STORE-S-{yyyyMMdd}` (debit clearing for everything received; credit sales; credit sales tax payable
  once per jurisdiction label, named in the Description) and, when refunds were made that day, ONE entry
  `STORE-R-{yyyyMMdd}` (debit refunds; debit sales tax payable per jurisdiction; credit clearing). Sales are
  ONE line per day, not one per category: the category detail is the lines file. Every entry's debits equal
  its credits to the cent or `StoreReports.journal` throws `IllegalStateException`; the bean then produces no
  file, says so, logs and audits the failure.
- **`download`** is the action of a FULL postback (an ajax response cannot carry a file): `<p:commandButton
  ajax="false" action="#{storeReports.download(orgId, 'orders', from, to)}"/>`, the dates being scalars the page holds
  (`viewScope` strings or `param`). It answers `text/csv` as an attachment named `store-{report}-{from}-to-{to}.csv`,
  `private, no-store`, and completes the response; a refusal redraws the page with the reason. `report` may be
  `roster:{productId}` for one product's roster (the file's name and the audit line still say `roster`). Every file
  goes through `export`, which audits `report:{name}` with the period in the organization's trail; the five `*Csv`
  methods answer text and audit no export (`quickBooksCsv` audits a journal that does not balance).

### Mail: `StoreMailer` (`org.paulsens.trip.pay`)

```java
boolean sendConfirmation(StoreOrder order, Payment payment)   // to the buyer, in the buyer's language
void notifyStaff(StoreOrder order)                 // to settings.notifyEmails; never fails the order
// the same two with the actor handed in, and the failed-payment notice of an order payment
boolean sendConfirmation(StoreOrder order, Payment payment, AuditActor actor)
void notifyStaff(StoreOrder order, AuditActor actor)
boolean sendPaymentFailed(Payment payment, String reason, String processorName, AuditActor actor)
```

The confirmation and the staff notice are sent by the RECORDED winner only, in place of `PaymentMailer`'s mail,
and no push is sent; `sendPaymentFailed` is sent by the writer of FAILED. The confirmation goes to the buyer in
the buyer's language from the `store-order-confirmation` starter template, blind-copied to the payment config's
Bcc and to the organization's own `payment.notify.email` (`PaymentCommands.orgNotifyEmail`: no site fallback).
The staff notice is a separate mail to `StoreSettings.notifyEmails` (a store with none sends nothing) and never
fails the order; the failed-payment notice is copied to the same two addresses. The From and Reply-To
come from `OrgCommands.orgPaymentConfig(orgId)` and `sendableOrgPaymentFrom`; `orderUrl` and `policyUrl` are
`StorePaths` on the organization's own site (the site's base address for an organization with no site of its
own). The confirmation's seller lines (`sellerBlock`) are the order's own snapshot, and its tax line shows the
rate through `TaxRates.percentText`.

All three are composed on the caller's thread and SENT in the background (`MailCommands.sendLater` and
`sendManagedTemplateForOrgLater`, 2026-12-17), as the actor handed in: neither the payer's return page nor the
processor's webhook waits on SES. So `false` means only "nothing to send" (no address, no From, no template); an
SES refusal is logged and recorded in the EMAIL audit by the background send, never returned. It never was: the
blocking send mapped a refusal to null and still answered `true`. A send that throws before SES (the mail-problem
read failing) did answer `false`, and the payment trail then said the mail was not sent; it now answers `true`,
and the EMAIL audit's FAILURE record, written by the background send, is where that mail shows as unsent.

## REST (`api/StorefrontResource`, `api/StoreResource`)

The wire contract is `api-contract.md`, "Store"; the tenancy review of the anonymous surface is
`discover-tenancy-review.md`, "Storefront". Both resources are registered explicitly (`TripApiApplication`,
`ApiSurfaceTest.RESOURCES`), share one media type (`ApiMediaTypes.STORE_V1`), map by hand to allow-list DTOs
(`StoreDtoMapper`: no model object is serialized) and name ONE organization in every call. Their shared gate is
`StorefrontResource.served(access, orgId)`: the store is OPEN and the request's host reaches the organization
(`ListingScope.reachable`). Every miss is the same 404.

| Route | Who | Answers |
|---|---|---|
| `GET /api/storefront/{orgId}` | anyone | the store's public settings, its open pickup locations and every product anyone may buy; `public, max-age=60` |
| `GET /api/storefront/{orgId}/products/{productId}` | anyone | one such product, by id or slug |
| `GET /api/storefront/{orgId}/quote?cart=&pickup=` | anyone | the cart priced as `Viewer.anonymous()` (`StoreCartCommands.quoteFor`); `no-store` |
| `POST /api/store/{orgId}/quote` | signed in | the cart priced for the caller (`StoreCartCommands.quoteOf`) |
| `POST /api/store/{orgId}/checkout` | signed in, with the CSRF header | `StoreCheckoutCommands.startOutcome`: the payments API's start body plus `orderId` and `orderNumber` |
| `GET /api/store/orders?org=` | signed in | the caller's own orders with that organization |
| `GET /api/store/orders/{orgId}/{orderId}` | the buyer or the store's staff | one order |

- **The storefront never asks who is calling.** It is not `@TripApi`, its path is in `SessionlessPaths`, and its
  `StoreAccess` is built on a caller source that THROWS, so a change that makes a read there depend on the caller
  fails at once. Products are read as `Viewer.anonymous()`: ACTIVE, of `EVERYONE` visibility, with a variant on
  sale. A signed-in caller gets exactly the anonymous answer, which is what lets the response be public. GET
  only, and rate-limited per address (`PublicRateLimiter.forStorefront()`: `KnownSettings.STORE_RATE_LIMIT`
  requests per `STORE_RATE_WINDOW_SECONDS`).
- **Checkout** builds the assent only when `acceptTerms` is true, requires `expectedTotalCents` and an allowed
  `returnUrl`, and maps a `Refusal` to its status: 401 for nobody signed in, 403 `SANDBOX_NOT_ALLOWED`, 409
  `STORE_CLOSED` / `TOTAL_CHANGED` / `OUT_OF_STOCK` (quote again), 400 for the rest. A $0 order is completed in
  the same call and answers its completion. Every other start is completed and canceled through the payments API
  (`POST /api/payments/{id}/complete`, `.../cancel`), whose completion writes the order. A REST client holds its
  own cart: the cookie belongs to the pages.
- **Orders** are gated on the host's reach and on the order's own gate, not on the store being open: they stay
  readable after it closes.
- A store order's ledger rows reach the apps through the transactions API with `storeOrderId` and the "Store
  purchases" title; `PUT` and `DELETE` on one answer 409 (`api-contract.md`).

## What the store added to shared code

- **Policies.** `AdminDocKind.STORE_TERMS`, `STORE_REFUND` (`isStorePolicy()`); both are `isPolicy()`, so the existing
  "one live document per kind, fixed title" rules apply, and `WaiverCommands.publishedPolicy(orgId, kind)` reads them
  with no caller gate (it answers nothing for a store that is not available). Titles: `common.storeTerms`,
  `common.storeRefundPolicy`. Their gate and their editing are under `StoreSettingsCommands`, "Policies". The buyer's
  assent (`OrderAcceptance`: both documents' id, version and sha256, the time, the address and the user agent) is
  stored on the order.
- **Audit.** `AuditAction.STORE`, `AuditEventBuilder.TARGET_STORE`,
  `AuditCommands.store(orgId, targetId, succeeded, msg)` with `targetId` = `settings`, `product:{id}`, `order:{id}` or
  (an exported file) `report:{name}`, in the organization's trail: a settings save names old and new values for a
  rate, the tax switch and the open switch; a product save names its price changes; an order's creation and each
  pickup step is a line. Payments stay `AuditAction.PAYMENT`. Turning the store on or off for an organization is an
  `ORGANIZATION` change.
- `MediaCommands.STORE_PICTURES_PREFIX` (`storePictures/`), reserved in `isReservedKey`. Keys are
  `storePictures/{orgId}/{productId}/...`.
- `SessionlessPaths`: `/api/storefront` (anonymous). The signed-in API is `/api/store`, which is NOT sessionless.
- `KnownSettings.STORE_RATE_LIMIT` (`store.rate.limit`, 120) and `STORE_RATE_WINDOW_SECONDS`
  (`store.rate.windowSeconds`, 60), section "Store".
- `StarterTemplates.STORE_ORDER_CONFIRMATION_ID` (`store-order-confirmation`), en, es and hr. Tokens: `buyerName`,
  `orgName`, `orderNumber`, `itemsBlock`, `subtotal`, `taxLine`, `totalPaid`, `paymentMethod`, `pickupBlock`,
  `orderUrl`, `policyUrl`, `sellerBlock`, `captureId`, `paymentDate`. `itemsBlock`, `taxLine`, `pickupBlock` and
  `sellerBlock` are HTML the mailer builds (escape every value in them). `sellerBlock` is the ORDER's `sellerAddress`
  and `sellerEmail`, each after a line break, right behind the template's "Sold by {{orgName}}"; empty for an order
  holding neither.
- `SitePage.BuiltIn.STORE` (`@store`, `common.store`, top level, hideable) after Trips. `SiteMenu.normalize`
  inserts it into a stored list that has none, so there is no migration. `SitePageCommands.storeInMenu(orgId)`
  = `storeAccess.isOpen`; the Menus and Pages replica lists the row only while the store is available.
  `OrgPageBootstrap.STORE_PAGE` reserves the page name `store`.
- `OrgCommands.orgPaymentConfig(orgId)` (the organization and site rungs of the mail/fee ladder, for a payment
  with no trip) and `sendableOrgPaymentFrom(orgId, config)`.
- `OrgPrivNames` holds the privilege and trip-role display names that were in `OrgCommands` (which sits under
  its 3000-line cap: put nothing new there).
- Bundles: every shared bundle (`feedback`, `api`, `labels`, `mail`, `server`, each in en, es, hr) ends with a
  `store` block, grouped under comment banners. A new sentence goes beside its neighbors there, in all three
  files (`i18n.md`).
- `common.finalSale` ("Final sale", beside `common.store`) is the ONE key of those words for the mail and the pages:
  there is no `mail.store.finalSale` (the same English value under two keys fails the pages repo's bundle policy).

## Local data (`FakeStore`)

| Organization | Store | People |
|---|---|---|
| CFPW | available, OPEN, "CFPW Store", MANUAL tax, one pickup location at 8.25% (82500 ppm: State 62500 + Local 20000), Terms of Sale and Refund Policy published, seller address, email and phone | `user2` (Ken) Store Admin, `user4` (Trinity) Store Items |
| Acme | available, OPEN, one product, tax NONE, processor named in its store settings (Acme has no payment default), seller address and email | `user3` (Kevin) Store Admin |
| Beta, Gamma, others | not available | none |

CFPW's products, all ACTIVE: Pilgrim Hoodie (CLOTHING; Size S to 2XL by Color Navy / Heather Gray; $42.00, was
$48.00; 2XL Heather Gray not sold; order window closes three months after the seed; "Handed out at the
airport"; final sale), Olive Wood Rosary ($18.00, GENERAL), Trip Journal ($14.95, BOOK), Spring Demo Trip
T-Shirt (CLOTHING; S to XL; $20.00; TRAVELERS of `FakeData.FAKE_TRIP_ID`). No picture is seeded. Ids are fixed
constants on `FakeStore` (`HOODIE_ID`, `HOODIE_M_NAVY_VARIANT_ID`, `HOODIE_UNSOLD_VARIANT_ID`, ...).

## Tests

Tests: see the classes named `Store*Test`. None exists yet. What covers the store today:
`SerializationCompatibilityTest` reads the golden `.ser` file of every `model/store` class, and `ApiSurfaceTest`
pins the two resources' registration and the storefront's anonymous surface. The `org.paulsens.trip.store` package
is pure by design (no DAO, no request) so that the quote, the tax arithmetic, the cart codec and the report folds
can be golden-tested the way `CheckoutPricingTest` tests pricing. The whole suite runs in local mode on
`FakeStore`'s seed above; the browser tests are in the pages repo's `webtest/`.

## Not built yet

Each has its seam or its place; none has code.

- **Inventory**: only `InventoryMode.NONE` (`NoInventory` always has stock). The four hooks are called already.
- **Shipping**: only `FulfillmentMode.PICKUP`. A variant already collects weight and dimensions for it.
- **Stripe Tax** (or any tax service): a third `TaxMode` behind `TaxCalculator`. It bears a fee, so an
  organization would opt into it.
- **Native app screens**: the REST API and its contract exist; the apps have no store screens.
- **Discount codes.**
- **Registration cross-sell**: offering trip gear while registering.
- **Donation with a gift**, and pay-what-you-want.
- **A featured-products content section** for an organization's pages, and a "Gear for this trip" block.
- **Staff-entered cash sales**: every order is paid through checkout.
- **Tax-exempt buyers.**
- **Abandoned-cart mail**: the cart is a cookie, so the server knows no cart to write about.
- **Per-category journal lines**: the QuickBooks journal has ONE sales line per day; the category detail is the
  lines file.
- **"Choose from Albums" for product pictures** (the last bullet but one under `StorePictureCommands`).

## Traps

- **A lost trip's id.** Nothing rewrites a product when one of its trips is deleted, or moved to another
  organization (there is no store write on either), so `tripIds` may name a trip that is not this organization's
  any more. Every reader counts only the trips that still ARE this organization's (`StoreCatalog.liveTripIds`,
  or the viewer's own trips, which hold no deleted trip): such a product is no trip gear, shows no `TRIP_GEAR`
  badge, and a `TRAVELERS` product whose every trip is lost is seen by nobody. The lost id is dropped by the
  product's next `saveDraft` or `setStatus` (the audit line says how many). It is never the "only this
  organization's own trips" refusal: that stays for another organization's trip that somebody ADDS, which is
  one the stored row does not already name (`StoreProductDrafts.openedTripIds` for the editor's list, the
  stored row itself for the save). A `TRAVELERS` product with no trip left is refused a save and activation
  with its own sentence (`feedback.storeProducts.travelersTripGone`: the trip it named no longer exists), which
  `problems` lists on the Trips tab, so staff choose another trip or change who can see it.
- `Payment.order`, `Transaction.storeOrderId`, `StoreOrder.refunds` and `StoreSettings.sellerAddress` /
  `sellerEmail` / `sellerPhone` are setter-populated. Any code that REBUILDS a `Payment`, a `Transaction`, a
  `StoreOrder` or a `StoreSettings` through a constructor or builder drops them; copy with the setter, or change
  a fresh read.
- A rate is parts per million everywhere (`ratePpm`, a level's `ppm`). It is never a percent and never basis
  points; convert and print only through `store/TaxRates`.
- A build from before this feature reads `@store` as an unknown reserved menu row and keeps it hidden, and
  drops `Payment.order` when it rewrites a payment row. Opt the first organization in only after the old task
  is gone.
- `getStoreOrdersOfBuyer` spans organizations. Filter by `orgId` before anything reaches a page.
- A read right after a write can be stale in production: pass along the object just saved.
- `OrgCommands` is under its 3000-line cap (checkstyle `FileLength`) by a dozen lines. New store code goes in
  the store's own classes.
- Never loosen `TransactionsCommands.tripProblem` for a store row: the store's own check, `storeRowProblem`,
  stands beside it and is asked first.
- A deleted trip's id stays in `StoreProduct.tripIds` until the product is saved from its editor; meanwhile the
  product cannot be made ACTIVE and a `TRAVELERS` product is visible to nobody (the last bullet under
  `StoreProductCommands`).
- `StoreCartCookies.write` does not check the HTTP method. A cart writer called while a GET renders sets a
  cookie on an anonymous GET, which fails the deploy's green check.
- `storeCheckout.cancel` can end with the order RECORDED: when the processor already holds the money, giving the
  payment up finishes it.
- `StoreAccess.isOpen` is kept for the request. A writer of anything it reads calls `settingsChanged(orgId)`.
