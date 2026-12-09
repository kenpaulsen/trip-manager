---
paths:
  - "trip/src/main/java/org/paulsens/trip/store/**"
  - "trip/src/main/java/org/paulsens/trip/model/store/**"
  - "trip/src/main/java/org/paulsens/trip/action/Store*.java"
  - "trip/src/main/java/org/paulsens/trip/dynamo/StoreDAO.java"
  - "trip/src/main/java/org/paulsens/trip/pay/StoreMailer.java"
  - "trip/src/main/java/org/paulsens/trip/api/Store*Resource.java"
  - "trip/src/test/java/org/paulsens/trip/store/**"
  - "trip/src/test/java/org/paulsens/trip/model/store/**"
  - "trip/src/test/java/org/paulsens/trip/action/Store*Test.java"
  - "trip/src/test/java/org/paulsens/trip/dynamo/StoreDAO*.java"
  - "trip/src/test/java/org/paulsens/trip/pay/StoreMailer*.java"
  - "trip/src/test/java/org/paulsens/trip/api/Store*Resource*.java"
---

# The Store (`store/`, `model/store/`, the `Store*` beans and resources)

Read `docs/store.md` before changing anything here: it has the design, the owner's decisions and each bean's
methods. These are the rules an edit must not break, each with its reason.

- **One organization per call; no read across organizations.** Every method starts from one `orgId`, every row is
  read by `(orgId, id)`, and nothing lists, sums or mixes organizations: no cross-organization catalog, search,
  cart or count. Organization is the tenancy boundary, and a catalog or cart that spans sellers is what would make
  the platform a marketplace facilitator. `DAO.getStoreOrdersOfBuyer` is the one read that spans organizations
  (a person's own orders): filter by `orgId` before anything reaches a page.
- **The store is opt-in, and availability has no bypass.** `StoreAccess.isAvailable` (`Organization.optInFeatures`)
  is asked at every use, for site administrators too; `setStoreAvailable` is the field's only writer. The two
  store privileges are outside the allow-list (`PrivilegeCommands.OPT_IN_BASES`), because a never-set allow-list
  allows everything. Ask `StoreAccess` for every gate; do not re-derive one.
- **Store ledger rows are system rows; never loosen `TransactionsCommands.tripProblem` for them.** An order's
  rows carry the organization and `Transaction.storeOrderId` and NO trip (merchandise stays off a trip's books).
  They are written from the order and rewritten from it on every re-record, so a hand edit is either undone or
  leaves the ledger disagreeing with the order and its tax record: `storeRowProblem` refuses it, and is asked
  before `tripProblem`.
- **`Payment.order` and `Transaction.storeOrderId` are setter-populated** (so are `StoreOrder.refunds` and
  `StoreSettings.sellerAddress` / `sellerEmail` / `sellerPhone`). Rebuilding a row through a builder or a
  constructor DROPS them, and a payment without its order records money with nothing bought. Copy with the
  setter, or change a fresh read.
- **The organization absorbs the processing fee: never payer-pays.** A store payment is `FeesPaidBy.ORGANIZATION`
  with no donation line. A fee added at the payment step is a surprise fee to the buyer (the owner's legal
  reading, `docs/store.md`), and the capture's gross check relies on the charge being the quote's total.
- **Conditional puts only; no JVM lock; orders are never deleted.** Two tasks run during a deploy, and the return
  page, the webhook and an admin's Finish may finalize one order at the same moment: an order is created once
  (`attribute_not_exists`) and every other write is a versioned put on a fresh read. The `synchronized` in
  `StoreProductDrafts` guards the heap map of editor drafts, never a stored row: it is not a precedent. An order
  is the record of a sale and its tax: there is no delete path and none may be added.
- **Each seam has its call site; add no second one.** `StoreQuotes.quote` is called by
  `StoreCartCommands.priced` alone (one price for the cart, both REST quotes and checkout);
  `TaxCalculator.compute`, `InventoryModule.availability` and `FulfillmentModule.options` by `StoreQuotes.quote`
  alone; `reserve` by `StoreCheckoutCommands.startOutcome`; `commit` by `StoreOrders.finalizeOrderAs`; `release`
  by `StoreOrders.released` and a full refund. A module is chosen in `StoreModules` only. A second call site is
  how two pages come to disagree about a price or a stock count.
- **A rate is parts per million, and a stored order's tax is never computed again.** `ratePpm` is never a percent
  and never basis points; convert and print through `store/TaxRates` only, and never divide a rate in EL.
  Checkout snapshots the quote onto the pending order; finalize, refunds and reports use the stored figures,
  because the buyer is charged the tax they were shown and the tax return must match the orders.
- **The cart cookie is never written on a GET.** The deploy's green check fails on a `Set-Cookie` answered to an
  anonymous GET, and `StoreCartCookies.write` does not check the method itself. Stale lines are shown and removed
  by a command. The one sanctioned exception is the signed-in checkout return page putting a given-up payment's
  cart back. `StoreCartCookies` is the cookie's only reader and writer.
- **Checkout refuses a total the buyer did not see.** `startOutcome` re-reads uncached, re-prices, and refuses
  when the total differs from `expectedTotalCents` or the assent does not name both published policies. Never
  charge a client-supplied price, and never start a payment from a cached quote.
- **New store code never goes in `OrgCommands`.** It sits a dozen lines under checkstyle's 3000-line
  `FileLength` cap, which fails the build. Put it in the store's own classes.
- **Every sentence is in en, es and hr.** The quote's problem, notice and exempt keys are built at run time
  (`feedback.storeCart.problem.{CODE}` and the like), so `BundlePolicyTest`'s literal-key scan does not see a
  missing one: a new code needs its line in all three files (`docs/i18n.md`). The CSV headers stay English.
