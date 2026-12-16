# Airports

One list of airports, for every organization: each row is an airport's three-letter code, its name and the time
zone its clocks keep. A flight's From and To are picked from it in the trip editor's event dialog, and the
departure airport's zone is what turns a flight's departure time (a clock time with no zone) into a moment for
the messages timed around each traveler's first flight (`docs/reminders.md`, "Flight times").

## Why a list (owner, 2026-12-16)

Before the list, the flight editor asked for the airport code and then, separately, for the departure time zone.
An airport has one zone, so asking for both said the same thing twice and let them disagree, and every new flight
asked again. Now the zone is chosen once, when the airport is added, and every flight from that airport uses it.

## Who adds, and who it belongs to

- **One list for all organizations.** An airport's zone is a fact about the airport, not about who flies from it.
  This is a deliberate exception to organization tenancy, like hotels and people (`docs/lodging.md`, "Roles").
- **Anyone who can edit a trip's flights may add an airport** (the owner's choice), from the event dialog's
  "Add an airport": code, name and time zone. Every add is audited (`AuditAction.AIRPORT`, target `airport`).
- **Nothing in the app changes or removes an airport.** A row is only ever created (a put conditional on the code
  being new; two people adding the same code at once keep the first), so a zone cannot change under the flights
  that rely on it by accident. A correction is an out-of-band write to the table followed by
  `DAO.invalidate(CacheScope.AIRPORT)` (`trip_invalidate_cache airport`, `scripts/lib/cache-invalidate.sh`). Since
  the sweep reads the list itself, a corrected zone counts for every flight at once.

## The table: `airports` (PK `code`)

| Attribute | |
|---|---|
| `code` | the IATA code, upper case: the key |
| `content` | the `model/Airport` JSON: `code`, `name`, `zone` (an IANA id), `addedBy` (a person id), `addedAt` |

`dynamo/AirportDAO` keeps the whole table in one cache hash (`CacheKeys.AIRPORT_*`), the way organizations are
kept: every picker and the message sweep read it. The table is CDK-declared (`AppStack`, with PITR).

## The flight editor

- From and To of a FLIGHT are `p:autoComplete` pickers over `#{airports.complete}`; a ground leg's From and To
  stay typed places. The pickers hold the text they show ("SJJ, Sarajevo International"), and the save takes the
  code from what comes before the first comma (`Airport.codeIn`), so typing a listed code without picking it
  counts too.
- `TripCommands.saveEventForm` refuses a flight whose From or To is not a listed airport
  (`feedback.tripCommands.flightAirportsUnlisted`) and stores the bare codes. It also copies the departure
  airport's zone onto the event (`TripEvent.Detail.FROM_ZONE`) for readers of an event's details (the native
  apps); the app itself reads the list.
- A flight saved before the list keeps its typed text until someone edits it: it opens showing what it said,
  and its Apply asks for listed airports.
- The "Add an airport" link beside each picker opens a panel for that field (`TripEventForm.airportFor`), with the
  typed code carried over when it looks like one. Its Add (`airports.addFor`) adds the airport, or finds it
  already listed with the same zone, fills the field and closes the panel; what is wrong shows inside the panel,
  including a code already listed with ANOTHER zone (`feedback.airports.listedOtherZone`: the listed zone stays,
  and a correction is a site admin's out-of-band write). Its fields are
  not `required="true"`: inside the one page form they would block every other submit.

## Departure moments

`FlightTimes.leavesAt` reads the departure airport's zone from the list, and falls back to a zone stored on the
flight (`FROM_ZONE`, the time-zone menu the editor had from 2026-12-15 until the list). A flight with neither
has no moment, and its travelers are listed as having no flight time; nothing is ever guessed.

## Loading airports by script

`scripts/install-airports.sh` (private repo) loads a checked list of airports with the same conditional create,
so a row already in the table is never overwritten. Production's first load is the 47 airports its flights
already used, each checked by the owner before it was loaded.
