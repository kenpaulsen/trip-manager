# Shared itineraries -- read before touching who may see another person's itinerary

The people on a trip can see one another's itineraries: which events each person is on, as the TRIP describes
them. Never a person's private note, room, stay dates or registration. Backend and website 2026-11-01; the iOS
and Android apps build on the same REST contract.

## Two switches, both required

| Switch | Where | Default |
|---|---|---|
| `Trip.itinerarySharing` | `trip/edit.xhtml` "Share itineraries?" (gate: Editor Admin, org admin, site admin) | **on** for a new trip, **off** for a new conference, **off** for every trip that existed before 2026-11-01 |
| `PrivacySettings.shareItinerary` | `account/person.xhtml` Privacy fieldset; `PUT /api/people/{id}` `privacy.shareItinerary`; the apps' Profile "Who can see" section | **shared**, for every person |

- The trip flag is a nullable `Boolean` where **null means OFF** (the reverse of `chatEnabled`), so every
  existing trip stays private with no migration. A new trip gets an explicit value from
  `TripCommands.stampCreationDefaults`, called by BOTH create paths (`createTripFor` and `POST /api/trips`).
  Changing the kind later never flips it.
- The person's choice is GLOBAL: one switch for all their trips, now and later, which the help text says.
  It is stored inverted as a primitive (`itineraryHidden`): Kryo runs no constructor, so session state written
  before the field existed comes back `false`, which must read as shared, never as opted out.

## The rule: `ItineraryAccess.of(viewer, viewerPerson, trip, subject, orgAdmin)`

THE one rule. The website (`#{sharedItinerary}`, `SharedItineraryCommands`) and the REST roster and endpoint
all call it. It answers `FULL | SHARED | NONE`, first match wins:

1. **FULL**: the person themselves, their family manager (`managedUsers`), a Trip Manager (`tripMgr`) of the
   trip, a site admin. Neither switch matters.
2. **NONE**: the subject is not on `Trip.people` (a pending registrant is never seen), the trip does not share
   itineraries, or the subject opted out.
3. **SHARED**: the viewer is on the roster, holds `tripView`, or administers the trip's org.
4. **NONE** otherwise.

A Trip Viewer and an org admin are deliberately fellow travelers, not admins (owner decision 2026-11-01). Before
this, `tripView` opened anyone's full itinerary page. `ItineraryAccessTest` pins the matrix.

**Not covered:** every trip member still receives each event's `participants` list over REST, so a determined
client could reconstruct anyone's itinerary. The owner chose to leave that as it is (2026-11-01). The switches
govern the itinerary VIEW.

## Why a peer gets a separate row type

A shared itinerary is never "the full page with parts hidden". The full rows (`LodgingViews.ItineraryRow`) carry
the private note, reservation, room and stay dates. A peer page that reused them would leak the next
person-specific field someone adds without a matching `rendered=`. Peers get
`SharedItineraryCommands.SharedItineraryRow` (web) and `TripsResource.sharedEventDto` (REST), which have no field
for any of it. This is the same reasoning as `PersonDto.redactedFor`'s whole-record rebuild.

What a shared row does carry is what the TRIP's event says, the same for everyone on it. Since 2026-12-26 (owner
decision) that includes a FLIGHT's route as its event records it: the From and To airport codes, the airline and
flight number (one typed field) and the duration (`TripEvent.Detail`, filled by the flight editor; a flight typed
as free text has none, and its title and notes say what they always said). A seat, a reservation and a room are
the person's, and still have no field. A ground leg's From, To and carrier are NOT on the shared row: the owner's
decision named flights. The REST endpoint already sent an event's `details` and does not serialize
`SharedItineraryRow`, so the web row gaining fields changed no wire shape.

## The pages, day by day

Both pages draw the schedule as a printed program: one panel per date from the first event to the last (a date
with nothing on it is a day too), a day picker beside them, each event a line with its time, its type, its title,
its route and its notes. `action/ItineraryDays` is that shape, for both pages:

- `ItineraryDays.group` sorts lines into `Day`s. A flight or ground leg that lands on a later date than it leaves
  also puts an `ARRIVE` mark on the day it lands, so that day says so by itself.
- `Day<T>` is generic over the line and holds only its own page's type. The full page's lines are
  `ItineraryLine` (`#{itineraryPage.days(planRows, theTrip)}`, a `lodging.itineraryRows` row plus its event's route
  and the names of the people on it): they carry the note, the room and the stay, a reserved stay leaves a
  `CHECKOUT` mark on its last day, and each night of it is named under its day. The shared page's lines are
  `SharedItineraryRow` (`#{sharedItinerary.days(theTrip, person.id)}`), so its days can name none of that.
- Both pages draw the schedule from one template, `WEB-INF/tripDays.xhtml` (pages repo), since 2026-12-27. Until
  then each had its own copy, for fear that a fragment drawn for both would read the full page's lines; the
  copies drifted instead, and the separate ROW TYPE is what prevents the leak, not separate markup. The rules
  that keep it so:
  - `tripDays.xhtml` may read only what `SharedItineraryRow` has. The one thing the full page's line has more
    of there, the carrier, is behind the template's `showCarrier` param, which the shared page passes false.
  - Anything about the PERSON (their stay, the people on an event, the private note, where they sleep) is
    written in `itinerary.xhtml`, in its `lineMore`, `lineSide` or `dayFoot` define. The shared page defines
    only `lineMore`, for the event's notes.
  - A field is never added to `SharedItineraryRow` to satisfy the template. If the template wants something
    the shared row lacks, it goes behind a param or into a define.
- The repeat variable is `plan` on both pages and the notes are written as `#{plan.notes}` and `#{plan.privNote}`
  on purpose: the pages repo's `UnescapedOutputPolicyIT` knows a cleaned note by that expression. Both values are
  cleaned where the rows are built (`LodgingItinerary.plainRow`, `SharedItineraryRow.of`).

**"Now" is the browser's (owner decision 2026-12-26).** While the trip is on, the page marks today's day, the event
going on and the one up next, dims what is over and scrolls today into view. An event's times are clock times at
the place it happens and have no zone, and the traveler reading the page is there, so the page writes each line's
start and end as plain local stamps (`data-trip-start="2027-05-17T13:20"`) and
`resources/trip-js/tripItinerary.js` (pages repo) compares them with the browser's own clock. The server's clock
is never used for it. Someone reading from home during the trip sees the marks hours off; nothing can convert a
time that has no zone. Before and after the trip nothing is marked, a past day is dimmed and never hidden, and
with no script the page is the whole schedule.

## Surfaces

- **Web**:
  - `trip/sharedItinerary.xhtml?trip=&id=` is the read-only page. A FULL viewer is redirected to
    `itinerary.jsf`; NONE goes home with one message, whatever the reason. Its days are
    `sharedItinerary.days` ("The pages, day by day").
  - `trip/itinerary.xhtml` and `itinerary-print.xhtml` gate on `tripMgr`; `defaultAuth` adds self, manager and
    site admin. A SHARED viewer landing on `itinerary.jsf` is redirected to the shared page instead of being
    refused.
  - `trip/tripContacts.xhtml` links each person's panel through `sharedItinerary.itineraryUrl`. It shows the
    full page, the shared page, or no link, never a link that then refuses.
- **REST**:
  - `GET /api/trips/{id}/roster` gives each person `itinerary` (`FULL`/`SHARED`/absent) and `contact` for THIS
    viewer.
  - `GET /api/trips/{id}/people/{pid}/itinerary` returns the shared events, or 403 `ITINERARY_NOT_SHARED`.
  - FULL viewers use the existing `?personId=` reads.
  - See `docs/api-contract.md`.
- **Apps**:
  - A People card on the trip's Overview opens the People list: the trip team first, then travelers.
  - A person opens a person screen with their contact details shown directly. The details are left out when
    `contact` is absent. An "Itinerary" row appears when `itinerary` is present: FULL opens the regular
    itinerary as that subject, SHARED opens the read-only shared one.

## Contact details

The roster's `contact` follows the web contacts page exactly (`PrivacyView`, through `api/RosterContact`):
- each person's shared fields reach a fellow traveler;
- city carries state, and street carries zip;
- an admin (Trip Manager, org admin, site admin) also gets the withheld fields, named in `masked`, which the apps
  show behind a tap like the website's mask;
- a family manager sees everything.

The block is absent when there is nothing to show, so the app offers no contact details for that person.
