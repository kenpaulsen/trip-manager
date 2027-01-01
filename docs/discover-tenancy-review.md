# Discover: tenancy review

Discover (medjugorje#155) is the apps' signed-out trip list and search: `GET /api/discover/trips` and
`GET /api/discover/trips/{id}` (`api/DiscoverResource`), plus, since 2026-11-19, the past list
(`?when=past`) and a listed trip's public album (`GET /api/discover/trips/{id}/photos`); see "Ended trips and
the public album" below. It is **the one sanctioned ANONYMOUS read that
crosses organizations**: it answers callers with no account. (One signed-in listing crosses them too, says
more, and is accepted as such; see "The second crossing" below.) Organization is the tenancy boundary everywhere else
(`docs/org-admin.md`), so this page records exactly what crosses, on whose say, and what holds it there. Read it
before adding a field, a filter or a second public endpoint.

## The rule: what is listed

One method decides, `ListingScope.discoverable(trip, owner, today)`. A trip is listed when ALL of these hold:

| Condition | Who controls it | Where |
|---|---|---|
| "Show on homepage" is on (`Trip.openToPublic`) | the trip's managers | trip editor |
| the trip belongs to an organization that can be read | (data) | `Trip.orgId` |
| that organization's "Shared sites" is on (`Organization.allowsSharedSites()`) | the organization's admins | org Profile tab |
| it has not ended: its end date, else its start date, is today or later (the past list, `when=past`, takes exactly the trips this row alone refuses; see below) | (time) | |

Consequences that were decided, not defaulted:

- **A never-touched "Shared sites" counts as ON** (owner, 2026-11-17). The stored value is `null` for every
  organization that never opened the checkbox, and the checkbox shows it ticked. So turning Discover on lists the
  public trips of every such organization. Before the first deploy the owner gets a read-only report of which
  organizations and trips that is (and how many public trips have no organization), so any can be unticked first.
- **A trip with no organization, or naming one that cannot be read, is NOT listed.** There is nobody to consent,
  to name on the card, or to join. This is the reverse of the shared sites, where org-less legacy trips keep
  listing (`ListingScope.shows`).
- **No host widens the rule.** `discoverable` is static and never looks at the request's site; in particular it
  never consults `SiteContext.reachesEverything()`. On an organization's OWN host Discover is narrower still:
  only that organization's listed trips (`SiteContext.admits`).
- **A trip that is not listed does not exist here.** In the list, in search and by id it is the same miss as an
  id nobody ever used: `404 {"error":"NOT_FOUND","message":"No such trip."}`, byte for byte, with no validator.
  `DiscoverResource` cannot tell the cases apart, because it reads only `DiscoverIndex`, which holds listed
  trips and nothing else.
- **Being signed in changes nothing.** The resource is not `@TripApi`, never asks who is calling, and gives a
  site administrator the anonymous answer. That is also what lets the response be `Cache-Control: public`.

## The shape: what is said about a listed trip

`DiscoverTripDto` is an allow-list, built by the hand-written `DiscoverTripMapper` from values named one by one.
It is never derived from `TripDto` or `TripMapper`, so a field added to `Trip` cannot ride along.
`DiscoverTripDtoAllowListTest` pins the component names of every record in a response, and serializes a trip
holding a sentinel in every other field to prove none comes out.

| Field | From | Already public where |
|---|---|---|
| `id` | `Trip.id` | every public trip link (`/trip/tripDetails.jsf?trip=...`) |
| `title` | `Trip.getShortTitle()` | the trip card and the trip page heading |
| `startDate`, `endDate` | the dates, WITHOUT the time of day | the trip card and trip page |
| `destination` | `Trip.destination` | the trip card's place line |
| `priceText` | `Trip.estimatedPrice`, free text | the trip card and the registration block |
| `kind` | `Trip.kind` | the trip page (a conference has its own page and button label) |
| `language` | `Trip.language` (English when unset) | the home page's language sections |
| `pictures` | cover and gallery, CDN URLs | the trip card and the trip page gallery |
| `orgName` | `Organization.name` | the trip card's organization line; the org's site |
| `orgAbbreviation` | `Organization.abbreviation`, trimmed; absent when blank | see below |
| `orgId` | `Organization.id` | the org's public media and logo URLs (`org/{id}/...`) |
| `orgLogoUrl` | the logo, ONLY when the org uploaded it here | the org site's header |
| `detailsUrl` | the trip page on the org's own site | it is that public page's address |
| `registration` | `open`, `full`, `closed` or `notOpen` (a priced checkout's window not open yet; `closed` also after it closes) | the card's Full / Closed / Opens chip, the registration block |
| `registrationOpens` | the day a `notOpen` trip's window opens (`CheckoutConfig.opensAt`, day only), absent otherwise | the registration block ("Registration opens Monday, December 1") and the card chip ("Opens Dec 1") |
| `registersOnWeb` | whether the trip registers on another site | the card links there instead of here |
| `photoCount` | how many photos the public album below holds | the website's album of the trip (home page photo strip, `photoAlbums`) shows them all |
| `countries` | `Trip.countries`, ISO codes | see below |
| `tags`, `tagLabels` | the trip's tags still on the platform list | see below |

Two fields are NOT printed on an organization's site today, and cross on the owner's decision rather than on
precedent: #155 lists them in the public shape, and the owner confirmed both on 2026-11-17 when this review
pointed out that no page shows them.

- **`countries`** are codes the trip's manager picks to classify the destination (issue 154; several per trip
  since 2026-11-17). The destination text they classify is public; the codes themselves are on no page. They
  were added to be filtered on.
- **`tags`** are chosen by the trip's manager from ONE platform-wide list (`KnownSettings.TRIP_TAGS`): never
  free text, and only tags the list still offers are sent. No page shows them yet; they were added in issue 154
  to be searched on, and #155 lists them in the public shape. Until Discover they reached signed-in callers
  only (`TripDto.tags`).

A third, **`orgAbbreviation`** (the organization's short label, "CFPW"), crosses on the **owner's approval,
2026-11-17**, given knowing what it widens: until now only SIGNED-IN people saw it, though those of any
organization. No anonymous page prints it (the website shows it in the shared site's Org chip in the top bar
and on the admin pages, both signed in); across organizations it reached every signed-in caller through
`GET /api/orgs/directory` (the apps' "choose your organization" list) and `GET /api/orgs/{orgId}/site`. It was
added so the apps' public organization chip matches the signed-in one. It is the organization's own choice of
a name for itself, typed on its Profile tab next to the name Discover already sends, so it says nothing the
name does not.

Deliberately absent, each for a reason:

- `people`, staff ids and names (`director*`, `facilitator*`, `localGuide`): Discover never says who travels.
- `regLimit`, seats taken, seats left, `nonHostedRegNumber`: only the PHASE crosses. `full` does reveal that a
  limited trip reached its limit, exactly as the public card's chip does.
- `regOptions`, `paymentConfig`, `checkout`, `waivers`, `page`: registration and money belong to members. Of the
  checkout policy only two facts cross: the phase its window produces, and for a window not open yet its opening
  DAY (`registrationOpens`, owner's decision 2026-11-17), which the trip's own page shows anyone ("Registration
  opens Monday, December 1"). Never the closing time, the time of day, prices, bands or codes.
- `flyerUrl`, `nonHostedTripUrl`: typed by a manager; a phone must not call a host one organization chose on
  behalf of people who never chose that organization. The same reason `orgLogoUrl` is uploaded-only
  (`BrandingPhotos.isUploadOf`, the trip cards' rule). `registersOnWeb` is the one fact taken from the URL.
- `description`: rich HTML written for the organization's own page. The apps fetch that page (`detailsUrl`).
- the organization's contact email, admins, settings, mail domains: an organization is named, not described.

Search (`q`) reads only text derived from the DTO (`DiscoverIndex.Entry.of`): title, destination, every
country's code and name, organization name, tag labels. A word cannot match on something a response would not
show. Facets are counts of listed trips by those same public values. A facet's label (a country's name, a month,
a trip kind) is worded per request in the reader's language (`DiscoverSearch.search(..., locale)`), never stored
in the index, which is built once for every reader; it is derived from the same public value, so a label says
nothing the value does not.

## Ended trips and the public album (owner-approved, 2026-11-19)

For the apps' Discover "Past" filter and a "View photos" button on a Discover trip, the owner approved three
widenings, each kept to what an organization's site already shows an anonymous visitor:

- **An ended trip stays listed in a list of its own.** `ListingScope.discoverableEnded` is `discoverable` with
  exactly one condition reversed: the trip HAS ended. Consent is unchanged (`sharedAcrossOrgs`: "Show on
  homepage" on and the organization allows shared sites), so an opted-out organization's past trips are as absent
  as its upcoming ones, and an org-less or undated trip is still never listed. Such a trip is in the `when=past`
  list only, and readable by id (it was a 404). Precedent: the website shows ended trips' albums
  (`ListingScope.albumAcrossOrgs` already dropped the dates for that reason, "The leak this change closed"), and
  its trip pages stay up after a trip ends. The index reads the `DiscoverIndex.ENDED_WINDOW` (300) most recently
  ended trips across every organization (`OrgSet.all(SystemAuthority.discover())`, the allow-listed read across
  every organization, since trips are listed per organization, 2026-12-01), so a trip older than those is not in
  the past list: a bound on the rebuild's cost, not a rule.
- **`photoCount`** on every `DiscoverTrip` (the table above).
- **The public album**, `GET /api/discover/trips/{id}/photos`: the chat album rows a public page shows
  (`MediaCommands.getVisibleInSlot`: hidden rows never), which is exactly what the website's anonymous album
  shows. The rows are narrowed by `DiscoverTripMapper.publicAlbum`, an allow-list like the trip's: the row's
  `description` ("Uploaded by NAME in the TRIP chat") and `uploadedBy` (a person id) are NOT sent, because the
  anonymous album prints neither and Discover never says who travels; the title is the caption the album prints
  (`MediaCommands.photoCaption`). `DiscoverTripDtoAllowListTest` pins that no uploader reaches the JSON.

This second endpoint keeps the rule below that it "reads DiscoverIndex, never the DAO": the album is read when the
index rebuilds (one cached slot read per LISTED trip, beside the registrations it already reads) and held in the
entry, so a request still costs only the rate limiter's counter and a map lookup, an unlisted trip's album is the
same 404 as the trip, and a host narrows it exactly as it narrows the trip (`SiteContext.admits`). Every
chat-album write (`DAO.saveMedia` of a row in a chat slot before or after the save, so an edit that moves a photo
out of an album counts), every delete (`deleteMedia`) and every `clearMediaCache` marks the index stale, so a photo
hidden or removed leaves the public album on the next request to that server; another server learns of it within
the same bounds as a trip save ("Staleness" below).

Separate from Discover, the same day: the signed-in album read `GET /api/media/slots/tripChat-{tripId}`, and the
website's trip photos page, admit anyone the trip's chat admits (`ChatCommands.canRead`), not only its roster: an
invited chat guest, who may belong to another organization. That crosses an organization on the owner's decision,
and only in what the guest already sees: "Match the chat" (`action/ChatAlbumAccess`), the rows whose message the
chat shows them (`ChatVisibility.isVisibleAt`: nothing from before they joined when the channel hides history from
new members, nothing past its retention), hidden ones included because the chat shows those too. Someone who left
or was removed from the chat is a non-member there again. PICKING a photo from that album for a new message is a
different, narrower rule (`AlbumPhotoSource.mayOpen`, which admits no chat guest): reading shows someone only what
the chat already showed them, while picking re-shares a photo elsewhere, the album owner's call. The two differ on
purpose.

Also the same day: a signed-in person on no trip may REPORT a photo of a listed trip's public album
(`POST /api/photo-chat/report`): that was already so for any photo that is not hidden ("comments follow the
photo", `PhotoChatCommands.readDenialFor`), on any host, under the same per-person allowance as every report.

## The edges

- **No session, no cookie.** `web/SessionlessPaths` names `/api/discover/`, judged on the path the request is
  routed by (so `/api/discover;x/trips` and percent-escaped spellings count too), and `DiscoverResource` answers
  404 to any request that rule did not recognize, so the two cannot disagree; `RememberMeFilter` stands aside
  there before it looks at a session (a remember-me cookie on any other `/api/` path becomes a new session), and
  `SessionRecoveryFilter` neither loads the session nor resolves a bearer token. `DiscoverAnonymousPwIT`
  (browser tests) checks the real container: no `JSESSIONID`, with and without a remember-me cookie.
- **GET only**, pinned by `ApiSurfaceTest`. Joining is the existing signed-in registration, which is where
  `OrgCommands.joinOnRegistration` writes the membership; browsing joins nothing.
- **Rate limit** per client address, one count for the list, a trip and its photos (`api/PublicRateLimiter`,
  settings `discover.rate.limit` / `discover.rate.windowSeconds`, default 120 per 60 s; IPv6 counted by /64). It fails
  open: a cache outage does not take the list down. A refusal writes no audit row, so an anonymous script cannot
  fill the trail.
- **Cost.** Every request, a 304 included, costs ONE shared-cache command: the rate limiter's counter increment
  (`PublicRateLimiter.check`), made before anything else so a refusal is cheap. After that a request reads
  `DiscoverIndex`'s in-JVM snapshot: no table, no scan, no further cache read. A request that finds the snapshot
  a minute old is answered from it at once and starts ONE background rebuild (stale-while-revalidate,
  single-flight); the request after that rebuild sees its result. That one request also resolves the rebuild's
  mapper (CDI lookups and the offered-tags setting, one cache read), so the beans are looked up where an inline
  rebuild has always looked them up. The first request after any trip or
  organization save on this server (and after `DAO.invalidate`) rebuilds INLINE, whatever the snapshot's age and
  even with a background rebuild in flight, and so does a cold start; registrations save their trip, so while
  people are registering that is once per save. A rebuild reads, all through the cache: the active trips, the
  organizations, each LISTED trip's registrations (for its open/full/closed phase), the offered tags, and each
  listing organization's logo setting. Inline and background rebuilds run under the index's one lock, so
  concurrent inline requests wait for one rebuild, and a background rebuild can never publish over a newer
  inline one.

## Staleness: how long after an opt-out a trip can still show

Turning "Shared sites" off, taking a trip off its homepage, or deleting it:

| Where | Still listed for at most |
|---|---|
| the server that took the save | nothing: `DAO.saveTrip` / `deleteTrip` / `saveOrganization` mark the index stale, the next request rebuilds |
| a client or cache holding a response | 60 s (`Cache-Control: public, max-age=60`), then it revalidates |
| another server (only during a deploy's overlap; the service runs one task) | 60 s (the index's refresh) on top of that server's near-cache lag for a write made elsewhere, by default up to 5 min (`cache.near.checkSeconds`, `docs/caching.md`). The refresh is stale-while-revalidate up to 5 min (`MAX_STALE`): between 60 s and 5 min a request is answered from the old snapshot while its background rebuild runs, and past 5 min it waits for an inline rebuild |
| an app's SAVED copy of the list (shown while the phone is offline or before the first answer arrives) | until the app next reaches the server, which replaces the copy; with no connection, a trip from the saved copy is shown only while now < max(the time the copy was saved, the trip's end) + 7 days (owner decision 2026-11-17: "Until 7 days after the end of the pilgrimage, or 7 days -- whichever is longer.") |

The registration phase and "not ended" are time-dependent and are recomputed at every rebuild, so a trip that
starts or ends drops its state at the first background rebuild after it does: within a minute while requests
keep coming, or on the first request after a quiet spell longer than 5 min (inline rebuild).

The saved-copy row is the apps' to keep (the server cannot reach into a phone): it is the one place an opt-out
can outlive the minute above, and only on a device that has not been online since. It is bounded so that a
phone left offline cannot show an organization's trips indefinitely after that organization withdrew.

## The leak this change closed

`GET /api/trips?filter=open` on the product's own host (unitetrip.com, the apps' home) is an authenticated
listing that reaches every organization (`SiteContext.reachesEverything`). Since 2026-09-14 it returned EVERY
public trip to any signed-in account, including those of an organization with Shared sites off; the apps
narrowed the list to the person's organizations, the server did not. `ListingScope.listedAcrossOrgs` is now the
one rule for that host: a trip is kept only when it is `discoverable`, or it is not crossing an organization for
this caller (a trip of an organization they belong to, or a legacy trip with no organization);
`TripsResource` adds a trip the caller may read anyway (`canReadTrip`: on its roster, managing someone on it,
holding a role on it, a site administrator). So a member of an opted-out organization still finds its open
trips in the app, and a stranger no longer can. The album of an open trip on that host
(`MediaResource.mayBrowseSlot`) had the same hole, any signed-in account could browse it, and is gated by the
sibling rule `ListingScope.albumAcrossOrgs`: the same question with the CONSENT half of `discoverable` only
(`sharedAcrossOrgs`: "Show on homepage" on, the organization allows shared sites), and the same `canReadTrip`
exception. The dates are left out on purpose: a list of trips to join drops a trip the day after it ends, but
that is when its album fills, and the website shows ended trips' albums too. Other hosts are unchanged: they
were already narrowed by `TripCommands.getPublicTrips`.

## The second crossing: what the open listing still sends (accepted by the owner, 2026-11-17)

The fix above decides WHICH trips of other organizations a signed-in caller is handed on the product's host:
only the discoverable ones. It does not change WHAT is sent about them. An entry there is the signed-in listing
shape (`TripDto` without events, its roster already narrowed to the caller's own people), not `DiscoverTripDto`.
So for a discoverable trip of an organization the caller has no tie to, any account still receives `regLimit`,
`nonHostedRegNumber`, `regOptions`, `description`, `flyerUrl`, `nonHostedTripUrl` and the staff names
(`director`, `localGuide`, `facilitators`): the fields this review lists as deliberately absent from Discover.
Discover is therefore the one ANONYMOUS read across organizations; this listing is a second, signed-in one, and
it says more.

It was left as it is because the shipped apps read those fields from this listing: Find a Trip shows an
organization chosen in Settings, and registration takes its questions (`regOptions`) from the cached entry of a
trip the person is not yet on. Narrowing the entry to Discover's fields would need the apps to fetch the
registration questions another way first. Raised by the pre-push review (trip-manager `ecd32611cc27.md` F7) and
put to the owner as "narrow it, or keep it as recorded here": the owner chose to KEEP it (2026-11-17). So this
is a sanctioned crossing, for signed-in callers only, of exactly the fields named above. Adding a field to
`TripDto` therefore sends it across organizations here for any discoverable trip: decide that when adding one.

## A third crossing: trip partners (owner-requested, 2026-12-03)

An organization's own site may list another organization's public trips in a Trip Listings section, when that
organization granted it by name and the section picked them (`org-admin.md`, "Trip partners";
`ListingScope.partnerShares`). It is not Discover and reads nothing from `DiscoverIndex`: it is the ordinary trip
card, which shows what the owner's own home page already shows anyone (title, dates, destination, estimated
price, cover picture, the registration chip, and the owner's name), with no staff-only chip. Its link goes to the
owner's own site; no page about the trip is served on the partner's host. Both consents are explicit and
per-organization, and neither Shared sites nor Discover changes because of it.

One more answer rests on the same grant. On the host of the one organization a deployment names as answering on
a shared host (`org-admin.md`, "The shared-host organization") a signed-out GET for a page about a trip of an
organization that GRANTS that organization answers a redirect to the same page on the owner's site
(`web/OldTripLinks`). It says of an id only that it is a trip of an organization that asked to be listed on
that site, it carries the id and, per page, the short allow-list of parameters a link to that page needs (a
ticket's code, an invitation's token, a payment's return, a photo, whose itinerary; each checked against the
shape the application mints, never a return target), and it reads no session. A trip of an organization
that granted nothing is served as usual there (no trip at all), and no other host ever answers this way.

**Their public albums too (owner-requested, 2026-12-31).** The same grant and the same picks let a Trip Photo
Albums section on the receiving organization's own site show a picked trip's PUBLIC album (`org-admin.md`, "A
partner's public albums"; `MediaCommands.getHomeAlbumsFor`). The owner decided that the existing grant covers
albums, with no second switch. What crosses is an allow-list, as for Discover's public album: the trip's short
title, dates, organization name and the address of its page on its own site; per photo the display copy, its
caption and that copy's key. Never the original's address, a comment, a reaction, a count or a person, and the
album is held to the stricter of both organizations' album window and minimum. Adding a field to the album
fragment sends it to other organizations' sites: decide that when adding one.

## Storefront: the second anonymous surface (2026-12, `docs/store.md`)

`StorefrontResource` (`/api/storefront/{orgId}`, `.../products/{id}`, `.../quote`) answers anyone too, and is
sessionless by the same rule (`web/SessionlessPaths`). It is NOT a read across organizations, and it stays that
way: there is no endpoint without an organization in its path, and none that lists stores.

- **Which organization.** The one in the path, and only when it has an OPEN store (`StoreAccess.isOpen`: the
  site administrator's switch, the organization's own, and a payable processor) that the request's site reaches
  (`ListingScope.reachable`, the gate of every page and API read of an organization's things: an organization's
  own host reaches only itself, the home site every organization, a shared site the organizations it curates).
  So acme's host never answers for another organization's store, whatever id is in the path.
- **One miss.** An unknown organization, no store, a closed store, an organization this host does not reach, an
  unknown product and a product that is not for everyone are the same 404 with the same body. Nothing confirms
  that an organization, a store or a product exists.
- **What is said.** Products are read as `Viewer.anonymous()`: ACTIVE and of `EVERYONE` visibility. A
  signed-in-only product, or one for a trip's travelers, is absent from the catalog, a 404 by id, and a quote
  line with a `NOT_VISIBLE` problem and nothing else (`StoreDtoMapper.line` sends no product fields for a line
  the quote withheld, nor for a product no catalog lists: one that is no longer ACTIVE, and an ACTIVE one with
  no variant on sale, which is on no shelf and a 404 by id). The shapes are allow-list records mapped BY HAND in
  `api/mapper/StoreDtoMapper`
  (`StorefrontDto`, `StoreProductDto`, `StoreVariantDto`, `StoreOptionDto`, `StorePickupDto`, `StoreQuoteDto`):
  no model object is serialized. Left out on purpose: a variant's SKU, barcode, weight and dimensions; a
  product's status, tags, tax category, sort order, creator, timestamps, version and the ids of the trips it is
  gear for (`tripGear` says only that it is); the settings' notify addresses, processor config and tax levels.
  Everything sent is already on the organization's public store pages.
- **Who is asking.** Nobody: not `@TripApi`, no `personId()`, and its `StoreAccess` is built on a caller source
  that throws, so a read that starts to depend on the caller fails at once. The catalog answers are
  `Cache-Control: public, max-age=60`; a quote is `no-store`. `Vary: Accept, Accept-Language`.
- **Rate.** `PublicRateLimiter.forStorefront()`: its own count, under `store.rate.limit` /
  `store.rate.windowSeconds`, so browsing a store and browsing Discover do not use up each other's allowance.
- **Before adding to it:** a new field goes into the DTO and `StoreDtoMapper` together, and only if a signed-out
  visitor already sees it on the store's pages; a new endpoint names one organization in its path and passes
  the same gate (`StorefrontResource.refusal`), or it needs the owner.

The signed-in `StoreResource` (`/api/store`) is `@TripApi` and gated by the same reach rule; it reads the catalog
for its caller (`StoreAccess.viewer`) and an order only by organization AND id for its buyer or the store's staff.

## Before changing any of this

- A new field: add it to `DiscoverTripDto`, to the allow-list in `DiscoverTripDtoAllowListTest`, and to the
  table above with where it is already public. If it is not public anywhere, that is the owner's call.
- A new filter or sort: it may read only `DiscoverIndex.Entry`, which is built from the DTO.
- A second public endpoint: it reads `DiscoverIndex`, never the DAO, or it needs this review again. (The album
  endpoint, 2026-11-19, does: see "Ended trips and the public album".)
