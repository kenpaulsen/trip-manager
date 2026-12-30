---
paths:
  - "trip/src/main/java/org/paulsens/trip/model/**"
  - "trip/src/test/java/org/paulsens/trip/model/**"
---

# Domain model (`org.paulsens.trip.model`)

Lombok-annotated, Jackson-serialized to/from DynamoDB. Core types: `Person` (nested `Person.Id`), `Family`, `Trip`,
`TripEvent`, `Registration`, `RegistrationOption`, `Transaction`, `Creds`, `TodoItem`/`TodoStatus`, `PersonDataValue`,
`Privilege`, `BindingType`, `Config`/`SettingDef`/`SettingSection`, `MediaItem`, `AuditEvent`/`AuditQuery`/`AuditPage`,
lodging (`Accommodation` with inline `RoomType`/`Room`/`FloorMap`, `RoomBlock`, `ReservationOffer` carrying TWO
`RateSchedule`s -- `price` = what a participant pays, the bills; `cost` = what the hotel charges, the Room Invoice, null
= "not set", which REFUSES the invoice (never assumed from the price since 2026-10-26) -- plus `CostExtra`s and an
optional `RatePlan` link; `Reservation` with a `priceConcession` and a `costConcession` (`Concession`, no side field:
the field IS the side); the hotel-owned `RatePlan` (the hotel's cost side only -- no participant price on a plan);
`PricingModel`, `OfferType`; the trip's planning budget `TripBudget` with inline `BudgetLine`s (`BudgetLineKind`
SHARED/INDIVIDUAL, filed under the organization's `SpendCategory` ids, `docs/budget.md` "Categories") and
`BudgetLodgingLine`s that read one of the trip's options LIVE,
`docs/budget.md`; the trip's expense report `TripExpenseReport` with inline `CurrencyRate`s (foreign units per dollar,
in millionths), `ExpenseLine`s (one currency each, optionally matched to a budget line, with a paid status: Claimed,
or Paid separately, which is two stored values with one label; dollar figures derived on read, never stored),
`AdvanceEntry`s
(the cash-advance WORKSHEET: typed `AdvanceType` entries, a magnitude in their own currency with the type carrying the
sign, a `fields` name-value map for the type's own answers, and the one Payment `Transaction` a participant entry may
have recorded) and `ExpensePayment`s (signed, recorded by a finance admin against the expenses they settle),
`docs/expense-report.md` -- `docs/lodging.md` "Price vs cost" before touching any money field; the four legacy flat
price keys still fold on read and mirror on write for one release, `docs/migrations/lodging-price-cost.md`), plus
`model/chat/*` (15 chat types) and `model/deploy/*`. **Accommodations are GLOBAL, not org-owned** -- the one deliberate
exception to the organization tenancy rule, like `Person`; `Accommodation.orgIds` records the orgs USING a hotel and
`tripIds` the trips holding an option there (both written by `HotelUsage` on every offer save), and editing is gated by
the per-hotel `accommodationAdmin` privilege (display "Hotel Operator"), never a field on the row. That exception has
exactly two documented extensions -- the hotel's Availability calendar (counts, dates) and the operator's Trips tab
(trip titles, dates, guest names at THEIR hotel; never a price or a bill) -- `docs/lodging.md` "Roles". **Every type
that can land in viewScope must be `Serializable`** -- a non-serializable one breaks the session save and 500s every
later request (looks like a site-wide outage). `ModelSerializationTest` is the guard.

- Every `Serializable` type pins `serialVersionUID = 1L` (`ModelSerializationTest` sweeps NESTED classes too, so a
  private helper in `model.chat` needs `Serializable` and the pinned-UID comment: `ChatMarkup.Blocks`) and has a
  golden `.ser` read back by `SerializationCompatibilityTest`; when it fails, apply THE RULE in `docs/caching.md`,
  "Sessions" (compatible: keep the UID, regenerate; unsafe for old objects: bump AND regenerate). Verify such a
  deploy with a pre-deploy session cookie. `-Dserialization.regenerate=true` rewrites EVERY `.ser` fixture:
  `git checkout` the unrelated ones so the diff holds only the class you changed.
- **A class that can reach the session must not depend on a constructor having run.** Kryo rebuilds it via
  Objenesis (no constructor; a Map/Collection subclass keeps ENTRIES only), so a constructor-set or `final`
  limit/flag comes back 0/false/null, silently. Seen as PrimeFaces' `LimitedSizeHashMap` with `maxSize == 0`
  (every dynamic image an empty 200), repaired per request by `web/DynamicResourceMap`; it shows only after a
  SAME-image restart (a class-shape change drops the session instead). Test with
  `ReflectionFactory.newConstructorForSerialization` (`DynamicResourceMapTest`).
- `Trip.openToPublic` decides whether a trip is LISTED, not who may open it (owner-confirmed): an unlisted trip
  opens for anyone holding its link, so `canJoin` deliberately ignores the flag (the admin Approve button asks it
  whether someone may be ADDED to an invite-only trip). Do not "fix" `canJoin`. But nothing may OFFER an unlisted
  trip to someone who named none (owner, 2026-11-29): `TripCommands.getTripForUser`'s joinable fallback takes
  listed trips only (`TripResolutionTest.anUnlistedTripIsNeverOfferedAsTheDefault`), and a listing must
  check the flag (the menu and `trip/trips.xhtml` do, through `TripNavCommands.showsInMenu`; the template's
  `trips` list itself is unfiltered). The one exception is somebody with a part in the trip (owner, 2026-12-30:
  somebody running a trip that is not public yet could not find it): `showsInMenu` also lists an unlisted trip
  for a site admin, its roster and whoever manages someone on it, an admin of the trip's own organization, and a
  MEMBER of that organization holding any `TRIP_SCOPED_BASES` role on it (a role counts only for a member of
  the trip's current organization). An org-level grant alone lists nothing.
- A chat URL token leaves trailing punctuation AND marker chars outside itself (`ChatMarkup.URL_TRAILING`).

`Person.privacy` (`PrivacySettings`) holds the owner's field-visibility choices; `PersonDto.redactedFor`
(REST) and `PrivacyView` (pages) are the two enforcement points -- read `docs/privacy-settings.md` before
touching Person field visibility, redaction, or the profile/contacts pages.

Conferences, typed registration questions, trip pages, priced checkout, tickets and check-in all hang off `Trip`,
`RegistrationOption` and `Registration`: their overview is `docs/code-map.md`, and `docs/conference.md`,
`docs/checkout.md` and `docs/checkin.md` are required reading before touching them.
