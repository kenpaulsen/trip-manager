# Trip expense report

What a trip actually spent, against the cash advanced for it: one shared report per trip, edited by the same
people who edit the trip's [budget](budget.md). Web page `admin/reports/expenses.xhtml` (private repo), bean
`#{expenses}`, REST `api/ExpenseReportResource`; built the way every app-reachable feature is, so the apps can
use it later without a second implementation.

## Why it exists

Trip leaders settled their spending in the "Expense Report" tab of the `2026-09-HolyAngels` Google Sheet: a
header (name, event, dates, the cash advance, a rate per foreign currency), one row per expense (date,
category, description, an amount in EUR, BAM or USD, the dollar actual, a budget column, a receipt column,
notes), a total, and "DUE TO CFPW (to leader if negative)". That tab is the oracle: `ExpenseMathTest`,
`ExpenseCommandsTest` and `ExpenseReportPwIT` reproduce it to the cent. What the sheet could not do is see the
budget it was spending against, or keep the receipts.

## Owner decisions (2026-10-26)

- One report per trip, shared; editing stays open in every state.
- One currency per expense: a payment made in two currencies is two expenses. (The sheet's one mixed row, bus
  driver tips of 40 EUR + 200 KM + $20, is three lines in the oracle.)
- The expense categories are their own list: Transportation, Guide, Supplies, Tips, Scholarships, Leader
  expenses, Lodging, Postage, Meals, Other.
- The budget table lists EVERY budget line (shared, per person, lodging) and an expense may match any of them.
- A Submit stamp (who, when) and a Draft / Submitted / Partly paid / Overpaid / Settled status. The status follows
  the MONEY (owner, 2026-12-18): Settled is a zero balance on a submitted or paid report, with or without a payment.
  Until then "Paid" meant "every expense is ticked on a payment", so a report whose cash advance covered everything
  stayed Submitted forever unless someone recorded a $0.00 payment.
- Each expense is Claimed or Paid separately (owner, 2026-12-18). Claimed counts in the balance. Paid separately (the
  organization paid it directly, or it was already reimbursed) still counts as spent (trip cost, budget vs actual)
  but is left out of the balance. History: the first was "Not paid" until 2026-10-30 (it confused the people who HAD
  paid, out of pocket), then "Not yet reimbursed", which went stale once payments were recorded and never fit
  spending from a cash advance. The second was two statuses, "Paid by organization" and "Already reimbursed": nothing
  ever computed told them apart, and "Already reimbursed" read like the report's own recorded payments. The two
  stored values remain (`ORG`, `REIMBURSED`) and read as one.
- A settled balance is said in WORDS (owner, 2026-12-18): "Settled", with "No payments outstanding" under it, because
  "Settled $0.00" was read as "$0 has been settled", the opposite. The treasurer's mail prints the word with no
  amount beside it; the page's and the PDF's last row keep the amount in its own column.
- The cash advanced is a WORKSHEET (asked 2026-10-30), not one number with a note: several advances per trip, of
  five kinds (Cash advance, Credit applied, Cash given by participant(s), Money returned / transferred, Other),
  each in its own currency with an optional date, a free note and the kind's own question (who gave it, where the
  credit came from, who it went to, which participants). Money returned is SUBTRACTED. The report's cash advance
  is their signed sum. A participant entry for ONE person may record a Payment transaction for them, once, and
  only when a finance admin asks; the ledger is never touched again from the report, a later edit or delete only
  warns. Stored as a typed list on the report; the old `cashAdvanceCents`/`cashAdvanceDetails` were dropped
  (production held no reports).
- Payments (asked 2026-10-26): a finance admin records each payment against the expenses it settles, with the
  amount, how, the date and a note. The amount is free and signed (the advance can make it less, zero or
  negative). They REPLACE the report's old "Paid on" / "How it was paid" fields. Only site admins and
  `tripFinAdmin` holders record them: a trip manager is usually the one being paid.
- Receipts belong to an expense or to the report itself (a cash-advance slip, a statement).
- One receipt may be on SEVERAL expenses, and on the report too (asked 2026-12-18: a card statement with a few
  charges circled, each entered as its own expense). It is uploaded once and attached wherever it applies.
- Receipts are stored in the media bucket but served ONLY through the app, behind the report's view gate.
- A read-only print view now; a PDF later.

## The model

| Type | What it is |
|------|------------|
| `model/TripExpenseReport` | ONE row per trip: `submittedBy` (free text, pre-filled with whoever started it), `submittedById` + `submittedOn` (the submit stamp), `paymentInstructions`, `advances` (the worksheet), `currencies`, `lines`, `payments`, `receiptIds` (report level), `orgId`, `createdBy`, `created`, `version`. `getStatus()` is derived, never stored |
| `model/AdvanceEntry` | One worksheet line: `id`, `type` (`AdvanceType`), `date` (optional), `currency` (USD by default), `amountMinor` (a MAGNITUDE in hundredths of its currency; the type carries the sign), `note` (up to 2000), `fields` (name-value map of the type's own answers: `from` for CASH, `source` for CREDIT, `to` for RETURNED; extensible), `personIds` (PARTICIPANT), `transaction` (`RecordedTransaction`: `txId`, `personId`, `amountCents`, `recordedOn`; null until a payment was recorded) |
| `AdvanceType` | CASH "Cash advance", CREDIT "Credit applied", PARTICIPANT "Cash given by participant(s)", RETURNED "Money returned / transferred" (the one reverse kind, sign -1), OTHER |
| `model/CurrencyRate` | `code` (three letters, upper-cased), `perUsdMicros` (foreign units per ONE dollar, in millionths: 0.83 EUR is 830,000), `note`. USD never has a row |
| `model/ExpenseLine` | `id`, `date` (null reads "Various"), `category` (a `SpendCategory` id of the trip's organization) and `categoryPart` (its sub-category under a Split category, or null), `description`, `currency` (USD by default), `amountMinor` (hundredths of the line's own currency), `budgetLineId` (a `BudgetLine` or `BudgetLodgingLine` id, or null), `note`, `receiptIds`, `paidStatus` (`ExpensePaidStatus`, NOT_PAID by default) |
| `model/ExpensePayment` | `id`, `date`, `amountCents` (SIGNED: positive paid to the submitter, negative paid back to the organization), `method`, `note`, `lineIds` (the expenses it settles; may be empty, a pure settlement of the balance), `recordedById`, `recordedBy`, `recordedOn` |
| `ExpensePaidStatus` | NOT_PAID ("Claimed", no chip), ORG and REIMBURSED (both "Paid separately", label and chip). The page's menu offers NOT_PAID and ORG; a line stored REIMBURSED opens as ORG and `saveLine` keeps its stored value while it stays paid separately |
| `SpendCategories` | The organization's categories, shared with the budget: `docs/budget.md`, "Categories". A budget line implies its own category and, while that category is still Split, its sub-category; a lodging line Lodging; a per-person line its category when it names one, else the catch-all (`ExpenseCommands.categoryOf`) |
| `ExpenseStatus` | DRAFT, SUBMITTED, PARTLY_PAID, OVERPAID, PAID (labeled "Settled"), from `ExpenseMath.status`: Settled when nothing is due either way on a report that is submitted or has a payment, and no rate is missing; else, with payments, Overpaid (they went past what the submitter was owed) or Partly paid; else Submitted once stamped, else Draft |

The rate runs the way the sheet wrote it ("USD / EUR 0.83"), with the inverse ("1 EUR = $1.2048") shown
beside it. Every dollar figure is DERIVED on read and never stored, so fine-tuning a rate later re-prices every
expense in that currency. Money is long hundredths in the model and `Double` in forms; the constructors
normalize like the budget's.

`trip_expense_reports` (PK `tripId`, no index) is `dynamo/ExpenseReportDAO`, the `BudgetDAO` shape exactly: a
`PointCache` (`CacheKeys.EXPENSE_PREFIX`, `DAO.CacheScope.EXPENSE`), a versioned conditional put (version 0 may
only create), "Saved by someone else: reload the page and try again." on a lost race, a 350 KB guard. Caps: 300
expenses, 20 currencies, 40 receipts per expense, 60 at report level, 100 payments, 100 worksheet entries.

## Formulas (`pay/ExpenseMath`, HALF_UP to the cent)

| Quantity | Formula | Sheet oracle |
|---|---|---|
| usd(line) | USD: the amount; else amount × 1,000,000 / perUsdMicros; a currency with no rate counts $0 and the page warns | 23 EUR → 27.71; 220 EUR → 265.06; 800 KM → 481.93; 200 KM → 120.48 |
| advanceUsd(entry) / advanced | sign(type) × usd(entry), the same rate rule; advanced = Σ over the worksheet, SIGNED (it can be negative) | Cash 45,765 + Credit 200 + 83 EUR from a participant (100.00) − Returned 300 → 45,765.00 |
| total | Σ usd | 55,560.95 |
| paid separately / claimed | Σ usd of the ORG and REIMBURSED expenses (`paidSeparately`) / Σ usd of the NOT_PAID ones (`outOfPocket`, the older name) | with 220 EUR org-paid and 200 KM reimbursed: 385.54, 55,175.41 |
| due | advanced − claimed; positive is owed to the organization, negative to the submitter | −9,795.95 on 45,765.00 (nothing paid separately); −9,410.41 with the two above |
| payments / still due | Σ signed payment amounts / due + payments: the BALANCE the page shows, unsigned beside who it is due to | −9,410.41 + 9,000.00 → "Still due to Ken Paulsen" 410.41 |
| settled | still due = 0, AND submitted or paid against, AND no missing rate (a fresh draft balances at zero too) | |
| coverage (the bar) | paid separately; by the advance = clamp(advanced, 0, claimed); by payments = clamp(payments, 0, claimed − by the advance); still owed = the rest of claimed. These four are never negative and add up to the total. Due back = max(0, still due): an unspent advance or an overpayment, drawn apart | |
| budgeted(line) | a typed line: `BudgetMath.payableCents` (a line of a Split category typed as two parts counts only its individual costs: its shared trip costs are spent through the lines that list them; a per-person line × people); a lodging line: its hotel COST | |
| spent(line) / remaining | Σ usd of the expenses matched to it / budgeted − spent (red when negative) | |
| Not in budget | Σ usd of unmatched expenses AND of expenses whose budget line was deleted, so the Spent column always adds up to the total | |
| per currency | lines, foreign total, USD total (line by line) | 283.00 EUR = $340.96 |

## Receipts

`action/ExpenseReceipts` (`#{expenseReceipts}`) stores, `ExpenseCommands` links.

- **Accepted:** what the bytes ARE, never the declared type: a JPEG, PNG, GIF or HEIC image, or a PDF
  (`%PDF-`, stored as is). At most 16 MB uploaded. Anything else: "use a JPG, PNG, GIF, HEIC or PDF."
- **Images are capped at 1280 px on the longest side** (`ExpenseReceipts.MAX_IMAGE_SIDE`, owner request
  2026-10-26) by `PhotoProcessor.processWithin`: the aspect ratio is kept, nothing is cropped or enlarged, and
  the EXIF orientation is applied first, so the cap measures the picture as seen. An image already within the
  cap is stored as uploaded (HEIC still becomes JPEG); a larger one is re-encoded, JPEG for JPEG and HEIC, PNG
  for PNG and GIF. An image over 800 px wide also gets a small rendition for the page's thumbnail.
- **Stored:** `receipts/{tripId}/{uuid}.{ext}` (and `-small.{ext}`) in the media bucket, or the static local
  store in local mode; one `MediaItem` row in slot `receipts-{tripId}`, `hidden`, stamped with the trip's org.
  The id is then linked with the report's own versioned put; a refused link deletes the files and the row.
- **Served:** ONLY by `web/ExpenseReceiptServlet`, `GET /expense-receipts/{id}[/thumb]`: not signed in →
  login and back; not a receipt row → 404; may not read the report → 403; else the bytes with `inline`,
  `private, no-store` and `nosniff`. The path never ends in `.pdf` (`PdfRedirectFilter` 301s those to the CDN
  in production only). Every URL in a row, a DTO or the page comes from `ExpenseReceipts.path`, never
  `MediaCommands.publicUrl`.
- **Fenced off from media:** `MediaCommands.getAll` (so every library and picker) skips receipt slots,
  `mayManage` is false for them, `isReservedKey` includes `receipts/`, and `MediaResource` answers 404 for a
  receipt slot or row, even to an admin. And the CDN agrees: `MediaStack`'s bucket policy DENIES CloudFront
  `s3:GetObject` under `receipts/*`, so a receipt's key typed into the media host is 403 (the task role's
  reads are untouched).
- **Uploaded** through the receipt dialog (`WEB-INF/receiptUploadDialog.xhtml`), a `p:fileUpload` in its own
  small multipart form mounted from the template's `uploadDialogs` insert, like the photo dialog; one file at
  a time (`sequential`), because each is a versioned save of the report. Not a `PhotoUploadBean`: that base
  crops, and rejects PDFs. An upload's response re-renders the dialog's list, then `refreshExpenseBody()`
  re-renders the page: the page's figures are computed before the upload's listener runs.
- **Rotated** (2026-10-30) from the receipt's own menu, images only (a PDF has no menu): `rotateReceipt(tripId,
  mediaId, "left"|"right")` → `ExpenseReceipts.rotate`, behind the same edit gate as delete. The object is
  overwritten IN PLACE under its key (the servlet answers `private, no-store` and the CDN never serves receipts,
  so there is no shared cache to invalidate); the small rendition is re-derived from the turned image (minted
  as `{id}-small.{ext}` if the receipt had none, dropped when the turn no longer needs one), and the row's
  `rev` moves on. `ReceiptRow.url`/`thumbUrl` append `MediaItem.getCacheBuster()` (`?r=N`), which is what makes
  the page's own image cache let go of the old turn. A second rotate of the same receipt while one runs is
  refused (`RotationGuard`).
- **Shared** (2026-12-18): the same media id may sit in several lines' `receiptIds` and in the report's own; no
  copy is made and nothing in the model changed. `ExpenseCommands.linkReceipt(tripId, lineId, mediaId)` attaches a
  receipt the report ALREADY holds to one more place; the id comes from the client, so it is accepted only when
  `TripExpenseReport.holdsReceipt` says so (the lists are filled only by an upload into the trip's own slot or by
  this check, which is what keeps another trip's file out of the PDF). The dialog lists the candidates under
  "Already uploaded for this trip" (`receiptChoicesFor`: everything the report holds that this line does not, once
  each, with where it is), and each row of `receiptRowsFor` carries `otherCount` / `usedBy`. Nothing may assume a
  receipt has one home: use `linesWithReceipt` and `receiptIdsOf`, and note `allReceiptIds` repeats a shared id.
- **Deleted** from the dialog through ONE ask, `receiptAskDlg`, whatever the receipt. A row's Delete only names
  the receipt (`viewScope.receiptAskId`); what the ask offers is decided when it RENDERS, from the receipt as it
  is then. Only there: "Delete". Also somewhere else: "Remove from this expense" or "Delete everywhere". The
  first two are `ExpenseReceipts.unlinkReceipt` (off that one holder; the file goes only with its LAST holder, so
  a receipt attached elsewhere since the row rendered is kept), the last is `deleteReceipt` (`remove`: off every
  holder in one save, then the file). Each answer carries its own receipt id (`f:param`) and exists only inside
  the row that matched, so a leftover id from an earlier ask can never be acted on; the id is cleared when the
  ask is answered or cancelled and when the receipt dialog opens. A refusal shows inside the dialog as well as
  in the growl (`receiptMsgs`, `receiptAskMsgs`), and both bean calls publish `keepOpen` so the ask stays up
  (`PageFeedback.refuseKeepingOpen`); `trip-js/receiptAsk.js` opens the ask only when it has an answer to offer.
  There is no `p:confirm` here. A refused removal says which of three things happened: the expense is gone, the
  receipt is no longer attached there (the report still holds it elsewhere), or it is not on this report at all.
  Deleting an expense purges only the receipts nothing else still holds.
- **Kept** by a trip delete, with the report: they are the record of money that was spent
  ([trip-delete.md](trip-delete.md), "Financial history is never destroyed").

## PDF and email

- **PDF** (`action/ExpenseReportPdf`, drawn with the shared `action/PdfSheet`): the page's own `ExpensePage`, section
  for section and in the page's order (details, the cash advanced, currencies, expenses with a Payment column (the row's
  chip) and a Receipts column naming R1, R2..., then budget vs actual, the payments numbered P1, P2..., the totals' rows
  down to the balance, a signature line). The expenses come before the budget in the PDF too (owner, 2026-12-20), with
  the "n expenses have no receipt" line under them. "Download PDF" is the report alone; "PDF with receipts" appends
  them: an index (number, what it is for, file, "image" / "PDF, n pages" / "missing"), then each image on a page of its
  own under its number and each receipt PDF's own pages with its number stamped across the top of the first. A receipt
  on several expenses has ONE number, printed on each of them, and is appended once with everything it is for ("Shuttle,
  Dinner"), so a shared statement never multiplies the attachment. An unreadable or missing receipt is listed, never
  fatal; a character the font lacks prints as "?".
- **Download:** `web/TripMoneyPdfServlet`, `GET /reports/expense-report?trip=[&receipts=true]` (and
  `/reports/budget?trip=` for the budget), the report's view gate; not signed in goes to login, anyone else is
  404. Never a `.pdf` URL (`PdfRedirectFilter`). REST: `GET /api/expenses/trips/{id}/pdf[?receipts=true]`.
- **The treasurer** is the org-overridable setting `finance.treasurer.email` ("Treasurer email", section
  Finance; validated as one address by the new `SettingDef.withEmail()`): an organization sets its own on its
  Configuration page, and the site's value is the fallback. Unset, the page says so and the Submit dialog
  explains where to set it.
- **Emailing** (owner decisions 2026-10-26): the Submit dialog has a box, checked when a treasurer is set,
  "Email the report and its receipts to the treasurer"; an "Email to treasurer" button resends later. The mail
  (`ExpenseCommands.emailTreasurer`) carries ONE PDF, the report with its receipts; when that is over
  `MailCommands.MAX_ATTACHMENT_BYTES` (7 MB, under SES's 10 MB raw limit after base64) it carries the report
  alone and says the receipts are online. From is the site address, Reply-To the submitter, and the report
  records who it went to and when ("Emailed to ... on ..."). A refused email never undoes the submit. The body
  repeats the totals' rows (the trip cost worked down to the balance), one per line, as "label: amount". A label
  that already holds a colon takes a comma instead (`ExpenseCommands.labeled`): Croatian sets a name apart with
  one ("Dug prema: Ann Lee, $340.00"), and a second colon after the name read as a typo.
  `MailCommands.sendWithAttachment` is the first attachment-capable send: raw MIME (`action/RawMime`) over SES
  `SendRawEmail`, with `send`'s local-mode guard, recipient filtering and `EMAIL` audit.

## Privileges

No new privilege, and no second spelling of one: `action/TripFinanceGate` is THE rule for the trip's money
pages, used by both `BudgetCommands` and `ExpenseCommands`. Edit: site admin, `tripMgr@trip`,
`tripFinAdmin@trip`. View: an editor, `tripFinView@trip`, or `viewFinances` in the trip's organization
(org-scoped since 2026-11; `docs/org-admin.md`, "Finance viewers"). Settle (record, edit or
delete a payment; `canSettle`, `ExpenseCommands.canRecordPayments`): site admin or `tripFinAdmin@trip` ONLY, so a
trip manager, usually the one being reimbursed, cannot mark their own report paid. The Reports dashboard's
**Expense Report** card shows for the same people as View (`seeExpenses`).

## The page (`admin/reports/expenses.xhtml`, private repo)

Reached from the dashboard card (`toExpenses`, its number `expenseHeadline`: "$55,560.95 spent" or "No expenses yet")
and from the Budget page (`toExpenses`); back with `reportsDone`, across with `toBudget`, and a print view
(`?print=true`) that edits nothing and ends with the sheet's signature line. Sections: warnings; Report (status chip,
trip dates, the submit line, then the fields for an editor or their values for anyone else; Save details, Submit /
Submit again, Withdraw submission); Cash advanced (the worksheet: a numbered table `#`, Type, Date, From / to, Amount,
USD, Note with a Total advanced row `exAdvanced`; an Add `p:menuButton` whose five items open `advanceDlg` already set
to that kind; Edit / Delete by `advanceId`); Currencies; Expenses (Edit / Up / Down / Delete in
`WEB-INF/expenseLineActions.xhtml`, a Receipts button per expense, and a Payment column with the row's chip: "Paid
separately", or the payment that settles it, "P1"); Budget (budget vs actual, with Not in budget and totals; below
the expenses since 2026-12-19, at the owner's request; a split budget line is budgeted at its individual costs
and says "plus $1,000.00 in shared trip costs" under its name, and a line of a Split category nobody
has split wears "Not split: counted in full", `docs/budget.md`, "Split lines"); Payments (the table, numbered
P1, P2 in the order recorded, Record payment / Edit / Delete for a finance admin); Report receipts; the totals
card.

**The totals card** (owner's pick of the prototype, "Combined", 2026-12-18; built by `action/ExpenseTotals`, which the
PDF and the mail print too). On top, the balance: who it is due to and how much ("Due to", "Still due to" once there
are payments, "Overpaid. Due back to"), or "Settled" with "No payments outstanding", and one sentence on how it got
there ("2 payments recorded, $400.00 in all."). Under it ONE chain: Trip cost, less Paid separately, Claimed (those
two only when something was paid separately), less Cash advanced, less Payments made to the submitter (or plus
Returned to the organization), the balance. A bar above the chain draws how the trip cost was covered, and each
row taken off carries its part's color, so the rows are the bar's legend; money out beyond the trip cost (an unspent
advance, an overpayment) is a striped part at the end. The card it replaced listed "Due to X" above "Payments
recorded" and a separate "Settled $0.00": the first line never moved when a payment was recorded, which read as
"the payments did nothing".

An expense's payment chip is the payment's number and never a date (owner, 2026-12-18): a payment reconciles
expenses, and the cash advance may have paid for them long before. A claimed expense on a settled report may be in
no payment at all (the advance covered it), so its Payment cell is blank. The chip is a button: it scrolls to its
row in the Payments table and marks it for a moment (`resources/trip-js/expenseReport.js`).

The advance dialog (`advanceDlg`) shows the kind's help text and question (`typeHelp`, `partyLabel`): a text
answer for Cash advance (prefilled with the organization), Credit applied and Money returned (prefilled with the
organization; the amount is entered positive and subtracted), a `p:selectCheckboxMenu` of the trip's people for
Cash given by participant(s), nothing extra for Other. Under the people picker: with ONE person and the settle
gate, the box "Also record a Payment transaction..." (`advRecordTx`); with two or more, or for a trip manager,
the manual-step note (`advManualNote`); once a transaction exists, its line (`advTxLine`) and no box. Then the
currency (with the expense dialog's inline "Add a currency..."), the amount (a magnitude, `minValue` 0), an
optional date and a note of up to 2000 characters. The transaction is Payment / category "Payment" / note "Cash
given during the trip", dated the entry's date (today when blank), the USD figure at save time, bound to the trip
and audited exactly as the Transactions page does; it is written AFTER the worksheet save and stamped on the entry
with a second put, so it is never recorded twice. Editing or deleting a stamped entry growls "A payment of $X was
recorded for Y on Z. If the amount, date or person changed, adjust their transactions by hand."

The payment dialog (`paymentDlg`) lists every expense still to be paid as a checklist (plus the payment's own
when editing). The ticked expenses' dollars show above Amount as "Ticked expenses" (`selectedTotal`), for
reference only: Amount is always typed and may be negative (owner, 2026-12-23: ticking used to refill Amount,
which overwrote a figure already typed, and a payment often differs from its expenses because of the cash
advance or a partial payment). A ticked expense must be Claimed and in no other payment.

**An expense in a payment is LOCKED** (owner, 2026-12-19: "Changes after it has been reconciled break the trust we
have with the person responsible for tracking payments"). Until then only its delete and a switch to Paid
separately were refused, and its text and amount stayed editable. Now:

- Nothing of it can be edited and it cannot be deleted (`saveLine`, `deleteLine`: "This expense is in a recorded
  payment: remove it from the payment first."). The page offers neither button on its row, only a lock that names
  the payment; Up and Down stay, because the order changes nothing that was reconciled.
- Its receipts cannot be taken off it: not from its own dialog (`unlinkReceipt`), and not by "Delete everywhere"
  from another place that shares one (`detachReceipt`). New receipts CAN be added and attached, and a photo can
  still be rotated. The dialog says so under its heading (`receiptLockNote`), its rows offer no Delete
  (`ReceiptRow.locked`), and a shared receipt's ask offers only "Remove from here" (`lockedElsewhere`).
- The report's own receipts belong to no expense, so they are never locked.
- The way out is the payment: a finance admin unticks the expense in it, or deletes it, and the expense is as free
  as before. That is on purpose the person who tracks the payments.
- A currency's rate, which sets the dollars of every expense in that currency, is locked once the report is
  submitted (owner, 2026-12-19; withdrawing the submission frees it) and while an expense in that currency is in
  a recorded payment (which a withdrawn submission does not undo). `ExpenseCommands.rateLock` says why; the
  currency dialog disables the rate and shows the reason (`CurrencyForm.rateLocked`), and `saveCurrency` refuses
  a changed rate. A note, and a new currency, change no dollar and are never locked.

The expense dialog asks for the description first (a date picker first would pop its calendar over the menus
when the dialog focuses it), then the date, the budget line (choosing one sets the category to match, still
editable), the category, the currency (choosing "Add a currency..." asks for its code and rate and adds it with
the expense), the amount, the paid status and a note. Refusals show inside the dialog, which stays open (`keepOpen`).

State follows `docs/page-state-and-identity.md`: `requestScope.ep = expenses.reportPage(tripId)` every request
and after every write (`SessionScopePolicyIT` lists it as domain-valued); only the scalar forms (`headerForm`,
`expenseForm`, `currencyForm`, `paymentForm`, `advanceForm`) and the receipt dialog's `receiptLineId` live in viewScope.

## REST (`api/ExpenseReportResource`, `application/vnd.trip.expense-report.v1+json`)

| Method | Path | Body / answer |
|---|---|---|
| GET | `expenses/trips/{tripId}` | `{header, advances, currencies, lines, payments, receipts, summary}`; `receipts` carry their `lineId` (null = the report) and absolute app URLs; a shared receipt is listed once per place, under the one `id` |
| PUT | `expenses/trips/{tripId}/header` | `{submittedBy, paymentInstructions}` |
| POST / PUT / DELETE | `expenses/trips/{tripId}/advances[/{advanceId}]` | `{type, date, currency, amount, party, personIds, note, recordTransaction, newCode, rate}` → `{id, transactionId}`; the edit gate; `recordTransaction` is honored only for a finance admin, one PARTICIPANT person and an entry with no transaction yet |
| POST | `expenses/trips/{tripId}/submit` · `.../unsubmit` | stamps / withdraws; submit is 400 while there are no expenses |
| POST | `expenses/trips/{tripId}/email` | emails the treasurer the PDF with receipts; 400 when none is set or the send fails |
| GET | `expenses/trips/{tripId}/pdf[?receipts=true]` | `application/pdf` |
| POST / PUT / DELETE | `expenses/trips/{tripId}/currencies[/{code}]` | `{code, rate, note}`; a currency an expense or an advance uses cannot be deleted |
| POST / PUT / DELETE | `expenses/trips/{tripId}/lines[/{lineId}]` | `{date, category, description, currency, amount, budgetLineId, note, paidStatus}`; a new code with `rate` adds the currency in the same save; `paidStatus` NOT_PAID (default), ORG or REIMBURSED |
| POST / PUT / DELETE | `expenses/trips/{tripId}/payments[/{paymentId}]` | `{date, amount, method, note, lineIds}` → `{id}`; the settle gate (403 "Finance admin required." for a trip manager) |
| POST | `expenses/trips/{tripId}/receipts?lineId=&name=` | a RAW body (image or PDF), 413 over 16 MB → `{id, url, thumbUrl}` |
| DELETE | `expenses/trips/{tripId}/receipts/{receiptId}` | removes it from EVERY place and deletes the file |
| POST | `expenses/trips/{tripId}/receipts/{receiptId}/attach?lineId=` | attaches a receipt the report already holds to one more expense (no `lineId` = the report); 400 when it is not on this report or already there |
| POST | `expenses/trips/{tripId}/receipts/{receiptId}/detach?lineId=` | takes it off that ONE place; the file goes only with its last place |
| POST | `expenses/trips/{tripId}/receipts/{receiptId}/rotate` | `{direction: "left"\|"right"}` → `{id, title, pdf:false, url, thumbUrl, rev}`, URLs ending in `?r={rev}`; 404 not on this report, 409 already rotating, 422 a PDF |

Writes need the CSRF header and the edit gate (403); a refusal is 400 `VALIDATION_FAILED` with the bean's
reason; an unknown trip is 404.

## Tests

Unit (`trip/`): `TripExpenseReportTest`, `ExpenseLineTest`, `CurrencyRateTest`, `ExpenseMathTest` (the oracle in
`pay/ExpenseOracle`; the status rule and the bar's coverage in every corner), `ExpenseTotalsTest` (the chain, the bar
and the balance in each state and language), `ExpenseReportDAOTest`, `ExpenseCommandsTest` (gates, the oracle on the
page rows, every refusal,
a currency from the dialog, budget vs actual for all three kinds of budget line, submit, paid statuses, payments either
way and with no expense, the settle gate), `ExpenseReceiptsTest` (both renditions, PDFs, refusals, rollbacks, the S3
branch), `ExpenseReceiptServletTest`, `ExpenseReportResourceTest`, `MoneyFormsTest`, `ExpensePaymentTest`,
`ExpenseReportPdfTest`, plus cases in `AuditCommandsTest`, `MediaTenancyTest`, `MediaCommandsPresignTest`,
`MediaResourceTest`, `ModelSerializationTest`, `SerializationCompatibilityTest`, `ApiSurfaceTest`.

Browser (`medjugorje/webtest`): `ExpenseReportPwIT` (the oracle and the print view, a currency from the dialog
then fine-tuned, a matched expense moving its budget line, row commands by identity, receipts uploaded on an
expense and on the report and served only to the report's readers, submitting, an expense paid separately leaving
the balance, payments recorded against ticked expenses then edited and deleted by identity, a payment chip finding
its row, an advance spent exactly settling with no payment and then overpaid, the gate matrix including a
trip manager who may not record a payment), `ExpenseReportRedrawPwIT` (a stale click on any row's opener opens
nothing it should not, and redraws every part of the report but the typed fields), with the card and page added to
`ReportsDashboardPwIT`, `AdminReportsPwIT` and `AuthGatePwIT`.

## Out of scope (for now)

Several reports per trip, a reimbursement split across people beyond the payment instructions text.
