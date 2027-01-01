# API contract (Trip Manager REST, `/api/*`)

Canonical copy, moved here from `UniteTrip/docs/API.md` on 2026-10-09 so a server change can update the
contract in the same commit. Both apps (`UniteTrip` iOS, `UniteTripAndroid`) are written against this file;
keep the sections and sample shapes when editing.


Verified against `trip/trip/src/main/java/org/paulsens/trip/api` on 2026-09-12. Versioning is by Accept
media type (`application/vnd.trip.<area>.v1+json`); errors are `{"error": CODE, "message": text}`.
JSON is camelCase; absent means redacted/unknown, never null. Dates: instants `2026-09-12T17:31:30.025Z`,
LocalDateTime `2026-09-12T17:31:30.025` (no zone), LocalDate `2026-09-12`.

**Typed HTML (2026-11-21, medjugorje#158).** A trip's `description` and a to-do's `moreDetails` are HTML the website
writes into its pages, so both go through the server's allowlist: a write stores the cleaned text and the response
body holds it, and every read returns cleaned text even for a row stored before the rule. When a write loses
anything, the response carries one `X-Markup-Removed` header value per kind of thing removed, percent-encoded, each a
sentence fit to show whoever typed it ("description: the <script> tag and everything inside it: script cannot be
saved here."). At most ten values per field, then one more saying how many were left out. No header means
nothing was removed. A client that does not edit HTML can ignore it.

**Languages (2026-11-21; backend `docs/i18n.md`).** The server speaks English (`en`), Spanish (`es`) and Croatian
(`hr`), and answers each request in ONE of them: everything it authors (an error's `message`, a label, a
`priceText`) is in that language, and the response says which in `Content-Language`. `error` codes, enum names and
every stored value never change with the language, so a client branches on codes and only ever DISPLAYS text.

- **Send `Accept-Language`** with the language the app's own screens are in (`es`, `es-MX`, `hr-HR`; only the
  language part counts). A language the site does not offer answers in the site's default.
- A site offers only the languages its `site.languages` setting lists (English alone until one is switched on), so
  every response may still be English: never assume the header was honored, read `Content-Language`.
- A native app is answered in its language only from the version named by the `api.languages.minAppVersion`
  setting, read from `User-Agent: UniteTrip/<version> ...`. Older builds send the PHONE's language while their own
  screens are English, and are answered in the site's default so one screen never mixes two languages.
- `GET /api/auth/me` carries `language` (top level, nullable): the person's saved choice, which decides the language
  of the mail and push notifications SENT to them. `PUT /api/people/{id}/language` `{language}` (self only; `""`
  clears it) → `{id, language}`; 400 `VALIDATION_FAILED` for a language the server does not speak. An app sets it
  when the person picks a language, so their mail follows their phone.
- Discover (`/api/discover/trips`) is publicly cacheable and varies on `Accept-Language` and on nothing personal.
- What a person TYPED (a trip's title and description, a registration question, a chat message, a note) is never
  translated: it is in the language it was written in. A trip names its own language in `language`.

## Auth (`/api/auth`)

| Route | Body | Response |
|---|---|---|
| `POST token` | `{email, password\|code, scope: member\|admin, label}` | `{accessToken, accessExpiresIn, refreshToken, scope}`; 403 when admin scope refused; 404 when `api.token.enabled` is off |
| `POST token/refresh` | `{refreshToken}` | grant; `refreshToken` omitted = keep the presented one |
| `POST token/revoke` | `{refreshToken}` | `{revoked:true}` |
| `POST code/request` | `{email}` | `{sent:true}` (local code `424242`) |
| `GET me` | | `{person: PersonDto, siteAdmin, privileges:{configAdmin, auditAdmin, siteDeployer}}` (a flag an app knows and the answer lacks reads as false; nobody holds a privilege that administers privileges, `docs/privileges.md`); 401 `NOT_AUTHENTICATED` only when the account is confirmed gone (its tokens are revoked); 503 `STORE_FAILED` when the server could not load it right now: keep the tokens and retry (2026-11-12, before that a failed read answered the 401 and revoked everything) |
| `GET sessions` / `DELETE sessions/{selector}` | | signed-in devices; 403 `FORBIDDEN` on a website session that is an administrator viewing as somebody (never a bearer caller) |

`Authorization: Bearer <selector>:<validator>`. Bearer requests need no CSRF header. 401 ⇒ refresh once.
A refresh answers 401 once its token has been revoked (password change, sign-out of that device), even to a
request already in flight when the revocation landed (2026-11-12); two refreshes racing each other still both
succeed, the loser with `refreshToken` omitted.

### Sign-in flow additions (2026-09-13)

- `POST lookup` `{email}` → `{email, known}` (token feature must be on; 404 otherwise).
- `POST register` `{email, first, last, sex, password, nickname?, middle?, cell?, birthdate? (yyyy-MM-dd), scope?,
  label?}` → the same grant as `token`. 400 `VALIDATION_FAILED` for missing fields or a password below the server's rule
  (8+ characters with a letter and a digit; the app checks the same rule first), 409 `CONFLICT` when the address already
  has an account. Joins the organization of an org host on sign-up; the office is notified.
- `GET me` also carries `defaultOrgId` (top level, nullable).
- `PUT /api/people/{id}/default-org` `{orgId}` (self only) → `{id, defaultOrgId}`; joins the organization.
- `GET /api/orgs/directory?q=` → `[{id, name, abbreviation, slug, siteUrl}]` for any signed-in person.
- `GET /api/trips?filter=open` → the host's publicly listed, joinable trips without a membership check. An
  entry the caller could not otherwise read (not on it, no trip role, managing nobody on it) carries in `people`
  only the caller's own id and the ids of the people they manage (2026-11-12; it was the whole roster): enough
  for "am I, or is my family, on this trip?", and nothing about anyone else. A trip the caller IS on is unchanged.
  On the product's own host (unitetrip.com, the one host whose API reaches every organization) the list is
  further narrowed since 2026-11-17: a trip of an organization the caller does not belong to is kept only when
  Discover would list it (below), so an organization with "Shared sites" off no longer shows its public trips to
  strangers there. The caller's own organizations' trips, trips they may read anyway, and legacy trips with no
  organization are unchanged, so an app that already narrowed to the person's organizations sees no difference.

## Trips

- `GET /api/trips?filter=mine&limit=[&personId=]` → `[TripDto]` (no events), filtered by request host.
- `GET /api/trips/{id}[?personId=]` → `TripDto` with `tripEvents` (subject-relative `participating`, `privNote`).
  `TripDto.kind` is `PILGRIMAGE` or `CONFERENCE` (on the list too). The apps keep it with the cached trip and word
  a screen of one trip for it (`docs/i18n.md`, "A trip's kind"). An absent kind is "not known" to an app (it asks
  its other copies of the trip, and says a trip's words when none knows); a kind it does not know reads as a trip.
- `GET /api/trips/{id}/events[?personId=]`, `GET .../events/{eid}[?personId=]`,
  `GET .../events/{eid}/lodging[?personId=]` → `{arrival, departure, nights}`.
- `PUT /api/trips/{id}/events/participation?personId=` `{eventIds:[...]}` → `[TripEventDto]` -- **replaces** the set.
  The caller must be able to READ the trip, exactly as for the GETs above (on its roster, a trip role, or managing
  someone on it), else 403 `FORBIDDEN` "Not a member of this trip." (2026-11-12: acting for yourself used to be
  enough, on any trip). The same gate applies to the private note below.
- `PUT /api/trips/{id}/events/{eid}` (trip manager) `{type?, title?, notes?, start?, end?}` → `TripEventDto`; absent
  fields are left alone, participants and private notes are never touched (2026-10-16; the review seed re-dates the
  demo itinerary with it).
- `PUT /api/trips/{id}/events/{eid}/note?personId=` `{note}` → `TripEventDto`. A note holds at most 10,000 characters
  as typed: a line break counts as one, markup counts nothing, and an escaped character (`&amp;`) counts as one. The
  HTML itself has a wider limit: 120,000 characters as sent and 60,000 UTF-8 bytes once cleaned. The private notes of
  one event hold at most 300,000 bytes together; a note no larger than the one it replaces is not held to that. A note
  over a limit is 400 `VALIDATION_FAILED` with a sentence for the reader; nothing is saved and the stored note stays,
  so do not retry it unchanged. A longer note stored before the limit is still returned whole.
- `GET /api/trips/{id}/people/{pid}/itinerary` (2026-11-01, `docs/shared-itineraries.md`) →
  `{personId, events:[TripEventDto]}`: the events that person is on, as the TRIP describes them (`participating`
  and `privNote` absent, no lodging row). For anyone the roster marks `itinerary` `SHARED` or `FULL`; else 403
  `ITINERARY_NOT_SHARED` (the trip does not share itineraries, the person opted out, or either side is off the
  roster: one code for all three). A `FULL` viewer reads the person-specific itinerary through the `?personId=`
  reads above instead.

**Acting as a family member (2026-10-10).** `personId` on the reads above names the SUBJECT: yourself (omit it),
or someone you manage (`Person.managedUsers`, the family switcher's reach; trip staff on the per-trip reads; a
site admin on the list), else 403 `FORBIDDEN`. `participating`, `privNote` and the lodging row are then the
subject's own, as the website shows them under "Viewing: X". Identity never changes: there is no act-as header
and no token change, the bearer stays the manager. A manager of someone on the roster may read the trip (and its
roster, events, lodging) without a seat of their own -- the website's `canSeeTrip` rule, on the API since this
date. Chat posts while acting carry `onBehalfOf` (Chat section).

`TripDto`: id, title, description, detailsUrl, pictures, fallbackPicture, destination, countries, country, tags,
tagLabels, openToPublic, chatEnabled, startDate, endDate, regLimit, provider, orgId, language, estimatedPrice, director,
localGuide, facilitators, flyerUrl, nonHostedTripUrl (a write that CHANGES either is answered 400 `VALIDATION_FAILED`
unless `nonHostedTripUrl` is an absolute http(s) URL and `flyerUrl` is one or a path on the site; an unchanged stored
value is never judged), nonHostedRegNumber, regOptions[{id, shortDesc, longDesc, show, type, required?, choices?[{id,
label, priceCents?, capacity?, attestationText?, days?, enabled?}]}] (see "Registration questions" below), people[ids],
tripEvents[], paymentConfig{processorConfigId, feesPaidBy (ORGANIZATION|PAYER), bankFeeCovered (2026-12-14: true has
the organization cover a bank debit's fee when the payer covers the others), donationEnabled, donationLabel,
confirmationTemplateId, mailFrom, replyTo, bcc, extraTokens{}} (2026-11: the trip's OWN payment settings, the trip rung
of the ladder in `docs/payments.md`; absent from lists; on `POST`/`PUT` an absent field is left alone and `""` clears it
back to inherit; `processorConfigId` must name one of the trip's organization's configurations, else 400
`VALIDATION_FAILED`; since 2026-11-13 a `mailFrom` that differs from the stored one must be an address on one of the
organization's sending domains (the shared domains plus its own custom domain, within its allow-list), else 400
`VALIDATION_FAILED`, and on a move to another organization the From the trip carries is checked against the new one the
same way, sent or stored). Since 2026-11-12 it is read AND written only by a payments admin of the trip's organization
(`paymentsAdmin@org`, or a site admin), the trip editor's own Payment Settings rule: a single-trip GET omits it for
anyone else, a trip manager included, and a `POST`/`PUT` whose `paymentConfig` would CHANGE a value answers 403
`FORBIDDEN` without that grant. A body that omits it, sends it empty, or echoes the stored values unchanged is not a
payment write and is saved as before. `page` (the trip page's look) is still read by the trip's managers.

`PUT /api/trips/{id}` and the trip's organization (2026-11-12): an `orgId` different from the trip's own moves the
trip to another organization, which a trip manager may not do: 403 `FORBIDDEN` unless the caller is a site admin or
an administrator of BOTH organizations (`orgId` equal to the trip's own is not a move). An administrator of both
needs no Trip Manager role for it, as on the trip editor's Organization row, while the body changes NOTHING but
`orgId`: every other field absent or equal to what is stored, and no appended event; anything more is 403
`FORBIDDEN` without the role. On a move, `paymentConfig`
and `people` are checked against the organization the trip ends up in, and a processor override left over from the
old organization is a 400 `VALIDATION_FAILED` until the same body clears or replaces it. Since 2026-11-19 a trip
that has transactions on its books moves only for a SITE admin (403 for an administrator of both organizations): its
transactions are re-stamped with the new organization in the same save and the move is audited in both
organizations' trails. And every trip has an organization: a blank `orgId`, or any update of a stored trip that has
none without sending one, is 400 `VALIDATION_FAILED`. Since 2026-12-01 a roster holds members of the trip's
organization only, so a move joins everyone on the roster who is not yet a member to the new organization
(audited there as a membership write). `people` in a body keeps whoever is already on the trip; a person it ADDS
must be a member of the organization the trip ends up in, or is silently dropped.
`TripEventDto`: id, type (EVENT|FLIGHT|GROUND|LODGING), title, notes, start, end, participants[ids],
participating, privNote, details{from,to,flightNumber,duration,carrier,fromZone} (backend phase). `fromZone`
(since 2026-12) is a flight's departure time zone as an IANA id ("America/Phoenix"): `start` is a clock time with
no zone, and this is what makes it a moment. Since 2026-12-16 a flight saved on the site copies it from its
departure airport in the airport list (`docs/airports.md`), and `from`/`to` are that list's codes; a flight saved
before then has it only when someone chose one.
`notes` and `privNote` are HTML from the site's rich editor, and both are CLEANED through an allowlist
(`RichTextHtml.cleanEventNote` / `cleanNote`) where they are stored and again where they are read, so a client may
render them as HTML: tags off the list are removed, scripts and event handlers never survive, and text is escaped
(`->` arrives as `-&gt;`). The event notes' list also keeps an `https` image, a Quill video `<iframe>` and a code
block (medjugorje#156, 2026-11).

**The trip page (2026-11).** Every `TripDto` carries `detailsUrl`: the ABSOLUTE address of the trip's public page as the
apps embed it (`{base}/trip/tripPage.jsf?trip={id}`), on lists and single reads alike. `{base}` is the site of the
organization that OWNS the trip, the same base its tickets and emails link to (`SiteUrls`): its custom domain
(`https://{customDomain}`, such as `https://centerforpeacewest.com`) when it has one, else its own subdomain
(`https://{slug}.unitetrip.com`), else the "Link base URL" setting (`https://visitqueenofpeace.com`). So the host may be
outside `unitetrip.com` and the shared hosts; only chat invite links stay on the subdomain. Never the host the request
came to: the apps call the API on the product host, where the page reaches only the trips the marketing page lists
(2026-11-08). Local mode alone builds it on the request's host. Fetch it with no authentication and `Accept: text/html`
(an API client's usual Accept would be refused by the view): a complete HTML document with the page's styles INLINE, no
site chrome, no scripts and no registration buttons (the app owns registration), so a copy cached on the device renders
offline; images and video frames stay live. Clients cache it, refresh it in the background once the copy is older than
an hour and swap the new one in, and warn when the copy shown is older than eight hours. A trip still carrying the old
single `description` (a "legacy page", `docs/conference.md`) renders that description in the same document, so a client
can always show the page; `description` itself is read-only legacy text: never edited by the website, sent by
`POST`/`PUT` only for compatibility (a NEW trip created with one gets it as its page's About section). Absent only from
an older server; a client without it falls back to `description`.

**Pictures, destination, country and tags (2026-11-16, issue 154; backend `docs/trip-pictures.md`).** Every `TripDto`
carries `pictures`, on lists and single reads alike: `[{key, url, url480, url960, alt?, width, height, placeholder}]`,
cover FIRST (position 0), then up to eight gallery pictures; `[]` when the trip has none (an older server sends no
field). Every picture is cut to 3:2; `url` is the full 1920-pixel rendition, `url480`/`url960` the smaller ones, all
absolute and public by URL (CDN in production). `width`/`height` are the full rendition's (smaller when the upload was),
`placeholder` the picture's average color (`#rrggbb`) to paint while it loads, `alt` the manager's description (absent:
use the title). A trip with no picture shows the organization's picture, then a generated cover; never an empty box. The
organization's picture is `fallbackPicture` (2026-11-17, read-only, on lists and single reads): an absolute URL, sent
only for a trip with NO pictures, and only when its organization uploaded a link-preview image (else a background image)
on its Appearance page, the website trip cards' own rule (`TripCardCommands.orgPictureOf`). Either setting may instead
hold a typed address on any host, which is never sent, so a client loads nothing an organization merely typed. Absent:
the generated cover (an older server never sends it). Also `destination` (free text, "Medjugorje, Bosnia and
Herzegovina"), `countries` (2026-11-17: every country the trip visits, ISO 3166-1 alpha-2 codes in order, `["BA","HR"]`;
`[]` for none; an older server sends no field), `country` (the FIRST of `countries`, absent for none; kept for app
versions that predate the list, so read `countries` and fall back to `country` only when it is absent) and `tags` (ids
from the platform's one list, the "Trip tags" setting; default `pilgrimage, retreat, conference, mission, youth, family,
study, service, tour`). On a read, `tags` holds only the ids the list still offers, in its order, and `tagLabels`
(2026-11-16, issue 155; read-only) their labels beside them, as the setting spells them: show those, never a label
rebuilt from an id (an id is a lossy slug, `Faith & Family` is `faith-family`); a client of an older server, which sends
no `tagLabels`, may fall back to the ids. On `POST`/`PUT` the place fields are written like the other details (absent:
left alone): the destination is trimmed (blank clears it), unknown countries are dropped and a repeat kept once, and
only listed tags are kept, in the list's order. `countries` is the AUTHORITY on a write: when present it replaces the
list (`[]` clears it) and `country` is ignored; a body with only `country` sets that one country, which is what an older
client means. `pictures` on a write is ignored; they change only through:

- `POST /api/trips/{id}/pictures[?alt=&cropX=&cropY=&cropW=&cropH=]`, raw body (`image/*` or
  `application/octet-stream`, at most 16 MB; JPEG, PNG, GIF, HEIC) → `{picture: {...}, warning?}`. Appended LAST,
  so a trip's first picture is its cover. The crop is in source pixels and is shrunk to 3:2 inside it; no crop takes
  the largest centered 3:2 region. `warning` says when the cut is smaller than 1600x1067 (stored anyway). 409
  `CONFLICT` when the trip already has 9; 400 `VALIDATION_FAILED` for something that is not an image.
- `PUT /api/trips/{id}/pictures` `{key, position?, alt?}` → the trip's `pictures` in their new order. `position` 0
  makes it the cover; `alt` null or blank clears the description. One of the two is required.
- `DELETE /api/trips/{id}/pictures?key=` → `{picture}`; the stored objects go with it.

All three take the CSRF header and answer 403 `FORBIDDEN` unless the caller manages the trip (`tripMgr`), administers
its organization, or is a site admin; 404 `NOT_FOUND` for an unknown trip or key.

Sample:

```json
{"id":"30692184-e927-4398-b8f9-a6e1eda1ea7b","title":"Spring Demo Trip","chatEnabled":true,
 "startDate":"2026-10-30T09:00:00","endDate":"2026-11-11T18:00:00","provider":"CFPW",
 "orgId":"5f0c2a4e-9d31-4a8e-8f34-6d2f19c7b0a1","director":"Ken Paulsen",
 "regOptions":[{"id":0,"shortDesc":"Room preference","show":true}],"people":["…"]}
```

## Registrations

`GET /api/trips/{tripId}/registrations/{personId}` → `{tripId, userId, created, status:
NOT_REGISTERED|PENDING|CONFIRMED, options{"<optId>":"answer"}}` (never 404s for self).
`PUT` writes `options` for the traveler; `status` is for the trip's registration admins only.

**Who administers registrations (2026-11-12).** Reading stays as it was: the roster list, the pending count and
another person's registration are for trip staff (`tripMgr`, `tripView`, `registrationAdmin`, site admin). WRITING
is narrower, the pair the website's Registrations page admits: a site admin or `registrationAdmin@trip`. Only they
may send `status` on `PUT .../registrations/{personId}`, write somebody ELSE's registration at all, change an
answer that was paid for (a traveler's own PUT keeps theirs, `docs/checkout.md`), or `PUT .../{personId}/room`;
everyone else gets 403 `FORBIDDEN` (a Viewer or an Editor Admin used to be let through). A traveler, or their
family manager, still writes their own `options` as before. `GET .../registrations/pricing` hands the discount
`codes` to the trip's registration admins only, as on the trip editor: a Viewer does not receive them, and
neither does a Trip Manager without the Registration Admin role.

**Whom staff may register (2026-11-12).** A registration admin's reach stops at the trip's own people: someone
already on the trip (its roster, or a registration that is not `NOT_REGISTERED`) or a member of the trip's
organization. A `PUT .../registrations/{personId}` for anyone else is 403 `FORBIDDEN` ("That person is not on
this trip and is not one of its organization's people. Add them to the organization first."), and the checkout
calls below refuse such a traveler the same way (403 "You cannot register ..."). A site admin is not bounded,
and people still register themselves and the family they manage on any trip they may join. The reason: a
registration is what makes someone "on the trip", and a trip's staff read the profiles and ledgers of the
people on it.

**Registration questions (`regOptions[]`, 2026-11).** Changing them on `PUT /api/trips/{id}` takes the trip's
Registration Admin role, as on the trip editor (403 `FORBIDDEN` otherwise); a body that omits the list, or sends
back the list it read, changes nothing and needs no such role.
`type` is `TEXT`, `CHOICE`, `MULTI_CHOICE` or `YES_NO`; the
server always sends it (a stored question that predates types reads `TEXT`), so a client copy WITHOUT a type was
cached by an older client build and must be refreshed before it is trusted. `required` absent is optional. The
answer stored under `options["<id>"]` is free text for `TEXT`, ONE choice `id` for `CHOICE`, choice ids joined with
commas for `MULTI_CHOICE`, and exactly `Yes` or `No` for `YES_NO`; a label is never stored, so renaming a choice
keeps its answers. A choice with `enabled: false` is withdrawn: never offered for a new pick, though an existing
answer may still name it. Only a SHOWN question (`show: true`) is ever required: a question with `show` false or
absent is hidden from registrants, so it is never asked and never required, whatever its `required` says. A required
question counts as answered when non-blank and, for the choice types, naming at least one id; the party POST below
refuses a traveler who leaves a shown, required question unanswered with `ANSWERS_REQUIRED`. Since 2026-11-13 both
apps ask every type themselves (radio rows, checkbox rows, Yes/No rows) and
send a person to the website only when the trip uses priced checkout (below) or shows a question whose type the
build does not know; clients compare `type` trimmed and upper-cased.

Self-registration: `POST /api/trips/{tripId}/registrations/party`
`{travelers:[{personId, options{"<optId>":"answer"}, dailyDigest?}]}` → 200
`{registered:[RegistrationDto], updated:[RegistrationDto], refused:{personId: NOT_ALLOWED|ALREADY_REGISTERED|
CANNOT_JOIN|ANSWERS_REQUIRED|WAIVERS_REQUIRED|CHECKOUT_REQUIRED}}`; the last three are explained beside the
questions above, the documents and priced checkout below. Every traveler named is filed PENDING, or CONFIRMED
when already on the trip's roster
(`people`), with one party stamp; `registered[].status` echoes which. Already-registered ones get their
answers updated when the server's `reg.allowEdits` allows, and a refusal is per traveler -- mixed outcomes
are a 200. Only the trip's own `regOptions[].id` keys are taken from `options`; `dailyDigest` absent is no
answer: the traveler keeps the default (on) for themself, but nothing is recorded as chosen, so a member with no
address of their own is not summarized to their family managers (send `true` for that). 400 for an empty party, a
blank or duplicate `personId`; 404 unknown trip/person.
The server sends the office note and the registrant's receipt itself.

`GET /api/trips/{tripId}/registrations/{personId}` also answers `waiversSatisfied` (2026-10-27): false when the
trip requires a document the traveler has not agreed to (or must sign again), so a status strip can flag it
without a second call. The party POST's travelers may each carry `waivers:[{waiverId, version, agreed,
authorityAttested}]` and the body a top-level `client` (`IOS|ANDROID`); every agreement with both flags true and
the trip's pinned version is recorded first, then a traveler with any unsigned document is refused
`WAIVERS_REQUIRED` (a per-traveler refusal like `CANNOT_JOIN`, never an HTTP error). Nobody already registered is
ever un-registered by a document.

### Priced checkout (2026-11; backend `docs/checkout.md`)

A trip whose `GET .../registrations/pricing` answers `enabled: true` registers new people ONLY through checkout:
the party POST above refuses them `CHECKOUT_REQUIRED` (per traveler, like the others), and a traveler's `PUT` or
party edit keeps their stored answer to every PRICED question (what they paid for; staff may change it). Prices
are the trip's typed questions (`regOptions[].choices[].priceCents`); the policy (`enabled`, `autoConfirmPaid`
(null = off), `opensAt`/`closesAt`, `depositCents`/`balanceDueOn` (null = the full price), `ageBands`, `codes` for
staff only) is `GET .../pricing`, replaced by `PUT .../pricing` (the trip's registration admins, the trip
editor's rule for its Registration Pricing row). Age bands adjust the admission
question only; a `regOptions[].ageBandsApply` sent by an older client is ignored.

All three take one body, `{payerId?, travelers:[{personId, options{"<optId>":"choiceId|text"}, code?,
attested?:["choiceId"], dailyDigest?, waivers?:[...]}], sandbox?, returnUrl?, offline?, client?}`. Every traveler
must be someone the caller may act for, unless the caller is a registration admin (403 otherwise: a price reveals
the person's age band); 409 `CONFLICT` when the trip does not use checkout; 400 for an empty party or a blank or
duplicate `personId`. An absent `dailyDigest` is no answer, as for `POST .../registrations/party` above: nothing is
recorded as chosen.

- `POST .../registrations/party/quote` → `{persons:[{personId, name, breakdown{inputs, lines[{label, kind, deltaCents}],
  totalCents, registrationType}, problems[]}], problems[], priceCents, creditCents, balanceCents, depositCents,
  balanceDueOn, feeCents, totalCents, payable, ready, sandboxAllowed, processorLabel, processorLive}` (the last three
  since 2026-12, as `POST /payments/quote` answers them). Writes nothing; call it on every change. `priceCents` is the
  party's prices (what the Bills will say); `creditCents` is what is charged now (the prices, or under a deposit policy
  each price capped at `depositCents`, with `balanceCents` left on the travelers' balances and `balanceDueOn` the
  policy's display-only due date, both null without a deposit); `feeCents` is non-zero only when the payer pays the
  processor fee, computed on `creditCents`. Each problem is `{code, personId, ref, message}`, the message a whole
  sentence.
- `POST .../registrations/party/checkout` (CSRF; `returnUrl` allowlisted exactly like `POST /payments`) records the
  document answers, then refuses with 400 `{error: VALIDATION_FAILED, message, problems[]}` when anything would
  stop it (codes: `CHECKOUT_CLOSED`, `ANSWERS_REQUIRED`, `CHOICE_REQUIRED`, `ATTESTATION_REQUIRED`,
  `CODE_INVALID`, `CAPACITY_FULL`, plus not-allowed, already-registered and unsigned documents). Otherwise it
  answers `{paymentId, approvalUrl, publishableKey, clientSecret, merchantName}` like `POST /payments`, and
  `POST /payments/{paymentId}/complete` registers the party (pay-first: nobody is registered before). A party that
  owes nothing is registered at once and answers `{status, message, dryRunLines}` instead. `payerId` other than
  the caller needs a registration admin.
- `POST .../registrations/party/offline` (CSRF; registration admins) with `offline: {method: CHECK|CASH|COMP|OTHER,
  reference?, amountCents, receivedOn?, partial?}` registers the party paid outside any processor and answers the
  completion. The amount must equal the total unless `partial`; COMP ignores it. Since 2026-11 the completion also
  echoes the receipt: `{status, message, dryRunLines, paymentId, offline: {method, reference, receivedOn}}`
  (`method` upper-case, `reference` null when none, `receivedOn` an ISO date: the day given, else the day it was
  entered). A party that owes nothing (the checkout POST's at-once completion) carries the same two fields with
  `method: "FREE"`; both are absent from every other completion, so older response shapes are unchanged. Since
  2026-12 both at-once completions are the payments API's result body ("In-app checkout" below): `kind`,
  `chipSeverity`, `checkout: true` and `registered` beside these.

### Tickets and check-in (2026-11; backend `docs/checkin.md`)

`RegistrationDto` gained `ticketCode`, `ticketUrl` (absolute: the trip's org site when it has a subdomain, else the
registration-mail base URL), `checkedInAt`, `checkedInBy` (person id), `registrationType` (the stored type, else
the label of the answer to the trip's type question) and `name` (check-in responses only). A ticket is a BEARER
secret: the single `GET {personId}` carries it for the traveler, their family manager or trip staff (the app shows
the owner's QR from it), and every LISTING (`GET registrations`, `lookup`) strips it. Who may: check in = site
admin, `tripMgr` or `checkinStaff`; clear = site admin or `tripMgr`; counts = the check-in callers plus `tripView`,
`tripFinView`, `tripFinAdmin` and `viewFinances` in the trip's organization (org-scoped since 2026-11; a global
`viewFinances` row grants nothing).

- `GET /api/trips/{tripId}/registrations/lookup?q=` → `[RegistrationDto]` (no `options`, no ticket; `name` is
  "Last, First"). A whole ticket code (grouped, any case, 0/1/8 for O/I/B) matches exactly that ticket, never a
  prefix; any other `q` is the people-search rule (every word must match: names and cell digits anywhere, email
  from its start, cell and email only where the caller may see them; a `q` whose longest word has fewer than two
  characters answers an empty list). CONFIRMED and PENDING only, at most 60.
- `GET /api/trips/{tripId}/registrations/ticket/{code}` → `RegistrationDto` with ticket, stamp, type and name
  (`options` only for `tripMgr`/`tripView`/`registrationAdmin`); 404 `NOT_FOUND` for no such ticket ON THIS TRIP.
- `POST /api/trips/{tripId}/registrations/{personId}/checkin` (CSRF header for a cookie caller) → 200
  `RegistrationDto` stamped `checkedInAt`/`checkedInBy`; 409 `ALREADY_CHECKED_IN` (the message carries the first
  stamp, which is never overwritten), 409 `NOT_CONFIRMED` (pending), 404 `NOT_FOUND` (not registered or cancelled),
  403 `FORBIDDEN`.
- `DELETE /api/trips/{tripId}/registrations/{personId}/checkin` → 200 `RegistrationDto` without a stamp
  (idempotent); 403 for check-in staff, who may not clear.
- `GET /api/trips/{tripId}/registrations/counts` → `{registered, confirmed, pending, checkedIn, byType:[{label,
  total, checkedIn}], byDay:[{label, total, checkedIn}], money?:{paidCents, dueCents, paidUp, owing}}`; the
  breakdowns count CONFIRMED people, `money` only for a caller who sees the trip's finances (amounts bound to THIS
  trip only).

**Scan flow (the app):** read the QR, which is the ticket page URL `https://<site>/trip/ticket.jsf?trip=<tripId>&t=
<code>`; take `trip` and `t` from it (never open it); `GET .../ticket/{t}` to show who it is, then `POST
.../{userId}/checkin`. A ticket for another event is a 404 on this trip.

## Waivers (trip documents, 2026-10-27; Accept `application/vnd.trip.waivers.v1+json`; backend `docs/waivers.md`)

"Waiver" is loose: any document a trip requires each traveler to agree to. An organization owns its documents and
every edit publishes the next VERSION (old texts are kept forever); a trip pins one version of each document it
requires, and when its admin moves a pin they decide whether a signature of an earlier version still counts
(`acceptOlder`, default true). A signature is the signed-in person ticking BOTH "I have read and agree to
{title}" and "I attest that I am {name}, or that I am authorized to sign on {name}'s behalf" -- always both, for
yourself too. The signer is always the caller (identity never changes); the traveler is the SUBJECT.

| Route | Who | Answer |
|---|---|---|
| `GET /api/trips/{tripId}/waivers[?personId=]` | the subject, someone who manages them, the trip's registration admin or manager, a site admin (403 else) | `{personId, satisfied, waivers:[{waiverId, title, version, acceptOlder, bodyHtml, sha256, standing: SIGNED\|SIGNED_OLDER\|OUTDATED\|MISSING, agreeText, authorityText, acceptance?:{version, acceptedAt, signerId, signerName, onBehalf, pdfUrl}}]}` -- the ONE call a client needs before registering. `bodyHtml` is the PINNED version's text (rich HTML, a body with a script, a handler or an element a document does not keep is refused at publish; render it like the trip description). `agreeText`/`authorityText` are the two checkbox sentences, already naming the document and the traveler |
| `POST /api/trips/{tripId}/waivers/{waiverId}/accept` `{personId, version, agreed, authorityAttested, client?}` | the caller signs for themselves or someone they manage | `{acceptance, satisfied}`; signing the same version twice answers the first row. 422 `MISSING_ATTESTATION` unless both are true, 409 `NOT_PINNED` when `version` is not the trip's pin (reload and read), 403 `FORBIDDEN`, 404 |
| `GET /api/trips/{tripId}/waivers/{waiverId}/pdf?personId=&version=` (Accept `application/pdf`) | as the list | the signed copy (the version's text, then who signed for whom, both statements, when in UTC, from where, the text's SHA-256); 404 when there is no such signature |
| `PUT /api/trips/{tripId}/waivers` `{waivers:[{waiverId, version, acceptOlder}]}` | registration admin or trip manager | replaces the pins; `{waivers:[{waiverId, title, version, acceptOlder, latestVersion}]}`; 400 `VALIDATION_FAILED` for another org's document, an unknown version or a repeat |
| `GET /api/orgs/{orgId}/waivers` | Documents Admin | `[{id, title, kind, retired, currentVersion, versions:[{number, title, publishedAt, publishedBy, note}]}]` (no bodies); `kind` is `TRIP`, or `PRIVACY`/`TERMS`/`SUPPORT` for the org's addition to that page of its site |
| `GET /api/orgs/{orgId}/waivers/{id}[?version=]` | Documents Admin | the summary plus `version`, `bodyHtml`, `sha256` of that version (default the newest) |
| `POST /api/orgs/{orgId}/waivers` `{title, bodyHtml, note?, kind?}` / `POST .../{id}/versions` `{bodyHtml, title?, note?}` / `PUT .../{id}` `{retired}` | Documents Admin | the summary; 400 `VALIDATION_FAILED` (no title, no text, nothing changed, an unknown `kind`, a second live document of a policy kind, restoring one while another is live), 409 `CONFLICT` on a lost race. `kind` defaults to `TRIP`; a policy kind's `title` is fixed (what is sent is ignored), and only `TRIP` documents can be pinned on a trip |

Writes need the CSRF header unless the caller holds a bearer token. The apps sign ONLINE (a direct call, never
the outbox: an agreement must not sit queued), then may also carry the same answers in the party POST so a
registration that was queued offline still passes the gate when it runs.

## People

`GET /api/people/{id}[?trip=]` → `PersonDto` (id, nickname, first, middle, last, preferredName, sex,
birthdate, cell, email, tsa, address{street,street2,city,state,zip,country}, passport{number,country,
expires,issued,placeOfBirth}, notes, managedUsers[], emergencyContactName, emergencyContactPhone,
deleted, privacy{email,cell,city,street: PRIVATE|LOGGED_IN, shareItinerary: boolean}). `shareItinerary`
(2026-11-01) is the person's one switch for every trip: true (the default) lets the people on their trips see
their shared itinerary; absent on a PUT = unchanged. `PUT` absent = unchanged, `""` = clear.
`PUT` also writes `address` (contact-gated), `passport` (travel-gated) and `sex` (`Male|Female`; anything
else is 400 `VALIDATION_FAILED`). `GET /api/people?q=` needs `peopleAdmin` and is the website's admin People
search (2026-11-12): a site admin searches the directory, anyone else exactly the members of the organizations
where they hold `peopleAdmin`; a blank `q` answers an empty list, and so does a `q` too short to search (2026-11-24:
the longest word, digits only when phone-like, must have at least two characters; "k paulsen" searches, "k" does
not). The apps check the same rule before calling and show "Type at least 2 characters to search." instead.
A `PUT` that changes SOMEBODY ELSE's `email` is 403 `FORBIDDEN` ("Changing how this person signs in takes a
site administrator.") unless the caller may change that person's sign-in (2026-11-12, `docs/org-admin.md`):
a family manager may still add a first address to a member who has none, but not change or clear one; a
person's own address is theirs to change. Nothing else in the body is saved when it is refused.

`?trip=` on the single read asks for the caller's ROLE on that trip to decide the redaction (`tripMgr`: the
trip-admin view; `tripView`: the roster view). Since 2026-11-12 it counts only when the trip exists on this site
AND the person asked about is on it: on its roster, or holding a registration there that is not `NOT_REGISTERED`
(a Pending registrant counts). Otherwise the answer is exactly what it would be without `trip` (the peer view,
unless the caller is the person, their manager or a people admin); it is never an error. The apps pass `trip`
when opening someone from that trip's roster, which is unchanged.

Profile photos (all URLs absolute): `GET /api/people/{id}/photo` → `{hasPhoto, url, selectedSlot,
slots:[{slot, url}]}`; `POST /api/people/{id}/photo?slot=&cropX=&cropY=&cropW=&cropH=` with a raw
`image/*` (or `application/octet-stream`) body ≤16 MB, crop in source pixels (all four or none), `slot`
1–4 or absent for the next free one → the same shape plus `storedSlot`; 409 `CONFLICT` when all four slots
are taken, 422 `VALIDATION_FAILED` when the bytes are refused, 413 `PAYLOAD_TOO_LARGE`. `DELETE
/api/people/{id}/photo/{slot}` (404 when empty); `PUT /api/people/{id}/photo/selected {slot}` (404 when the
slot holds nothing). `POST /api/people/{id}/photo/{slot}/rotate {"direction":"left"|"right"}` (2026-10-30)
turns that slot's picture a quarter and stores it as a NEW versioned key (so the slot's `url` changes; the
selection is untouched) → the same shape with `storedSlot` = the slot; 400 `VALIDATION_FAILED` for a bad slot or
direction, 403 `FORBIDDEN`, 404 for an empty slot, 409 `CONFLICT` while the same slot is already being
rotated, 422 `VALIDATION_FAILED` when the stored bytes cannot be decoded, 500 `STORE_FAILED`. Never auto-retry
it (each call turns again). Yourself, someone you manage, or a site admin.

Roster: `GET /api/trips/{id}/roster` → `{tripId, people:[{id, first, last, nickname, preferredName,
photoUrl, roles:[MEMBER|DIRECTOR|FACILITATOR], itinerary, contact}], directorIds, facilitatorIds, localGuide}` for
anyone who can read the trip (403 else). Directors and facilitators are listed even when not on `people`.
Both of the last two fields are FOR THIS VIEWER (2026-11-01, `docs/shared-itineraries.md`):

- `itinerary`: `FULL` (yourself, someone you manage, the caller is a Trip Manager or site admin: open the
  `?personId=` itinerary), `SHARED` (open `GET .../people/{pid}/itinerary`), or absent (no itinerary link).
- `contact`: `{email, cell, street, city, state, zip, masked:[field names]}`, each field present only when the
  viewer may see it (the web contacts page's rule: city carries state, street carries zip). `masked` names the
  fields the person keeps private that an admin (Trip Manager, site admin) still receives: show them
  behind a tap. The whole object is absent when there is nothing to show, so the app offers no contact details.

## Family (`/api/family`, Accept `application/vnd.trip.family.v1+json`)

`GET /api/family[?personId=]` → `{id, version, managerIds, memberIds, maxMembers, atLimit, canManage,
members:[{id, preferredName, first, last, manager, missingProfileFields[], deleteBlockReason?, person:
PersonDto}]}`; `id` is null while the subject has no family (`members` = the subject alone). `personId`
must be someone the caller manages (or the caller is a site admin): 403 else, 404 unknown.
`POST /api/family/members {first, last, birthdate, sex, email?, manager, forPersonId?}` → `{member, family}`.
`PUT /api/family/members/{id}/manager {manager}` → family. `DELETE /api/family/members/{id}` →
`{deleted, family}`. Writes are online-only in the app. Refusal codes on the wire: `NOT_MANAGER` (403),
`EMAIL_IN_USE`/`FAMILY_CHANGED` (409), and 422 `NAME_REQUIRED, SEX_REQUIRED, BIRTHDATE_REQUIRED,
BIRTHDATE_FUTURE, MANAGER_NEEDS_EMAIL, FAMILY_FULL, LAST_MANAGER, CANNOT_DELETE_SELF, HAS_HISTORY,
HAS_OWN_ACCOUNT`; an unparseable `sex` is 422 `VALIDATION_FAILED`. `HAS_OWN_ACCOUNT` (2026-11-12) refuses the
`DELETE` of a member who signs in with their own login (a co-manager included); like `HAS_HISTORY`, the member's
`deleteBlockReason` already says so, so an app that hides Delete on that field never sees it.

## Orgs

`GET /api/orgs/mine[?all=true]` → `[{id, name, abbreviation, slug, siteUrl, isMember, isAdmin,
allowsSharedSites, registerTarget, contactEmail, branding{palette, dark, layout, themeName, logoUrl,
faviconUrl, ogImageUrl, backgroundUrl, backgroundColor, footerTitle, footerText, contactName, contactPhone, donateUrl,
customColors{light{}, dark{}}, brandColors[{var, light, dark}], editorColors{light{}, dark{}}}}]`
-- the caller's memberships (`all=true` is site-admin only, 403 else). `siteUrl` is built from the host the
request came in on (`http://acme.localhost:8080` locally, even for an org with a custom domain; in production the
org's custom domain, `https://{customDomain}`, when it has one, else `https://acme.unitetrip.com`) and is null when
the org has no slug; `branding.palette` is null when the org never chose a look. `branding.footerText` is words
only: the website's footer line may hold links and emphasis, and the API hands on its text with the markup taken
out. `palette` is a stock name
(`blue`, ...) or `custom:<id>` for one of the org's OWN palettes (added 2026-11-15); only then is `customColors`
present: per mode, its colors as `"input-name": "#rrggbb"` (or `#rrggbbaa`), keyed by the
generated theme's inputs (`primary-color`, `primary-text-color`, `shade000`, ...; `docs/org-admin.md`, "Custom
palettes"). `themeName` is then `freya-custom-light|dark`. A client that knows only stock palettes ignores both and
draws its default. `brandColors` (added 2026-11-16, absent when the org has none) are the org's own named colors,
which rich-text content (event notes, waivers, content pages) may be colored with as `var(--brand-<id>, #rrggbb)`:
`var` is that property's name, `light`/`dark` its `#rrggbb` per mode (`dark` equals `light` when the org set no dark
value). A web view that defines these on its root draws such text in the right mode; one that does not draws the
fallback, the light value. Never the color's name, which is admin configuration. `editorColors` (added 2026-11-16)
are the theme colors the same editors write as `var(--status-danger, #b32d23)`, per mode as `"--name": "#rrggbb"`
(opaque, translucent ones laid over the org's card in that mode). A client that renders rich text should declare
both these and the brand colors on the fragment's root for its current scheme; a pale highlight drawn from the light
fallback under light-on-dark text is unreadable. `registerTarget`
(`DETAIL_PAGE`, `ORG_TRIP_PAGE` or `ORG_HOME`) is where a shared site's Register link sends a visitor for the
org's trips (`docs/org-admin.md`, "Shared-site Register target").
`POST /api/orgs/{orgId}/members/{personId}` adds an existing person (the org's admins and its People Admins,
who also remove one); `DELETE` the same path removes
one (2026-10-16), refused with 400 for an org admin, a person on one of the org's trips, their last organization,
or a non-member -- the review seed uses it to take the reviewer accounts back out of any organization but acme.
`GET /api/orgs/{orgId}/site` → the same summary for one org (404 unknown). An older server answers 404 on
`mine`; the app then uses the home site only.
`PUT /api/orgs/{orgId}/profile` `{allowsSharedSites: true|false}` (2026-11-17; the org's admins and site admins,
403 else, 404 unknown org) → `{allowsSharedSites}`: the profile page's "Shared sites" checkbox, which also decides
whether Discover lists the org's public trips. The field is spelled as the reads spell it and is REQUIRED: a
body without it, or with anything but a boolean, is 400 `VALIDATION_FAILED` (it never answers 200 having stored
nothing). No other profile field is writable here. The demo seed uses it for its opted-out organization.

## Discover (`/api/discover/trips`, Accept `application/vnd.trip.discover.v1+json`; 2026-11-17, medjugorje#155)

Public trips across organizations, for ANYONE: **no sign-in, no session, no cookie**, GET only. A signed-in
caller gets exactly the anonymous answer. Backend and the tenancy rules: `docs/discover-tenancy-review.md`.
Call it on the home site (unitetrip.com); on an organization's own host it lists that organization's trips only.

**Listed** = "Show on homepage" on AND the trip's organization has "Shared sites" on AND not ended (its last day
is today or later). Everything else, including a trip that exists but is not listed, is a 404 here. **Ended**
(2026-11-19) = listed in every respect except that its last day is before today: such a trip is in the past list
(`when=past`) and answers `GET /api/discover/trips/{id}` and `.../photos`, but is never in the default list.

`GET /api/discover/trips` → `{items:[DiscoverTrip], total, nextCursor?, facets}`

| Parameter | Meaning |
|---|---|
| `q` | search words (first 5 used, ALL must match; case- and accent-insensitive, `&` read as "and") over title, destination, the code and name of EVERY country the trip visits and its English search names (`IsoCountries.aliasesOf`: "Turkey", "UK", "Ivory Coast", ...; the apps' on-phone search uses the same list), organization name, tag labels |
| `country` `tag` `language` `kind` `org` `state` `month` | filters, each repeatable (`country=BA&country=PT`): values of one filter are alternatives, different filters must all hold. `country` = ISO code, matching a trip that visits that country at all (a trip in Portugal and France is found by either), `tag` = tag id, `language` = `English`/`Spanish`, `kind` = `PILGRIMAGE`/`CONFERENCE`, `org` = organization id, `state` = `open`/`full`/`closed`/`notOpen`, `month` = departure month `yyyy-MM`. Case does not matter. An unknown value matches nothing (not an error), except `state` and a malformed `month` |
| `from` `to` | `yyyy-MM-dd`; keeps trips whose days overlap the range, edges included |
| `sort` | `departure` (default, soonest first), `-departure`, `title`, `organization`, `country`, `language`; every order then runs by departure. `country` sorts a trip by the alphabetically first of its countries' English names, whatever order it lists them in; a trip with no country is last |
| `limit` | page size, default 30, at most 100 (a larger value is served as 100) |
| `when` | (2026-11-19) `upcoming` (default; the same as leaving it out) = the listed trips that have not ended; `past` = the ENDED trips (above), and then the default `sort` is `-departure` (most recent first). Every other parameter applies to the past list exactly as to the upcoming one, facets included (counted over the past list). Any other value is 400 `BAD_REQUEST` |
| `cursor` | the previous page's `nextCursor`, opaque, valid only with the same `sort` AND the same `when` (another is 400 `BAD_REQUEST`) |

`DiscoverTrip` = `{id, title, startDate, endDate, destination?, countries[], tags[], tagLabels[], kind, language,
priceText?, pictures[], orgId, orgName, orgAbbreviation?, orgLogoUrl?, detailsUrl, registration, registrationOpens?,
registersOnWeb, photoCount}`:

- `title` is the short title. `startDate`/`endDate` are LocalDates (`2026-12-17`), not the LocalDateTime
  `TripDto` sends.
- `countries` is every country the trip visits, ISO codes in the trip's order, `[]` for none. There is NO single
  `country` on a `DiscoverTrip` (that field exists on `TripDto` only for clients older than the list). Names
  come from the `countries` facet's labels, or the client's own locale data.
- `tags` and `tagLabels` run side by side, only tags the platform list still offers (as on `TripDto`).
- `priceText` is the organizer's free text ("$3,290 from Portland"): show it, never compute with it.
- `pictures` = `[{key, url, url480, url960, alt?, width, height, placeholder?}]`, the `TripDto.pictures` shape,
  cover first, every URL absolute; `[]` for a trip with none.
- `orgAbbreviation` (2026-11-17) is the organization's short label ("CFPW"), trimmed; absent when the
  organization set none or a blank one. Absent means: build the organization chip as before, from `orgName`.
- `orgLogoUrl` only for a logo the organization uploaded here (never a typed URL); absent otherwise.
- `detailsUrl` is the trip's page on its organization's own site (as `TripDto.detailsUrl`).
- `registration` is `open`, `full`, `closed` or `notOpen` (2026-11-17), the same three-way refusal and edges as
  the registration form: `closed` = started or over, OR (with priced checkout on) from the moment the trip's
  registration window closes; `notOpen` = (with priced checkout on) the window has not opened yet and the trip has
  not started. Before 2026-11-17 a trip outside its window read `open`. A client treats a value it does not know
  as `open`. No seat counts, no roster, ever.
- `registrationOpens` (`yyyy-MM-dd`) is the day a `notOpen` trip's registration opens (the window's opening
  day as stored), present only with `notOpen`. Say it as "Registration opens December 1" / chip "Opens Dec 1".
- `registersOnWeb` true = registration happens on another website: hand the person to `detailsUrl` instead of
  registering in the app.
- `photoCount` (int, 2026-11-19) = how many photos the trip's public album holds: the photos of its chat album
  (`tripChat-{id}`) that a public page shows (not hidden; chat photos are images), i.e. the length of
  `GET /api/discover/trips/{id}/photos`. Sent on the single trip AND on every list item (it is counted when the
  server's listing snapshot is built, not per request, so the list costs nothing extra). Absent (an older
  server) or 0 = no photos: offer no "View photos". An ended trip's `registration` reads `closed`.

`total` counts every match, not the page. `nextCursor` is absent on the last page. `facets` =
`{countries, tags, languages, kinds, organizations, months}`, each `[{value, label, count, logoUrl?}]`: `value` is
what the filter parameter takes, `label` what to show (English; a language in its own words), `logoUrl` on
organizations only. **A facet is counted with every OTHER filter (and `q`, `from`/`to`, `state`) applied but not
its own**, so the chips beside a chosen value keep their counts, and a value that would return nothing is never
sent. A trip is counted once under EACH of its countries (and each of its tags), so those counts can add up to
more than `total`. `months` are oldest first, the rest by count. Grouped views are the app grouping a sorted list.

`GET /api/discover/trips/{id}` → one `DiscoverTrip`, upcoming or ended (an ended listed trip answered 404 before
2026-11-19); 404 `NOT_FOUND` "No such trip." for an unlisted or unknown id, identically.

`GET /api/discover/trips/{id}/photos` (2026-11-19) → `[MediaItemDto]`, the trip's public album: the rows of its
chat album (`tripChat-{id}`) a public page shows, hidden ones left out, in album order (what
`GET /api/media/slots/tripChat-{id}` gives a signed-in non-member), for an upcoming or an ended listed trip; `[]`
for a listed trip with none. Same rules as the rest of Discover: no sign-in, GET only, the same 404 for an
unlisted or unknown id, the same rate limit count, the same caching headers (its own `ETag`). The items are
`MediaItemDto` NARROWED for an anonymous caller: `description` (the "Uploaded by NAME in the TRIP chat" line) and
`uploadedBy` are never sent; `title` is the caption the website prints (absent for a camera file name);
`hidden` is always false; `url` and `thumbUrl` are absolute. Comments and reactions on a photo are the photo
thread's (`GET /api/photo-chat/thread`, open to anonymous readers). A photo hidden or removed in the album
leaves this list on the next request to that server.

Headers: a 200 carries `Cache-Control: public, max-age=60` and a weak `ETag`; send it back as `If-None-Match`
for a 304 with no body (the tag changes only when what is listed changes). `Vary: Accept` as everywhere. A
change made on the website shows within about a minute. Errors: 400 `BAD_REQUEST` for a malformed parameter
(a date, `month`, `sort`, `state`, `when`, `limit`, `cursor`); 429 `RATE_LIMITED` with `Retry-After` (seconds) when
one network address exceeds the limit (default 120 requests a minute, shared by the list, the single trip and its
photos).

```json
{"items":[{"id":"9a04e6da-3d3d-4f93-a35f-54fd99925503","title":"Peru Family Adventure",
   "startDate":"2027-01-01","endDate":"2027-01-12","destination":"Paracas, Cusco and the Amazon, Peru",
   "countries":["PE"],"tags":["family","tour"],"tagLabels":["Family","Tour"],"kind":"PILGRIMAGE",
   "language":"Spanish","priceText":"$2,140 per person",
   "pictures":[{"key":"tripPictures/9a04.../cusco-plaza","url":"https://.../cusco-plaza-1920.jpg",
     "url480":"https://.../cusco-plaza-480.jpg","url960":"https://.../cusco-plaza-960.jpg",
     "alt":"Cusco's main square","width":1920,"height":1280,"placeholder":"#7a6a58"}],
   "orgId":"a17c3b52-2e84-4d0b-9c66-08d94f2e6b73","orgName":"Acme Inc","orgAbbreviation":"Acme",
   "detailsUrl":"https://acme.unitetrip.com/trip/tripPage.jsf?trip=9a04e6da-3d3d-4f93-a35f-54fd99925503",
   "registration":"open","registersOnWeb":false,"photoCount":0}],
 "total":7,"nextCursor":"ZGVwYXJ0dXJlCgoyMDI3LTAxLTAxCjlhMDRlNmRh...",
 "facets":{"countries":[{"value":"PE","label":"Peru","count":2}],
   "tags":[{"value":"tour","label":"Tour","count":3}],
   "languages":[{"value":"English","label":"English","count":6},{"value":"Spanish","label":"Español","count":1}],
   "kinds":[{"value":"PILGRIMAGE","label":"Pilgrimage","count":6}],
   "organizations":[{"value":"a17c3b52-2e84-4d0b-9c66-08d94f2e6b73","label":"Acme Inc","count":4}],
   "months":[{"value":"2027-01","label":"January 2027","count":1}]}}
```

## Transactions, payments, chat, photo-chat, media, audit

- `TransactionDto.tripIds` (added 2026-09-14): the trip(s) a transaction is bound to (its TRANSACTION→TRIP
  binding), normally one. The app fetches the person's whole ledger once (`GET /api/transactions/people/{id}`
  without `trip`) and filters by this on the device. `POST`/`PUT /api/transactions/people/{id}?trip=` now
  write that binding too (they saved the row without one before), as the website's transaction page does.
- **Balances are per organization (2026-11-19).** A person can travel with several organizations, and what they owe
  is owed to ONE of them, so the wire now says which. All additive:
  - `TransactionDto.orgId` / `orgName`: the organization the row's money is with (its trip's). Both are absent on
    a row that has none (legacy content; none is expected).
  - `TransactionDto.tripTitle` / `tripStartDate` / `tripEndDate` (2026-11-21): the trip the row is shown under,
    by the website statement's rule (`LedgerStatements.place`): its first bound trip, when that trip exists and is
    the row's organization's (a row with no organization takes any). Absent otherwise. A client must name a row's
    trip from these, not from its own trip list: a charge can sit on a trip the person is not on the roster of,
    which `filter=mine` does not list and `GET /api/trips/{id}` refuses (the apps showed "Another trip" for every
    such trip).
  - `GET /api/transactions/people/{id}/balances` → `[{orgId, orgName, balance, balanceCents, state,
    transactions}]`, one line per organization this host lists that the person has transactions (or a trip) with,
    sorted by name. `balance` is the exact sum of the person's shares (negative: they owe); `balanceCents` is that
    rounded once and is the figure to show and to compare with zero; `state` is `OWES`, `CREDIT`, `PAID_UP` or
    `NO_ACTIVITY` (a trip with that organization and no transactions yet). `orgId` is `"unassigned"` for rows with
    no organization. The person, someone who may act for them (the family switcher's reach) and a site
    administrator get every organization; anyone else only the organizations they administer or hold `peopleAdmin`
    or `viewFinances` in, and with none of those 403 `FORBIDDEN`. For the person themself the lines add up to the
    sum of `userAmount` over `GET people/{id}` on the same host.
  - `GET /api/transactions/people/{id}?org={orgId}`: only that organization's rows (`unassigned` for rows with
    none); it narrows what the caller could already read, never widens it, and combines with `trip`.
  ```json
  [{"orgId":"5f0c2a4e-9d31-4a8e-8f34-6d2f19c7b0a1","orgName":"CFPW","balance":-200.0,"balanceCents":-20000,
    "state":"OWES","transactions":2}]
  ```
- **Store orders in the ledger (2026-12; `docs/store.md`).** A row written by a store order carries
  `TransactionDto.storeOrderId` (additive; absent on every other row), its organization, no `tripIds`, and
  `tripTitle` = "Store purchases" in the caller's language (the statement's group title; the trip dates are absent).
  Clients that title a row with no `tripIds` themselves keep working; one that wants the store group reads
  `storeOrderId`. Such a row belongs to its order: `PUT` and `DELETE /api/transactions/people/{id}/{txId}` on it
  answer 409 `CONFLICT` with the sentence to show ("This row belongs to store order {number}. Record a refund on
  the order instead."), and a `storeOrderId` sent by a client is never stored.
- **CONTRACT CHANGE (2026-11-19): a new transaction must name a real trip.** `POST
  /api/transactions/people/{id}` without `?trip=` (or with `trip=none`, an unknown trip, or a trip that has no
  organization) is now 400 `VALIDATION_FAILED`; it used to save a row bound to no trip, with no organization, for a
  site administrator (everyone else was already 403 without a trip). `POST /api/transactions/groups` is held to the
  same rule: a NEW group needs `?trip=`; an existing group amended without one keeps the trip it is on, and a member
  being added joins that trip; no group moves to a trip of another organization (400). A new row takes its trip's
  organization. `PUT /api/transactions/people/{id}/{txId}?trip=` on a stored row that is on NO trip binds it to
  that trip, and that bind is held to the same rule: an unknown trip, a trip with no organization, or a trip of
  another organization than the row's is 400 `VALIDATION_FAILED` and nothing is saved. A row already on a trip is
  never moved by a `PUT`, and a `PUT` without `?trip=` keeps the row where it is. A `PUT` without `?trip=` on a
  row that is on NO trip is 400 `VALIDATION_FAILED` too (it has no trip to keep): name a real trip of its
  organization to save the edit; `DELETE` still works. `POST /api/transactions/groups` without `?trip=` on a
  stored group that is on no trip is refused the same way. The apps create no transactions.
- **An Org Finance Viewer reads a trip's books (2026-12-30).** `GET /api/transactions/trips/{tripId}` answers the
  trip's finance roles and, as the website's trip ledger always did, a holder of `viewFinances` in the trip's OWN
  organization; a grant in another organization answers 403 `FORBIDDEN`. Reads only: every write still takes
  `tripFinAdmin`.
- **A finance role reaches one trip's books (2026-11-12).** `tripFinView` / `tripFinAdmin` are roles on the trip
  named by `?trip=` (or the path's `{tripId}`), and since this date they reach only the rows BOUND to that trip
  (`tripIds` contains it) plus the trip's own ledger; the role alone used to open every person's whole ledger.
  Nothing changes for a person reading their own ledger or a managed family member's (the apps' only use): all
  rows, whatever `trip` says. For staff: `GET people/{id}?trip=` lists only that trip's rows of the person;
  `GET people/{id}/{txId}`, `PUT` and `DELETE` answer 404 `NOT_FOUND` for a row on another trip's books (or on
  none); `GET trips/{tripId}` lists the roster's rows on that trip's books only; `POST people/{id}?trip=` needs
  the person to be on the trip (roster, or a registration that is not `NOT_REGISTERED`), else 403 `FORBIDDEN`;
  `POST groups?trip=` needs every member BEING ADDED to be on the trip, and every row the group already has on
  its books (403): a member who already has a row keeps it while that row is on this trip's books, even after
  leaving the trip, so a client must send withdrawn members back unchanged (leaving one out deletes their row);
  the one rule is `TransactionsCommands.mayKeepInGroup`. And
  `GET groups/{gid}/people/{pid}` answers 404 for another trip's group. A missing or unknown `trip` is 403 for
  anyone but a site admin, who reads and writes every ledger. A `PUT` never moves a row to another trip: it binds
  a row that has no trip yet and otherwise leaves the binding alone.
- **Trip to-do's** (`/api/trips/{tripId}/todos`, not used by the apps; gates since 2026-11-12, following
  `trip/todo.xhtml`). `GET` (the list, one todo) needs the caller to be able to read the trip (roster, `tripMgr` /
  `tripView`, or managing someone on it), else 403; an unknown trip is 404. Creating and editing a todo, and editing
  anybody's status with its `priority`, `visibility` and `owner`, are for the trip's managers (`tripMgr`, site
  admin): a Viewer (`tripView`) reads everything and writes nothing. A traveler's
  `PUT {dataId}/statuses/{personId}` works only on a status that already exists (staff assign tasks), is
  USER-visible, and is theirs, a managed family member's, or one they own; on it they may write `notes`, and move
  `statusValue` only when the status's owner is them (or the family member they act for). Anything else is 403.
- **Mail** (`POST /api/mail`, 2026-11-12): `from` must be a mailbox on one of the caller's sending domains (their
  organization's allow-list; every verified domain for a site admin), the website's mail-merge rule; otherwise
  422 `VALIDATION_FAILED` "The From address must use one of your verified sending domains." A missing `from` is
  refused the same way. Since 2026-11-24 the `body` goes through the same mail allowlist as the website's merge
  (`RichTextHtml`: no script, frame or video): what is mailed is the cleaned markup, and the answer's
  `formattingRemoved` (boolean) says whether the cleaner dropped anything. A body too long, holding a paste the
  cleaner cannot read, or saying nothing once cleaned is 422 `VALIDATION_FAILED`, naming the problem.
- **Mail preview** (`POST /api/mail/preview`, 2026-11-16): `{"personId", "template", "subject"?, "tripId"?}` answers
  `{"rendered"}` (plus `"subject"` when one was sent). The template is the website mail merge's text: `{{field}}`
  substitution (`MergeText`), never evaluated, over the template as the mail allowlist cleans it (`RichTextHtml`, the
  scheduled message's list since 2026-11-23: no script, frame or video; colors, alignment, tables and web images
  kept), so `rendered` is the cleaned markup. It was EL until medjugorje#79, which let an org-scoped `emailAdmin` run
  code on the server. 422 `VALIDATION_FAILED`, naming the problem, for text still holding `#{` or `${`, an unknown
  field, a trip field with no `tripId` the caller may mail, or a field the caller may not use (address and passport
  status: site admin or the trip's `tripMgr`; balance: the trip's finance viewers), a template longer than a scheduled
  message may be, a link address too long to read, or a paste (usually an image) too large to send. Fields are checked
  on the cleaned template, the one that is filled. `personId` blank means the caller; anyone else must be someone the
  caller may mail (403 otherwise).
- **Photo mention search** (`GET /api/photo-chat/mention-search?q=`, 2026-11-12): returns only people who share
  an organization with the caller (it searched every account before), matched by name and by what each person
  shares with everyone, in last-name order; a caller in no organization gets an empty list. Shape, limits and
  the 429 brake are unchanged, except that since 2026-11-24 a `q` whose longest word has fewer than two characters
  is 400 (the people-search minimum; "k p" included).

See the plan and the backend docs; wired in the next phases. Chat: `GET /api/chat/my-channels` (`unread` is a
boolean; `unreadCount`, 2026-11-20, is the number of other people's unread messages, at most 100, which the apps'
badges show as "99+" above 99, and 0 when `unread` is false; a chat with no read cursor reports exactly 1, the old
dot, however many messages it holds: one never opened, or, for a reader with no chat membership row, one not read
and its reader not seen for 90 days (since 2026-12-26; it was "not read in the last week" for everyone));
`/api/chat/channels/trip:{tripId}/messages?since&before&order=newest&wait≤25&limit&rver&mver`; `POST messages` with
`Content-Type: application/vnd.trip.chat.v1+json` `{body, clientMessageId, replyTo, attachments[{key,title,hidden}],
onBehalfOf?}`. `onBehalfOf` (2026-10-10) is a family manager acting as a member: the message is still authored by the
caller (membership, mute, rate limit, photos, adminship are all theirs) and comes back with `onBehalfOfId` set; every
client renders the byline "Author on behalf of Member" from the two ids and the page's `displayNames`. Allowed only for
someone the caller manages who is on the trip's roster; else 403 `ON_BEHALF_NOT_ALLOWED` (drop the stamp and tell the
sender, the text is not refused). Edits and deletes keep the stamp; reply quotes name the author only. Since 2026-11-24
a `body` of only whitespace is refused 400 `MESSAGE_EMPTY` on a send that carries no attachments and on an edit (`PATCH
messages/{msgId}`), exactly as a missing or empty `body` already was. Since 2026-11-24 a NEW reaction on a removed
message (`PUT reactions/{msgId}/{emoji}`) is refused 404 `NOT_FOUND`, as for a message that does not exist, while
`DELETE reactions/{msgId}/{emoji}` still takes one's own reaction back off it. A page carries
`displayNames` AND `avatars`, both keyed by personId and covering the same people (authors, on-behalf members, quote
authors, mentions, reactors): `avatars` holds an absolute profile picture URL, and someone with no picture is ABSENT
rather than mapped to null or "" -- a named person with no entry is the signal to draw their initials (and to forget a
picture that person has since deleted). The photo thread (`GET /api/photo-chat/thread`) carries the same two maps. Chat
photos: `POST /api/chat/channels/trip:{tripId}/photos` with a raw `image/*` (or `application/octet-stream`) body,
optional `cropX,cropY,cropW,cropH` (source pixels, all or none) → `{key, smallKey, contentType, size, width, height,
url, smallUrl}`; the keys go into a send's `attachments`. The apps' trip Photos page adds photos the same way
(2026-10-12): stage each, then ONE send carrying every key (the channel's per-message cap, default 10), since the album
(`/api/media/slots/tripChat-{tripId}`) is filled only from chat; there is no separate album upload. **A photo may be
attached by REFERENCE** (2026-11-17, `docs/album-picker.md`): a send's attachment whose `key` is `album:{mediaId}` (the
id of an album row, from the album sources below) attaches that album photo without copying it, when the sender may use
it in this chat (same organization, an album they may open, not hidden; otherwise 400 `BAD_ATTACHMENT`). The message
then carries an attachment with the ORIGINAL's `s3Key`/`thumbKey` and **`ref: true`** (absent on every ordinary photo).
A client shows it like any photo and should offer neither rotate nor the public-site toggle for it (both are refused:
403 `FORBIDDEN` and 404); removing it removes only the reference. If the original is removed its URLs stop answering, so
a `ref` photo that fails to load reads as "no longer available". A `ref` attachment's `width`, `height`, `rev` and
`thumbKey` follow the original on every history or poll read (it may have been rotated where it was shared), with NO
`mutationsVersion` bump in the referencing channel: a client replaces a held message with the copy a later history read
returns. When the original is removed, a `ref` attachment comes back as a tombstone that keeps `ref: true` (keys,
caption and dimensions cleared, `deletedAt` set to the epoch, no `deletedBy`): drop any cached copy and show "no longer
available" rather than "deleted by". **Album sources** (2026-11-17): what a chat's "Choose from Albums" offers comes
from the website dialog's own rule, not from the trips a client holds: `GET
/api/chat/channels/trip:{tripId}/album-sources` → `[{tripId, title, startDate?, current, photoCount, withheld}]`, the
albums of the chat trip's organization the caller may open (on that trip's roster, holding `tripView` or `tripMgr` for
it, or managing its album), the chat's own trip FIRST with `current: true` (listed even
while empty, but only to someone who may open its album), then newest trip first, each with at least one photo or one
withheld; `withheld` counts the hidden photos never offered. Then `GET .../album-sources/{albumTripId}/photos` → that
album's offered rows as `MediaItemDto` (images only, none hidden, album order; `[]` for an album the caller may not pick
from, never saying why), each one a send here accepts. Use these rather than `/api/media/slots/`, which an organization
admin who is not on that trip cannot open. Both refuse exactly as a photo upload does (`checkAttach`: 403 with the
send's code, 400 `BAD_ATTACHMENT` when photos are off, 400 `BAD_CHANNEL`), and spend no upload allowance. A client of an
older server (404 on `album-sources`) may fall back to the same-organization trips it holds. A posted photo's
public-site flag may be revisited at any time by the uploader or a chat admin (2026-10-12): `PATCH
/api/chat/channels/trip:{tripId}/photos?key=` `{hidden, messageId?}` (`messageId` is only a hint; the server finds the
message by key) moves BOTH copies, the attachment in the message (the `mutationsVersion` bump makes polling clients
refetch it) and the album row; 403 `FORBIDDEN` for anyone else, 404 `NOT_FOUND` for an unknown or deleted photo. The
same two may rotate a posted photo a quarter (2026-10-30): `POST /api/chat/channels/trip:{tripId}/photos/rotate?key=`
`{direction:"left"|"right", messageId?}` → `{key, thumbUrl, fullUrl, width, height, rev}`. The key is UNCHANGED (it is
the photo's identity: its `photo:{key}` thread, reactions and album row join on it), so the stored renditions are
overwritten in place and `width`/`height` are the turned ones; 400 `BAD_CHANNEL`/`BAD_ATTACHMENT` (no key or direction),
403 `FORBIDDEN` "You can only rotate photos you posted.", 404 `NOT_FOUND`, 409 `CONFLICT` while the same photo is
already being rotated, 422 `BAD_ATTACHMENT` for an animated GIF, 500 `STORE_FAILED`. It bumps `mutationsVersion` so
polling clients refetch the message. Non-idempotent: never auto-retry it, never queue it offline. Every `ChatAttachment`
in every payload carrying messages (history, poll, photo thread, send response) has `rev` (an int, ABSENT when 0) = how
many times it was rotated, and the URL rule for every client is `base + key + ("?r=" + rev if rev > 0)` (the CDN ignores
the query; the server invalidates the CDN path itself). `MediaItemDto` (the album, `GET /api/media/...`) likewise
carries `rev` (0 when never) and `thumbUrl` (the small rendition, else the object), and its `url` and `thumbUrl` already
end in `?r={rev}` when `rev` > 0. For that, a trip's own members get the whole `tripChat-` album from `GET
/api/media/slots/{slot}`, hidden rows included (the website's trip media page shows them too); other viewers still get
the public filter. **A member of the trip's chat who is not on its roster** (2026-11-19: an invited chat guest, who
may belong to another organization, or a family member the chat admits) gets the album rows the CHAT shows them,
hidden ones included ("Match the chat", owner): every row when the chat shows new members its full history (the
default); with that setting off, only photos sent after they joined; never a photo whose message the chat's
retention has expired. When the trip is also listed on the site they get the public rows on top, in album order.
"Member" is the chat's own read rule (the one `GET /api/chat/channels/trip:{tripId}` applies): someone who LEFT
the chat, was REMOVED from it, or whose trip has chat turned off gets only what any other viewer gets (the public
filter when the trip is listed on the site, else 404). So a chat menu's "Photos" can call this for every chat
member; the website's trip photos page admits them by the same rule.
Media administrators (2026-11-12): the whole album, hidden rows included, also goes to whoever manages THAT album (a
global media admin, the media editor of the trip's own organization, the trip's manager); a media
editor of another organization is an ordinary viewer there (the public filter, or 404 when the trip is not listed on the
site). On the product's own host (unitetrip.com, where the API reaches every organization) "listed" means more: someone
who may not read the trip (not on its roster, no role on it, managing nobody on it) and belongs to another organization
gets its album only when the trip has "Show on homepage" on AND its organization allows shared sites, else 404 "No such
slot.". The trip's dates play no part: an album stays open after its trip ends. A library slot (`home-docs`, ...)
answers an admin with the items of the site the request is for, hidden included, never another organization's; `GET
/api/media/{id}` shows an admin a hidden item only when it is theirs to manage on that site (otherwise hidden reads as
404, as for everyone). On a host that is no organization's the library is the SITE library (the rows with no
organization), a site administrator's alone: `GET /api/media`, `POST /api/media/upload-url`, `POST /api/media` and
`POST /api/media/refresh` answer 403 `FORBIDDEN` to anybody else, a library slot shows them only its visible items,
and `GET`/`PUT`/`DELETE /api/media/{id}` treat a row with no organization that is no album photo as absent (404; `GET`
still shows a visible one). An organization's library on its own host, and album photos, are unchanged. `POST
/api/media` and `PUT /api/media/{id}` answer 422 `VALIDATION_FAILED` for a `slot` that
belongs to another feature (`tripChat-...`, `lodging-...`, `receipts-...`) unless a PUT leaves the item's own slot
unchanged: photos enter an album only through the chat upload. Nor does a photo leave one: a `PUT` on an album photo
answers 422 for any other `slot`, a blank one included, and a body without `slot` keeps the stored one.
`DELETE /api/media/{id}`, and a `PUT` that changes its
`key`, answer 409 `CONFLICT` for a stylesheet a page still links (the message names the pages; 2026-11-26), so no page
links a missing file. `GET
.../invite` also answers `canAdminister`, the chat-admin signal the apps use for moderator-only items. Refusals: 429
`RATE_LIMITED` + `Retry-After` (40 uploads / 10 min per person, shared with the website), 403 with the send codes
(`MUTED`, `FORBIDDEN`, `CHANNEL_ARCHIVED`), 400 `BAD_ATTACHMENT` (photos off, bad crop, empty body), 413
`ATTACHMENT_TOO_LARGE` (the channel's `maxAttachmentBytes`), 422 `BAD_ATTACHMENT` (not an image). URL bases: `GET
/api/media/bases` → `{chatPhotos, profilePhotos, remote}` (absolute, end in `/`; a stored `s3Key` resolves as
`chatPhotos + key`). Payments: the start and quote body is `{tripId, amounts, donation, sandbox, returnUrl}`,
`amounts` being person id → dollars for `tripId`. Since 2026-12 it may instead carry `tripAmounts`
(trip id → person id → dollars) to pay several trips of `tripId`'s organization in one charge, each amount on its own
trip's books. A body with both shapes is a 400. Every trip other than `tripId` must be one
`GET /api/payments/form?tripId=` offers that person, or the start is a 400. That GET answers `{tripId,
people:[{personId, trips:[{tripId, title, balanceCents, coveredByCredit, pageTrip}]}], othersApart}`: for the caller
and each family member they manage, `tripId` first at any balance, then each other trip of the organization with an
amount due. `othersApart` means some due trip is paid on its own screen (another processor or fee rule).
`docs/payments.md`, "Per-trip amounts", has the rules. The shipped apps send `amounts` only. `POST
/api/payments/quote` (answers `sandboxAllowed` and `processorLabel`, the
processor's display name for the screen's footer), `POST /api/payments` → `{paymentId, approvalUrl?, publishableKey?,
clientSecret?, merchantName}` -- `approvalUrl` set = a redirect processor (PayPal): open it and come back through the
return URL; `clientSecret` + `publishableKey` set = a Stripe PaymentIntent: present the native PaymentSheet with them
(`merchantName` is the organization's display name), then `POST /api/payments/{paymentId}/complete {token}` (`token`
null for Stripe) and read `status` (`recorded`, `sandbox`, `pending` = nothing is recorded yet: a bank debit is
processing, the payer owes a step, or the processor could not be asked (`kind` says which), `mismatch` = the money was
received but the payment is held for an administrator, `failed`, `cancelled`; an unknown payment, or one that is not
the caller's, is a 404), or `POST /api/payments/{id}/cancel` when the sheet is dismissed. Since 2026-12-10 the answer
also carries, additively, what the website's result page shows (`docs/payments.md`, "After a payment attempt"):
`kind` (`received`, `refunded`, `sandbox`, `canceled`, `failed`, `bankReturned`, `verifyFailed`, `declined`, `settling`,
`verifyBank`, `unfinished`, `checking`, `held`, and since 2026-12-13 `recording`: the processor has the money and it
goes on the balance once the processor posts its fee, usually seconds, so call `complete` again shortly; finer than
`status`, which keeps its values: `recording` is `pending`), `headline`, `body`,
`next` (nullable) in the caller's language, `startedAt` (ISO instant), `paidAt` (ISO instant, 2026-12-11: when a
`received` or `refunded` payment went on the balance; null otherwise, and absent from an older server; the web result
shows it as "Paid" in place of the start), `mailExpected` (whether the server will really mail the payer when it
clears or fails), and for `verifyBank` an `action` object `{type: "verify_bank_account", url,
depositsBy, microdepositType}`: open `url` (Stripe's hosted micro-deposit verification page, read fresh from Stripe on
every call and never stored, so call `complete` again rather than keeping it) in a browser; `depositsBy` is an ISO
date or null; `microdepositType` is `descriptor_code` (one $0.01 deposit with an SM code) or `amounts`. A manually
entered bank account in PaymentSheet (delayed methods are allowed) reaches `verifyBank`; it is not a capture to
retry, and the server moves it to `settling` when Stripe reports the payer verified. The cancel answers 200 `{cancelled,
state}`: `cancelled: false` means THIS call did not cancel it -- the payment was already finished or already canceled (a
replayed cancel), the processor is still settling it (a bank debit in flight cannot be canceled, 2026-11) or already
holds the money (it is then recorded instead), or the processor could not be reached. `state` (2026-11; null for a
payment that is unknown or not the caller's, and absent from a server that predates it) is the payment's stored status
after the call, and with `cancelled` it is what settles the client's attempt. The apps follow ONE rule, and a client
must not keep an attempt "awaiting confirmation" on any answer but the last:

- `cancelled: true`, or `state` `CANCELLED` or `FAILED`: the attempt is canceled.
- `state` `RECORDED` or `CAPTURED`: the money was taken (a `CAPTURED` payment may be held for an administrator
  to review), so the attempt is completed; the payer is not asked to pay again.
- no `state`, or a 4xx answer: the attempt is canceled (nothing of the caller's is open under that id).
- `state` `CREATED` (the processor could not be reached, or a bank debit is settling) or a state the client
  does not know: the attempt is left as it is and NOT retried from the outbox (a retry at the head of a FIFO
  queue would hold every later write); the client stops counting it as awaiting 24 hours after it was started.

A transport failure of the PayPal capture answers `pending`, never `failed` (2026-11): the money may have moved, and a
later `complete` converges. `POST /api/payments/{paymentId}/method {type}` (2026-11; `type` is the processor's payment
method type, `us_bank_account`, `klarna` or `card`) → `{paymentId, creditFeeCents, totalCents, totalFormatted, changed,
pricedFor}`, or 409 `PAYMENT_METHOD_NOT_ALLOWED` (since 2026-12-12) for a type the payment's processor does not allow or
does not know (the payer picks another; its `message` says so; "allow" is the list the payment started with, as at
capture): re-prices a payer-pays Stripe payment for the picked
method (the website's Payment Element calls it on its `change` event; since 2026-12 the apps call it on every pick in
Stripe's FlowController, see "In-app checkout" below) and answers the current total either way; `pricedFor` = the one
method the total is priced for (`us_bank_account`, or since 2026-12-12 a pay-later method: `klarna`, `affirm`,
`afterpay_clearpay`, `zip`), null for the card estimate (a refused re-price answers `changed` false and the old
`pricedFor`); `creditFeeCents` is the fee the PAYER pays on top (since 2026-12-14): 0 when the organization covers it,
which includes a bank debit on a trip whose Payment Settings have the organization cover the bank account fee
(`bankFeeCovered`), so the total is then the amount alone. Only a method outside the list the payment started with, or a
gross mismatch, is held at capture (`complete` answers `mismatch`); any other method is recorded, the credit short by
its fee over the quote (docs/payments.md, "A fee higher than quoted is the payer's"), which on a `bankFeeCovered` trip
includes any method but a bank debit paying a bank-priced total. So the page keeps Pay off while the pick disagrees with
`pricedFor` (`methodLocked` was dropped 2026-12-09; no app read it); 404 for a payment the caller may not act on (its
payer, a site admin, and for a checkout the trip's
registration admins). `POST /api/webhooks/stripe/{configId}` is Stripe's, not a client's: no session, authenticated by
the `Stripe-Signature` header; it takes the four `payment_intent.*` events plus `charge.refunded` /
`charge.refund.updated` (a dashboard refund becomes a ledger row) and `charge.updated` (the processor's fee, posted
after the charge succeeded, is stored on the payment). Audit: `GET /api/audit?org&before=<ISO
instant>&actor&action&outcome&text&limit` → `{events[], searchedBackTo, complete, degraded, nextCursor}`; `org` is an
organization's id, or `site` for the site trail (the records of no organization with a site of its own), which only a
site administrator reads and which is also what a host that is no organization's answers with no `org`. A `body` may
carry the formatting markup (`**bold**`, `*italic*`, `__underline__`, `~~strike~~`, `- `/`1. ` list lines; the grammar
is `trip/docs/chat-formatting.md`) beside `@{personId}` tokens; it is text, never HTML, and the app renders it with
`ChatMarkup.swift`.

### In-app checkout (2026-12; both apps; `docs/payments.md`, "After a payment attempt")

All additive: an older app ignores every field below, and every existing key keeps its meaning.

**Picking a method (Stripe FlowController).** Since 2026-12 the apps present a started Stripe payment through
PaymentSheet's FlowController: the app's own screen shows "Pay with", the payer picks a method in Stripe's options
sheet, and the app calls `POST /api/payments/{paymentId}/method {type}` with the picked method's type on EVERY pick
(`us_bank_account`, `klarna`, `card`, `apple_pay`, `google_pay`, `link`, ...). Since 2026-12-12 the start body of an
inline processor (`POST /api/payments`, `party/checkout`) also carries `allowedMethods`, the types the organization's
processor allows, by every name a pick may report (a card's wallets `apple_pay` and `google_pay` beside `card`; the
sheet should offer no other: the intent excludes the rest), and `ownPricedMethods`, the allowed
types with a price of their own (`us_bank_account`, `klarna`, ...): every other type is priced as a card. An app uses
the server's `ownPricedMethods`, falling back to `us_bank_account` alone (all an older server priced) only when the
field is absent. A pick of a type the processor does not allow answers 409 `PAYMENT_METHOD_NOT_ALLOWED`: Pay
stays off and the app shows that answer's `message`, not a retry. Pay stays disabled while the call is in flight, and
while the answer's `pricedFor` disagrees with the pick: THE rule (2026-12-12; before it, only the bank debit had a price
of its own) is that a `pricedFor` method needs that same pick, and the card estimate (`pricedFor` null) with a pick that
has a price of its own (`ownPricedMethods`) disagrees, but only when the payer pays the fee: an organization that
absorbs fees, or a processor without that method's pricing, answers unchanged with no `pricedFor`, and the card total
stands for every method. An app build from before this rule keeps Pay on for a pay-later method at the card price; the
server holds such a payment at capture. The registration party quote has no fee flag: `feeCents > 0` means the payer
pays it. A non-200 keeps Pay disabled with a retry. The button shows `totalFormatted`. The same applies to a payment
started by `party/checkout`.

**One result body.** `POST /api/payments/{paymentId}/complete`, the describing cancel below, and the at-once
completion of `party/checkout` (a free party) and `party/offline` all answer the same object
(`PaymentsResource.resultBody`). As everywhere in the API, a null field is ABSENT from the JSON. Beside `status`,
`message`, `dryRunLines` and `kind` it carries:

- `chipSeverity`: `success`, `warning`, `info`, `danger`, or `""` (quiet); the color of the status chip
- `paymentId`
- for a DESCRIBED outcome (every `complete` and describing cancel; NOT the at-once completion of a free or offline
  party, which carries none of these and no `mailExpected`): `headline`, `body`, `next`, `startedAt`, `paidAt`,
  `mailExpected`, `action` as above, and
  - `tripId` (the payment's page trip)
  - receipt facts: `amountFormatted`, `orgName`, `tripTitles` (array, one title per trip), `processorName`,
    `reference` (the processor's reference to an in-flight payment; absent otherwise)
  - "Paid with" (additive, 2026-12-12): `paymentMethod`, the processor's codes for what paid, `{type, brand, last4,
    wallet, bankName}` (`type` always: `card`, `us_bank_account`, `klarna`, `link`, ...; `brand` and `last4` a
    card's (`visa`, `4242`), `wallet` the wallet a card was paid through (`apple_pay`, `google_pay`), `bankName` and
    `last4` a bank debit's; each absent when unknown), and `paymentMethodLabel`, the same in the request's language
    ("Visa ending in 4242", "Bank account ending in 6789 (STRIPE TEST BANK)", "Klarna"). Show the label as a receipt
    fact; both are absent for a payment captured before 2026-12-12, one not captured yet, PayPal, and a kind the
    server has no words for, so show nothing then
  - `orgContactEmail`: where payment and refund questions go (the organization's contact address; absent when it has
    none). Apple and Google do not handle these refunds.
  - `recordedBefore` (boolean: this payment was already on the balance before this call), `cancelRefused` (a
    sentence, or absent: a cancel the processor refused, shown ON the result)
  - `steps`: `[{label, detail, state, at}]`, the timeline, `state` one of `done`, `current`, `todo`, `failed`; `at`
    an ISO instant or absent. Times are shown in the device's clock: format `startedAt`, `paidAt` and `at` locally.
    A step without `at` shows its `detail` as written; the first step ("Payment started") is the moment
    `startedAt` names, and its `detail` is that moment in the organization's zone, so show `startedAt` there.
    Since 2026-12-14 the "Paid" step carries `at` too (when the processor took the money).
  - `statement` (additive, 2026-12-14; the web result's itemized receipt, `action/PaymentStatement`): absent (null)
    when the caller may not see the payment, else `{itemized, lines, donation, fee, feeNote, total, refunded,
    paidBy, references, stripeUrl, lookupUrl}`. `itemized` is false when no money moved (canceled, failed,
    declined, still pending): then `lines` is empty and `donation`, `fee`, `feeNote`, `total` and `refunded` are
    absent, so show no itemized receipt and no "Total charged", only `paidBy` and the references. Otherwise `lines`:
    `[{name, trip, amount, you}]`, each person's credit as CREDITED (less any fee over the quote), `trip` its trip's
    title (absent for none), `you` true for the caller's own line; `donation` absent for none; `fee` what the
    payment carried for fees ("$0.00" when the organization covered them; absent for an offline payment, which no
    processor charged) and `feeNote` whose it was in the request's words ("added to the total", "covered by {org}",
    "taken from the credit" for a bank-priced total the trip covers the fee of, paid another way), absent when it
    was nobody's; `total` the amount charged; `refunded` absent unless refunded (show it as a minus line after the
    total). The lines, donation and fee add up to `total`. `paidBy` names the payer when the caller is someone else
    (a family member, an admin), absent otherwise. `references`: `[{kind, value}]` in order (the processor's own,
    PayPal's transaction id, ours), each copyable, `kind` one of `stripePaymentId` (Stripe's `pi_...`),
    `paypalOrderId`, `paypalTransactionId` (PayPal's capture id, which its activity and receipts call the
    Transaction ID), `processorReference`, `ourPaymentId` (fixed names, `PaymentStatement.RefKind`); the app labels
    them itself. `stripeUrl` (the payment in Stripe's dashboard) and `lookupUrl` (the staff "Find a payment" page on
    this payment, absolute and on the payment's organization's own site) are for staff who may look the payment up,
    absent for everyone else.
- for a registration checkout: `checkout: true` and `registered: [{personId, name, registrationType, price,
  statusCode, status, ticketCode}]` (`statusCode` the enum name, `status` its label, `price` formatted; `ticketCode`
  null until minted). `registered` is filled for `kind` `received` and `refunded` only, from the stored
  registrations, read fresh; for every other kind it is `[]`: for a waiting kind (`settling`, `checking`, `held`,
  `verifyBank`) nobody is registered yet, for a failure kind nobody was registered. Not a checkout: neither key.

**Payments in progress.** `GET /api/payments/open?org={orgId}` → `[{paymentId, tripId, tripTitles, amountFormatted,
startedAt, kind, severity, actionNeeded, sandbox, checkout}]`: the CALLER's own unfinished payments with that
organization, as payer (a family manager's payment for a member is the manager's), newest first; `kind` is
`verifyBank`, `settling`, `held` or `checking`; `tripTitles` an array as in the result body; `severity` `warning`
when `actionNeeded` (a bank account to verify), else `info`. A payment started and walked away from is never listed.
No `personId`: the strip shows whenever the viewer acts for the statement's person, but the list is always the
caller's. 400 without `org`. A row opens its result through `complete`.

**A ledger row's payment.** `TransactionDto.paymentId` and `paymentCheckout` (boolean): the payment that wrote the row,
present only when the caller is that payment's payer; the row then offers "View payment" (`complete` again).

**Where a trip is paid.**
- `GET /api/payments/destination?tripId=` → `{tripId, inApp, howToUrl}`: `inApp` true when the trip's payments are
  taken in the app (the website's payment page; `howToUrl` then absent); otherwise `howToUrl` is the absolute "How to
  pay {Organization}" page on the trip's owning organization's site. An unknown trip is a 404. For a trip's own
  screens (overview, its Balance tab).
- `GET /api/transactions/statement?org={orgId}&personId={id}[&personId={id}...][&trip={tripId}]` → `{orgId,
  orgName, state, balanceCents, trips:[{tripId, title, assigned, store, balanceCents, payableInApp, coveredByCredit,
  payOffered}]}`: the organization statement the website's Balance page draws (each `personId` checked like `GET
  people/{id}/balances`, 403 if any fails; several = the family's; none = the caller's own; 400 without `org`).
  `state` is `OWES`, `CREDIT`, `PAID_UP` or `NO_ACTIVITY`; balances are cents, NEGATIVE when owed. The trips come
  newest first, then the store purchases (`store` true), then the rows on no trip (`assigned` false); those two have
  no `tripId`. As on the page, every trip of that organization a subject is on that has not ended has its card even
  with no rows yet (balance 0, so an early payment can be offered); `trip` (the trip the app shows) keeps its card
  after it ends. Unlike the page, `org` is never swapped for the subjects' default organization: one they have
  nothing with answers its own empty statement, and one they cannot reach answers none (`orgId` absent, `trips:
  []`). `payOffered` (paid in the app, an amount due or no rows yet, and not covered by a credit elsewhere) is when a
  trip card offers "Make a payment".

**Describing cancel.** `POST /api/payments/{paymentId}/cancel` with the body `{describe: true}` answers the result
body above plus `cancelled` and `state` (the website's cancel-return: a cancel the processor refused, or a bank debit
that is settling, comes back as that payment's real result, with `cancelRefused`). Without the body the answer is
unchanged (only a JSON object whose `describe` is the boolean `true` opts in; the endpoint still declares no
request type, so the shipped apps' bodiless post is untouched). `cancelled` is true when this call (or an earlier one)
canceled it and nothing was refused. A replayed describing cancel reads `cancelled: true`. An unknown payment, or one
that is not the caller's, is a 404, as for `complete`. "Try again" in the apps is a describing cancel, then a fresh
start; never `complete` after a refused cancel of a redirect processor (a PayPal capture is a write).

**Quotes.** `POST /api/payments/quote` adds `processorLive` (the processor uses live keys: the dry-run-off wording);
`party/quote` adds `sandboxAllowed`, `processorLabel` and `processorLive`.

## Store (Accept `application/vnd.trip.store.v1+json`; 2026-12; backend `docs/store.md`)

One organization's store: pickup only, paid through the organization's own processor. Two resources.

### Storefront (`/api/storefront`): anyone, no sign-in

**No sign-in, no session, no cookie**, GET only, rate-limited per address (`store.rate.limit` requests per
`store.rate.windowSeconds`; 429 `RATE_LIMITED` + `Retry-After`). A signed-in caller gets exactly the anonymous
answer. Tenancy rules: `docs/discover-tenancy-review.md`, "Storefront". Every miss is the SAME 404 `NOT_FOUND`
("Not found."): an unknown organization, one with no store or a closed one, an organization the request's host
does not serve (an organization's own host answers only itself; the home site answers every organization), an
unknown product, and a product that is not for everyone.

- `GET /api/storefront/{orgId}` → `{orgId, name, sellerName, introHtml, timeZone, taxMode (NONE|MANUAL),
  categories[], pickups[], products[], policyUrl, storeUrl}`. `Cache-Control: public, max-age=60`.
  - `pickups[]` = `{id, name, address, instructions, taxLabel, ratePpm}`: the open pickup locations. `ratePpm`
    is the combined sales tax rate there in PARTS PER MILLION of the taxable amount, a whole number: `82500` is
    8.25%, `83750` is 8.375%, `0` for a store that collects none. Show it as `ratePpm / 10000` percent, keeping
    up to four decimals and no trailing zeros ("8.375%"), and never compute tax from it: the quote's `taxCents`
    is the tax. A quote's and an order's `pickup` carry the same field.
  - `products[]` = `{productId, slug, title, subtitle, descriptionHtml, category, kind, pictures[], options[],
    variants[], fromCents, availableFrom, availableUntil, minPerOrder, maxPerOrder (0 = no limit), featured,
    finalSale, tripGear, pickupNote, visibility, pageUrl}`: ACTIVE products of `EVERYONE` visibility with a
    variant on sale, featured first. `pictures[]` is the trips API's picture shape (`key, url, url480, url960,
    alt, width, height, placeholder`), the cover first. `options[]` = `{name, values[], swatches{value:
    "#rrggbb"}}`; `variants[]` = `{variantId, optionValues[], priceCents, compareAtCents, pictureIndex, active}`.
    `availableFrom` / `availableUntil` are ISO local date-times in `timeZone`. Money is integer cents (USD).
    `pageUrl`, `policyUrl` and `storeUrl` are pages on the organization's own site.
- `GET /api/storefront/{orgId}/products/{productId}` → one such product, by id or slug.
- `GET /api/storefront/{orgId}/quote?cart=v1|{variantId}:{qty}|...&pickup={pickupId}` → a quote (below) as a
  visitor who is not signed in. `Cache-Control: no-store`. `pickup` is optional while the store has exactly one
  open location.

### Store (`/api/store`): signed in

- `POST /api/store/{orgId}/quote` `{lines: [{variantId, qty}], pickupId}` (or `cart`, the same text as above) →
  the quote for THIS caller, who may be shown products the storefront withholds (signed-in only, or for the
  travelers of a trip): `{lines[], problems[], subtotalCents, taxCents, totalCents, itemCount, taxKnown, payable,
  taxMode, pickup, closesAt}`. `lines[]` = `{variantId, qty, productId, title, optionLabel, unitCents, lineCents,
  taxCents, pictureUrl, problems[], notices[]}`; a line the caller may not be shown, that is not in the
  catalog, or whose product is no longer for sale carries only `variantId`, `qty` and `problems`. A problem is
  `{code, detail, message}`: codes
  `UNKNOWN_ITEM, NOT_FOR_SALE, VARIANT_UNAVAILABLE, NOT_VISIBLE, NOT_OPEN_YET, ORDERING_CLOSED, BELOW_MINIMUM,
  ABOVE_MAXIMUM, OUT_OF_STOCK` on a line and `EMPTY_CART, STORE_CLOSED, NO_PICKUP_LOCATION, PICKUP_UNAVAILABLE`
  on the order; `message` is the sentence to show. `taxKnown: false` means the store collects tax and no pickup
  location is chosen yet, so the total is not final. Prices a client sends are never read.
- `POST /api/store/{orgId}/checkout` (`X-Trip-Api`) `{lines | cart, pickupId, expectedTotalCents, acceptTerms,
  sandbox, returnUrl}` → the payments API's start body (`paymentId` plus `approvalUrl`, or `clientSecret` and
  `publishableKey` for the native sheet, and `merchantName`) plus `orderId` and `orderNumber`. Complete and
  cancel it exactly like any payment (`POST /api/payments/{id}/complete`, `.../cancel`); the completion writes
  the order, which is then at `GET /api/store/orders/{orgId}/{orderId}`. An order that costs nothing is recorded
  at once and answers `{status, message, paymentId, orderId, orderNumber}` instead (no `approvalUrl`, no
  `clientSecret`). `expectedTotalCents` must be the `totalCents` of the quote the buyer saw; `acceptTerms` must be
  true (the store's Terms of Sale and Refund Policy at `policyUrl`); `returnUrl` follows the payments rule. The
  buyer is charged exactly the quote's total: the store adds no processing fee. Refusals: 400 `BAD_REQUEST`
  (no `expectedTotalCents`, a `returnUrl` that is not allowed, a start the processor refused), 400
  `TERMS_REQUIRED`, `PICKUP_REQUIRED` or `NOT_PAYABLE` (`message` lists each problem), 403 `FORBIDDEN` (a
  sandbox run by someone who is not the store's staff), 409 `TOTAL_CHANGED`, `OUT_OF_STOCK` or `STORE_CLOSED`
  (quote again), 404 as above.
- `GET /api/store/orders?org={orgId}` → the caller's own orders with that organization, newest first.
- `GET /api/store/orders/{orgId}/{orderId}` → `{orderId, orderNumber, orgId, sellerName, status (NEW,
  READY_FOR_PICKUP, PICKED_UP, PARTIALLY_REFUNDED, REFUNDED), createdAt, lines[], pickup, subtotalCents,
  taxCents, totalCents, refundedCents, refundedTaxCents, taxMode, readyAt, pickedUpAt, pageUrl}` for its buyer
  (or the store's staff); `lines[]` = `{productId, variantId, title, optionLabel, unitCents, quantity, lineCents,
  taxCents, finalSale, pickupNote, pictureUrl}`, as the order kept them at the sale. The instants are ISO local
  date-times in UTC. Anything else is the one 404. Orders stay readable while the store is closed.

## Push notifications (`/api/push`, Accept `application/vnd.trip.push.v1+json`; 2026-09-13)

All person-level, so the app calls the home host. Device tokens are tied to the refresh-token selector
(`AuthSession.currentSelector`): every sign-out and session revocation prunes the device server-side, so the
app never unregisters explicitly.

| Route | Body → Response |
|---|---|
| `PUT devices` | iOS: `{token: hex, environment: sandbox\|production, selector, label, appVersion: "1.0.0 (19)"}`; Android (2026-10-10): `{kind: "android", token: <FCM registration token>, selector, label, appVersion}` → `{devices:[…]}`; 400 bad token/environment; 403 selector not the caller's (the app forgets its record and re-registers on the next foreground) |
| `DELETE devices/{id}` | `id` = listing id or full token → `{removed:true}` |
| `GET prefs` | `{enabled, quietHoursStart: "HH:mm"\|null, quietHoursEnd, timeZone, devices:[{kind: ios\|android\|web, id, label, environment? (ios), origin? (web), registeredAt: epochSeconds, lastSeenAt: epochSeconds}]}` |
| `PUT prefs` | `{enabled?, quietHoursStart?, quietHoursEnd?, timeZone?}` absent = unchanged, `""` clears → same as GET |
| `POST test` | → `{sent, outcomes:[{kind, label, outcome}]}` to the caller's own devices (Debug row in Settings) |
| `GET/PUT /api/chat/channels/{id}/prefs` | `{mentionEmail, dailyDigest, pushMode: OFF\|MENTIONS\|ALL}`; PUT sends only the changed fields; absent `pushMode` reads as `ALL` (since 2026-12-16; `dailyDigest` absent reads as on) |
| `GET /api/chat/channels/{id}/invite` | → `{canInvite, enabled}`; read-only, never mints. `enabled` is the site switch (`chat.invites.enabled`), `canInvite` this caller in this chat (anyone who can post, plus chat managers). The thread asks once when it opens and shows the Invite button only on `true` |
| `POST /api/chat/invites/redeem` | `{trip, token}` → `{result: ok\|invalid\|disabled\|archived\|removed, tripId}` (2026-10-13). The phones' side of an invite link opened as a universal / app link: `trip` as the link spelled it (`/i/<22-char packed uuid>/<selector>.<validator>`, or the older `?trip=<uuid>&token=`), `tripId` always the full id. Always 200 when well formed; the client words the result and, on `ok`, refreshes its channels and opens that trip's chat |
| `POST /api/chat/channels/{id}/invite` | → `{url, expires}`, a fresh multi-use link (`/i/{trip}/{selector}.{validator}` on the trip's site, about 85 characters for the QR code; was `/trip/chatInvite.jsf?trip=..&token=..` before 2026-10-13) every call, and the epoch second it stops working (2026-10-16) -- each one is a seat against the chat's outstanding-links cap, so the app keeps the link per chat on the device until `expires` (the website keeps one per session) and never mints just because a screen reopened. 403 `FORBIDDEN` when `canInvite` is false; 409 `CONFLICT` when the chat refuses right now (archived, or at the cap); cookie sessions need the CSRF header, bearer tokens do not (2026-09-14) |

The app registers after sign-in (`enableAfterSignIn`: the permission prompt once, then
`registerForRemoteNotifications` every time) and re-sends the registration when the token, selector or app
version changes or the record is a day old.

APNs payload the app parses (`PushPayload`): `aps` (`alert{title,subtitle,body}`, `badge`, `sound`,
`thread-id`, `interruption-level`, `mutable-content`), plus top-level `kind` (`chat.mention`, `chat.reply`,
`chat.photoComment`, `chat.announcement`, `chat.message`, `registration.approved`, `payment.recorded`,
`trip.reminder` (a scheduled trip message; `link` is the trip's payments for a balance reminder, else
`unitetrip://trip/<id>`), `support.request`, `test`), `link` (`unitetrip://…`, routed in-app), `url` (https
fallback, opened in the browser), `channelId`, `messageId`, and `image` (https JPEG on `files.visitqueenofpeace.com` or
`*.unitetrip.com`, only with `mutable-content: 1`; the notification service extension attaches it). A
background push is `{"aps":{"content-available":1}}` alone: the app refreshes channels and trips and sets
the icon badge to the total unread messages (the sum of `unreadCount`).

FCM (Android) is data-only: the same keys as strings (`kind`, `title`, `subtitle`, `body`, `threadId`, `link`,
`url`, `channelId`, `messageId`, `image`, `badge`, `passive`), the silent refresh being `{kind: "silent"}` alone;
the app builds the notification (a channel per kind, big picture from `image`, `setNumber(badge)`) and routes a
tap through `link`. Full shape: `docs/push-notifications.md`, "Wire contract".

Simulator recipe (no server needed): save a payload as `push.apns` with a top-level
`"Simulator Target Bundle": "org.paulsens.unitetrip"` and run `xcrun simctl push booted push.apns`.

## Trip money: budget and expense report (web-first; not yet used by the apps)

Both wrap the web pages' beans (`docs/budget.md`, `docs/expense-report.md`) and share ONE gate: **read** = site
admin, `tripMgr`/`tripFinAdmin`/`tripFinView` on the trip, or `viewFinances` in the trip's organization (not
the global row, which grants nothing since 2026-11); **write** = site admin,
`tripMgr` or `tripFinAdmin` on the trip. Writes need the CSRF header (`X-Trip-Api`) and answer 403 without it or
without the write gate; a refusal is 400 `VALIDATION_FAILED` whose `message` is the page's own sentence; an unknown
trip is 404. Money goes IN as plain numbers (`1440`, `255.83`) and comes OUT in `summary` as display strings
(`"$1,440.00"`, `"-$60.00"`); the `*Form` objects echo numbers back. Each report is ONE row per trip saved by a
versioned put, so two simultaneous writes can refuse one as "Saved by someone else: reload the page and try again."

### Budget (`/api/budget`, Accept `application/vnd.trip.budget.v1+json`)

- `GET /api/budget/trips/{tripId}` → `{inputs:{people, tripNights, perPersonBudget, toBill}, lines:[LineForm],
  lodging:[LodgingLineForm], summary:BudgetPage}`. `LineForm` = `{id, kind: SHARED|INDIVIDUAL, category, name,
  amount, perNight, note, payee, percentMode, percent, percentOf, onSite, split, sharedTrip, individual}` (`split`
  lines carry their two parts, and `amount` is their sum; `category` is a category id of the trip's organization: an
  old fixed name such as `TRANSPORTATION`, or a UUID for one the organization added, or `category:sub` for a
  SHARED line that names a sub-category under a Split category (`LEADER:AIRFARE`); on an INDIVIDUAL line it is
  optional, and empty when the line has none; `docs/budget.md`, "Categories"); `LodgingLineForm` =
  `{id, offerId, nights, people, rooms, singles, payee, note, onSite,
  needsRooms, needsSingles, defaultPayee}`. `BudgetPage` carries the page's rows and figures:
  `sharedRows`/`individualRows` `[{id, name, category, note, payee, amount, percentLabel, individualLabel,
  sharedTripLabel, unsplit, onSite, perNight, total}]`,
  `lodgingRows` `[{id, label, ratePlanName, quantities, priceLabel, costLabel, revenue, hotelCost, margin,
  perPersonPrice, perPersonCost, singleAddOn, totalPerPersonGround, toBillReference, priceMissing, costMissing,
  deletedOption}]`, `payees` `[{name, category, items, amount, fullNote}]`, `otherRows` `[{name, category,
  payee, amount, fullNote}]` (`fullNote` only where a split line made the amount smaller),
  and `sharedTotal, individualExtras, estimatedPerPerson, lodgingRevenue, lodgingCost, lodgingMargin,
  perPersonBudget, toBill, toBillDollars, unsplitLines, toBillRange, estimatedGroundPerPerson, overallLabel,
  overallAmount, onSiteTotal,
  otherTotal, tripTotal, moneyToCollect, warnings[]`. A trip with no budget answers `exists:false` with the
  roster's head count and the trip's nights pre-filled.
- `PUT /api/budget/trips/{tripId}/inputs` `{people, tripNights, perPersonBudget, toBill}` → `{ok:true}`.
- `POST /api/budget/trips/{tripId}/lines` / `PUT .../lines/{lineId}` `{kind, category, name, amount, perNight,
  note, payee, onSite, percent, percentOf, sharedTrip, individual}` → `{id}`. `percentOf` (a line id of the same
  kind) makes it a percent line taking `percent` (12.5 = 12.5%) of that line, and `amount` is ignored; `onSite`
  (paid during the trip) defaults to true. `category` is an id or a name of one of the trip's organization's
  categories, or `category:sub` (ids or names) on a SHARED line of a Split category; an INDIVIDUAL line may
  leave it out (none) and takes no Split category. On a SHARED line of a Split category (or one already saved in
  two parts) that is not a percent
  line, `sharedTrip` and/or `individual` (dollars) enter it as two parts: its amount is their sum,
  `amount` is ignored, and only `individual` counts where payments are listed; on any other line both are
  ignored and `amount` is used. `DELETE .../lines/{lineId}` → `{ok:true}` (already gone also succeeds; refused
  while a percent line follows it).
- `POST /api/budget/trips/{tripId}/lodging` / `PUT .../lodging/{lineId}` `{offerId, nights, people, rooms, singles,
  payee, note, onSite}` → `{id}`; `DELETE .../lodging/{lineId}` → `{ok:true}`.
- `POST /api/budget/trips/{tripId}/clone` `{fromTripId}` → `{ok:true}`; 400 unless this budget has no lines and the
  source is another of the SAME organization's budgets the caller may read.
- `GET /api/budget/trips/{tripId}/pdf` (Accept `application/pdf`) → the budget as a PDF (`Content-Disposition:
  attachment`); 403 for a caller who may not read it.
  Since 2026-11-24 the API's three PDFs (this one, the expense report, a signed waiver) name the file exactly
  as the website's downloads do (RFC 6266): `filename="..."` reduced to ASCII as before, followed by
  `filename*=UTF-8''...` with the real name percent-encoded. A client that reads only `filename` sees no change.

### Expense report (`/api/expenses`, Accept `application/vnd.trip.expense-report.v1+json`)

- `GET /api/expenses/trips/{tripId}` → `{header, advances:[AdvanceForm], currencies:[CurrencyForm], lines:[ExpenseForm],
  payments:[PaymentForm], receipts:[...], summary:ExpensePage}`. `header` = `{submittedBy, paymentInstructions}`;
  `AdvanceForm` = `{id, type, date, currency, amount, party, personIds, recordTransaction, note, transactionLine,
  transactionId}` with `type` one of `CASH|CREDIT|PARTICIPANT|RETURNED|OTHER`, `amount` a positive magnitude in
  `currency` (RETURNED is subtracted), `party` the kind's "who" answer, `personIds` the participants, `transactionId`
  the Payment transaction a participant entry recorded (null until it did); `CurrencyForm` = `{code, rate, note,
  existing, rateLocked}` where `rate` is foreign units per ONE US dollar (`0.83` = "1 USD = 0.83 EUR") and
  `rateLocked` is why the rate cannot change now (null while it can); `ExpenseForm` = `{id, date,
  category, description, currency, amount, budgetLineId, note, paidStatus}` with `paidStatus` one of
  `NOT_PAID|ORG|REIMBURSED` (`NOT_PAID` is "Claimed" and counts in the balance; `ORG` and `REIMBURSED` both read "Paid
  separately": still spent, but not part of the balance. A read answers `ORG` for either, and a write of either onto
  a line already paid separately keeps the stored one), `date` a LocalDate or null ("Various"), `amount` in the line's
  OWN currency, `category` a category id of the trip's
  organization, or `category:sub` for a sub-category under a Split category (`LEADER:AIRFARE`; any category that
  is not itself Split; a write also takes names, "Leader : Airfare"), and `budgetLineId` a budget
  line or lodging line id (null = not in budget). `PaymentForm` = `{id, date, amount, method, note, lineIds}` with
  `amount` SIGNED dollars (negative = the submitter paid the organization back) and `lineIds` the expenses it settles
  (may be empty). `receipts` = `[{id, lineId, title, pdf, url, thumbUrl}]`, `lineId` null for a report-level receipt.
  `ExpensePage` = `{exists, status (Draft|Submitted|Partly paid|Overpaid|Settled, from the balance and never from
  which expenses a payment names), statusKey (`draft|submitted|partly_paid|overpaid|paid`), tripTitle, tripDates,
  orgName,
  submittedBy, submittedLine, submitted, cashAdvance (the worksheet's signed total), advanceNegative, advanceRows:[{id,
  number, typeLabel, dateText, party, amount, usd, negative, rateMissing, note, transactionLine}], advanceCount, total,
  paidSeparately, claimed, paymentRows:[{id, ref ("P1", "P2": its number), dateText, amount, negative, method, note,
  lines, lineCount, recordedLine}], paymentsTotal, balanceLabel ("Due to X", "Still due to X", "Overpaid. Due back
  to X" or "Settled"), balance (unsigned), balanceToSubmitter, settled, balanceHint ("No payments outstanding" once
  settled, else null), balanceNote, totalRows:[{key, style (`head|less|sub|final`), swatch, label, hint, amount (with
  its operator), tone}] (the trip cost worked down to the balance), barParts:[{key (`sep|adv|pay|due|back`), cents}],
  canRecordPayments, unpaidCount, linesWithoutReceipt, currencyRows:[{code, rateText, inverseText, note, lines,
  foreignTotal, usdTotal, rateMissing}], budgetRows:[{id, section, label, category, budget, spent, remaining,
  remainingNegative, notInBudget, note, unsplit}] (`budget` of a split line of a Split category is its
  individual costs only, and its `note` reads "plus $1,000.00 in shared trip costs", null otherwise; `unsplit`
  marks a line that could be split and is not, which counts in full), budgetTotal, spentTotal, remainingTotal,
  lineRows:[{id, dateText, category, categoryCode (the accounting code shown under it; null when none),
  description, amountText, usd, foreign, rateMissing, budgetLabel, receiptCount, note, paidKey, paidChip, paymentId}],
  reportReceipts, warnings[]}`. Dollar figures are computed on every read at the CURRENT rate; `balance` (the claimed
  expenses less the cash advanced and the payments) is unsigned and `balanceLabel` says who it is due to, or
  "Settled". A row's `paidChip` is "Paid separately" or the `ref` of the payment that settles it.
- `PUT /api/expenses/trips/{tripId}/header` `{submittedBy, paymentInstructions}` → `{ok:true}`.
- `POST /api/expenses/trips/{tripId}/advances` / `PUT .../advances/{advanceId}` `{type, date, currency, amount,
  party, personIds, note, recordTransaction, newCode, rate}` → `{id, transactionId}`; `DELETE .../advances/{advanceId}`
  → `{ok:true}`. The edit gate. `currency` must be `USD` or one the report has, or `"__new"` with `newCode` and
  `rate` to add one in the same save. A PARTICIPANT entry needs at least one `personIds` entry, each a person on
  the trip. `recordTransaction: true` records ONE Payment transaction (category "Payment", note "Cash given during
  the trip", the USD figure, the entry's date or today) for the one person picked, only when the caller passes
  the settle gate (site admin or `tripFinAdmin`) and the entry has none yet; otherwise it is ignored and
  `transactionId` is null. The transaction is never changed or deleted from here: an edit or delete of the entry
  keeps it (the page warns).
- `POST /api/expenses/trips/{tripId}/submit` → `{ok:true}` (stamps the caller and now; 400 while there are no
  expenses); `POST .../unsubmit` → `{ok:true}`.
- `POST /api/expenses/trips/{tripId}/email` → `{ok:true}`: emails the report to the organization's treasurer (the
  `finance.treasurer.email` setting) as one PDF with its receipts appended; 400 when no treasurer is set or the
  send fails. `summary.treasurerEmail` (null when none) and `summary.emailedLine` say whether and when.
- `GET /api/expenses/trips/{tripId}/pdf[?receipts=true]` (Accept `application/pdf`) → the report as a PDF, its
  receipts appended when asked; 403 for a caller who may not read it. This is how an app gets the receipts with a
  bearer token today.
- `POST /api/expenses/trips/{tripId}/currencies` `{code, rate, note}` → `{code}`; `PUT .../currencies/{code}`
  `{rate, note}`; `DELETE .../currencies/{code}` (400 while an expense or an advance uses it). USD never has a row.
  A currency's rate is locked (2026-12-19) while the report is submitted and while an expense in that currency is in
  a recorded payment: a PUT that changes `rate` is refused (400) with the form's `rateLocked` reason. A PUT that
  changes only `note` is always allowed, and so is adding a new currency.
- `POST /api/expenses/trips/{tripId}/lines` / `PUT .../lines/{lineId}` `{date, category, description, currency, amount,
  budgetLineId, note, paidStatus}` → `{id}`. A blank `category` takes the matched budget line's. `currency` must be
  `USD` or one the report has, unless `rate` is sent too, which adds that currency in the same save. An edit keeps the
  line's receipts. `DELETE .../lines/{lineId}` → `{ok:true}` and deletes its receipts. An expense in a recorded payment
  is locked (2026-12-19): it cannot be edited at all or deleted (400) until the payment lets it go, and its
  receipts cannot be detached or deleted (400), though new ones can still be uploaded and attached.
- `POST /api/expenses/trips/{tripId}/payments` / `PUT .../payments/{paymentId}` `{date, amount, method, note,
  lineIds}` → `{id}`; `DELETE .../payments/{paymentId}` → `{ok:true}`. FINANCE ADMINS ONLY (site admin or
  `tripFinAdmin`): a trip manager gets 403 "Finance admin required.". Each `lineIds` entry must be a NOT_PAID
  expense in no other payment. With any payment the status is Paid once every NOT_PAID expense is in one, else
  Partly paid.
- `POST /api/expenses/trips/{tripId}/receipts[?lineId=&name=]` with a RAW body (`image/*`, `application/pdf` or
  `application/octet-stream`; the bytes decide, not the header) → `{id, url, thumbUrl}`. No `lineId` = a
  report-level receipt; `name` is the file name shown. 413 `PAYLOAD_TOO_LARGE` over 16 MB; images are stored at
  most 1280 px on the longest side. `DELETE .../receipts/{receiptId}` → `{ok:true}`: off every place it is
  attached, and the file deleted.
- One receipt may be attached to several expenses and to the report (2026-12-18).
  `POST /api/expenses/trips/{tripId}/receipts/{receiptId}/attach[?lineId=]` attaches a receipt the report already
  holds to one more place, uploading nothing → `{ok:true}`; 400 `VALIDATION_FAILED` when it is not on this report or
  is already there. `POST .../receipts/{receiptId}/detach[?lineId=]` takes it off that one place → `{ok:true}`; the
  file is deleted only with its last place; 400 `VALIDATION_FAILED` when the expense is gone, the receipt is not
  attached at that place, or it is not on this report (the message says which). In the GET a shared receipt
  appears once per place, same `id`.
  `DELETE .../lines/{lineId}` deletes only the receipts no other place still holds. `summary.reportReceipts` rows
  are `{mediaId, title, url, thumbUrl, pdf, size, otherCount, usedBy, locked, lockedElsewhere}` (`locked`: listed
  under an expense in a payment; `lockedElsewhere`: such an expense holds it too). Web-only today.
- `POST /api/expenses/trips/{tripId}/receipts/{receiptId}/rotate {"direction":"left"|"right"}` (2026-10-30)
  turns an IMAGE receipt a quarter in place → `{id, title, pdf:false, url, thumbUrl, rev}`; 400
  `VALIDATION_FAILED` for a bad direction, 403 without the edit gate, 404 when the receipt is not on this report,
  409 `CONFLICT` while it is already being rotated, 422 `VALIDATION_FAILED` for a PDF. Web-only today.
- Receipt URLs carry `?r={rev}` once a receipt was rotated (same path, so the query is what busts an image cache).
- Receipt `url`/`thumbUrl` are absolute app URLs (`/expense-receipts/{id}[/thumb]`), served only to a signed-in
  SESSION that may read the report (a signed-out GET redirects to login; 403 otherwise). That servlet does not
  read a bearer token today, so an app would need a session cookie or a future API download route. They are never
  media CDN URLs, and `/api/media` never lists a receipt.

## Errors

`NOT_AUTHENTICATED`(401) `FORBIDDEN`(403) `NOT_FOUND`(404) `BAD_REQUEST`/`VALIDATION_FAILED`(400/422) `CONFLICT`(409)
`ITINERARY_NOT_SHARED`(403, shared itinerary) `ALREADY_CHECKED_IN`/`NOT_CONFIRMED`(409, check-in)
`MISSING_ATTESTATION`(422) `NOT_PINNED`(409) `RATE_LIMITED`(429 + Retry-After) `STORE_FAILED`/`INTERNAL`(500). The store
checkout adds `TERMS_REQUIRED, PICKUP_REQUIRED, NOT_PAYABLE`(400) and `TOTAL_CHANGED, OUT_OF_STOCK, STORE_CLOSED`(409)
(`STORE_FAILED` is older and unrelated: a failed save). Chat adds
`NOT_A_TRIP_MEMBER, LEFT_CHANNEL, REMOVED_FROM_CHANNEL, CHANNEL_ARCHIVED, CHAT_DISABLED, MUTED, SLOW_MODE, BAD_CHANNEL,
MESSAGE_EMPTY, MESSAGE_TOO_LONG, BAD_ATTACHMENT, EDIT_WINDOW_CLOSED, EDIT_DISABLED, ON_BEHALF_NOT_ALLOWED`.

A 429 is an error body like the others: `{"error", "message"}` plus `Retry-After` (whole seconds). Since
2026-11-24 the chat and photo-thread 429s (a send, a photo upload, a comment, the three reports) are stamped with
the media type the request's `Accept` named, as every other error already was; they used to say
`application/json` regardless. The body, the codes (`RATE_LIMITED`, `SLOW_MODE`) and the header are unchanged.

A date in a JSON body that the server cannot read is 400 `BAD_REQUEST` with a `message` naming the field (the
lodging endpoints `/api/lodging/...`, 2026-11-24; they answered 500 `INTERNAL` before, and a lodging write sent
with no body at all, also a 500, is now read as an empty one). The expense report keeps its own 400
`VALIDATION_FAILED` for the same mistake.

## Curl recipes (local container)

```sh
TOKEN=$(curl -s -H 'Content-Type: application/json' \
  -d '{"email":"user2","password":"user","scope":"member"}' http://localhost:8080/api/auth/token | jq -r .accessToken)
H="Authorization: Bearer $TOKEN"; T=30692184-e927-4398-b8f9-a6e1eda1ea7b
curl -s -H "$H" http://localhost:8080/api/trips | jq '.[].title'
curl -s -H "$H" http://localhost:8080/api/trips/$T/events | jq '.[] | {title, participating}'
curl -s -H "$H" -X PUT -H 'Content-Type: application/json' -d '{"eventIds":[]}' \
  http://localhost:8080/api/trips/$T/events/participation
# Discover: no token, no cookie (medjugorje#155)
curl -s 'http://localhost:8080/api/discover/trips?q=peru&sort=departure&limit=5' | jq '{total, titles: [.items[].title]}'
curl -si http://localhost:8080/api/discover/trips | grep -i -E 'cache-control|etag|set-cookie'
# past list and a public album (local mode seeds the ended "Assisi and Rome Retreat 2026", six public photos)
curl -s 'http://localhost:8080/api/discover/trips?when=past' | jq '[.items[] | {title, photoCount}]'
curl -s http://localhost:8080/api/discover/trips/c5a0f0b3-6f1e-4d1a-9a57-2f5d1b7e8a41/photos | jq 'length'
# org host (bearer is host-independent; the trip list is host-filtered)
curl -s --resolve acme.localhost:8080:127.0.0.1 -H "$H" http://acme.localhost:8080/api/trips
# phase-3 endpoints
curl -s -H "$H" http://localhost:8080/api/trips/$T/roster | jq '.people[] | {preferredName, roles}'
curl -s -H "$H" http://localhost:8080/api/orgs/mine | jq '.[] | {name, slug, siteUrl}'
curl -s -H "$H" http://localhost:8080/api/media/bases
curl -s -H "$H" http://localhost:8080/api/family | jq '{id, canManage, members: [.members[].preferredName]}'
ME=$(curl -s -H "$H" http://localhost:8080/api/auth/me | jq -r .person.id)
curl -s -H "$H" -X POST -H 'Content-Type: image/jpeg' --data-binary @pic.jpg \
  "http://localhost:8080/api/people/$ME/photo?cropX=0&cropY=0&cropW=400&cropH=400"
curl -s -H "$H" -X POST -H 'Content-Type: image/jpeg' --data-binary @pic.jpg \
  http://localhost:8080/api/chat/channels/trip:$T/photos
curl -s -H "$H" -X POST -H 'Content-Type: application/json' \
  -d "{\"travelers\":[{\"personId\":\"$ME\",\"options\":{}}]}" \
  http://localhost:8080/api/trips/$T/registrations/party
# check-in scan flow on the demo conference (admin token; Trinity is CONFIRMED with a ticket)
C=c0f3a7d1-5b2e-4c88-9a1d-7e4f2b6c8d05
TT=$(curl -s -H "$H" "http://localhost:8080/api/trips/$C/registrations/lookup?q=trinity" | jq -r '.[0].userId')
CODE=$(curl -s -H "$H" http://localhost:8080/api/trips/$C/registrations/$TT | jq -r .ticketCode)
curl -s -H "$H" http://localhost:8080/api/trips/$C/registrations/ticket/$CODE | jq '{name, registrationType}'
curl -s -H "$H" -X POST http://localhost:8080/api/trips/$C/registrations/$TT/checkin | jq .checkedInAt
curl -s -H "$H" http://localhost:8080/api/trips/$C/registrations/counts | jq '{checkedIn, confirmed}'
# acting as a family member (user2 = Ken manages Lucy, who is on the Spring Demo roster)
LUCY=$(curl -s -H "$H" http://localhost:8080/api/family | jq -r '.members[]|select(.first=="Lucy").id')
curl -s -H "$H" -X POST -H 'Content-Type: application/vnd.trip.chat.v1+json' \
  -d "{\"body\":\"Lucy will be late\",\"onBehalfOf\":\"$LUCY\"}" \
  http://localhost:8080/api/chat/channels/trip:$T/messages | jq '{authorId, onBehalfOfId}'
# waivers: what Lucy must sign on a trip, then Ken signs for her (both boxes)
curl -s -H "$H" "http://localhost:8080/api/trips/$T/waivers?personId=$LUCY" | jq '.waivers[] | {title, version, standing}'
curl -s -H "$H" -X POST -H 'Content-Type: application/json' \
  -d "{\"personId\":\"$LUCY\",\"version\":2,\"agreed\":true,\"authorityAttested\":true}" \
  http://localhost:8080/api/trips/$T/waivers/<waiverId>/accept | jq '.satisfied'
```

## Moderation, blocking, account deletion (2026-09-13; backend `docs/moderation.md`)

Report (202 `{reported, id, response}` where `response` is "within 24 hours"; 404 when the reporter cannot see the
content; 429 + `Retry-After` after 10 reports/hour): `POST /api/chat/channels/trip:{tripId}/messages/{msgId}/report`
`{reason}`, `POST /api/photo-chat/comments/{msgId}/report?key=` `{reason}`, `POST /api/photo-chat/report?key=`
`{reason}`. Reporting a PHOTO (2026-11-19, Discover's "View photos") needs only that the caller is signed in and may see
the photo: any photo that is not hidden (every row of a listed trip's public album, `GET
/api/discover/trips/{id}/photos`, upcoming or ended), whether or not the caller is on the trip, on the home host
(unitetrip.com) or the trip organization's own; a hidden photo is 404 to anyone the trip's photo threads do not admit.
The app sends `POST /api/photo-chat/report?key={the photo's key}` with `{"reason": "..."}`, the CSRF header for a cookie
session (a bearer token needs none), signed in: a signed-out caller is 401 `NOT_AUTHENTICATED`. Sends and edits are
refused with 400 `BLOCKED_CONTENT` when the body hits the site's blocked-words list.

Blocks (`/api/me/blocks`, media type `vnd.trip.blocks.v1`): `GET` → `{personIds}`; `PUT /{personId}` (404
unknown, 400 self, 409 list full) and `DELETE /{personId}` (idempotent), both answering the whole list. The
app hides a blocked author's messages, photos and comments (`ChatRowsBuilder`, the album); the server refuses
an `@mention` of the blocker by the blocked person (403 `FORBIDDEN`).

Account (`/api/account`, `vnd.trip.account.v1`): `GET deletion-preview` → `{blocked, settleRequired,
reasons[{code, tripId, title, amountOwedCents, personName}], amountOwedCents, amountCreditCents, contactEmail,
trips[{tripId, title, status, ended}], erased[], retained[]}`; `POST delete` `{"confirm":"DELETE"}` → 200
`{deleted: true}` (every token is dead afterwards; the app signs out locally), 409 `ACCOUNT_DELETE_BLOCKED`
`{preview}` (settle-first: an open registration or a balance owed, the sole admin of an org, an unsettled
dependent), 400 wrong confirmation. Reason codes: `UPCOMING_TRIP`, `BALANCE_OWED`, `SOLE_ORG_ADMIN`,
`DEPENDENT_UNSETTLED`.
