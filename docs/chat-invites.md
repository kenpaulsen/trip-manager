# Chat guests: family access + invite links

Non-trip-members can participate in a trip's chat two ways (2026-08-12):

1. **Family**: anyone in a family (`Person.familyId` → `Family.memberIds`) with someone on the trip roster
   is a full chat member -- not just managers, as before. Implemented in `ChatCommands.isTripMember`; the
   legacy `managedUsers` loop remains for persons not yet migrated into a family.
2. **Invite link / QR code**: anyone who can post in the chat (plus chatMgr/chatAdmin) can mint a multi-use
   invite link from the chat page's Invite dialog, which shows it as a QR code (`p:barcode`, okapibarcode
   dependency) and a copyable URL. Redeeming requires an account; the landing page
   (`/trip/chatInvite.jsf?trip={id}&token={selector}.{validator}`) rides the normal `afterLoginURL` /
   `?to=` login round-trip, then writes a guest membership row and forwards into the chat.
   **The minted link is the short form `/i/{trip}/{selector}.{validator}`** (2026-10-13, `InviteLinks`):
   the UUID packed to 22 base64url characters, a 6-byte selector and a 16-byte validator, about 85
   characters on an org site against 155 before, because the link is scanned as a QR code and every
   character is a denser, less forgiving code. `InviteLinkServlet` (`/i/*` in the live web.xml) expands it
   and redirects to the landing page, so old long links and new short ones redeem through one page. 128
   bits of validator entropy is the size every other secret here uses; the stored hash verifies either
   length, so links minted before the change keep working until they expire.

## REST (2026-09-14, for the UniteTrip app)

Both on `ChatResource`, the channel path, so they share `tripIdOf`/CSRF/auth with every other channel call:

- `GET /api/chat/channels/trip:{tripId}/invite` → `{"canInvite": bool, "enabled": bool}`. Read-only by
  design: a phone asks this when a thread opens, and opening a chat must never write an invite row (the
  website mints on the Invite button, never at render, for the same reason).
- `POST /api/chat/channels/trip:{tripId}/invite` → `{"url": "...", "expires": <epoch seconds>}` from
  `ChatCommands.mintInvite` (the JSF path's `createInviteFromUi` keeps its per-session reuse, which a
  sessionless REST caller cannot share -- the app keeps the link per chat on the device until `expires`
  instead; until 2026-10-16 it minted on every thread screen, and one person opening the sheet ten times
  filled a chat's cap for a month).
  403 `FORBIDDEN` when `canInvite` is false, refused BEFORE the bean is asked so it costs no row; 409
  `CONFLICT` when the person may invite but the chat refuses right now (archived, or
  `chat.invites.maxPerChannel` reached). Cookie sessions send `X-Trip-Api: 1`; bearer tokens are exempt.
  Audited as `CHAT_INVITE` like the website's mint.
- `POST /api/chat/invites/redeem` `{"trip": "<as in the link>", "token": "<selector>.<validator>"}` →
  `{"result": "ok"|"invalid"|"disabled"|"archived"|"removed", "tripId": "<full id>"}` (2026-10-13,
  `ChatInviteResource`): the phones' half of universal / app links. A phone that opens an invite link
  sends the link's two pieces here instead of landing on the website, then opens that trip's chat.
  `trip` may be the packed 22-character form or the UUID; the answer always carries the full id. The
  outcome is the same token `redeemInvite` gives the landing page, always as a 200: a refused link is an
  answer the phone words, not a failure of the call. The association files the operating systems fetch
  (`/.well-known/apple-app-site-association`, `/.well-known/assetlinks.json`) are served by
  `WellKnownServlet` from the private overlay's `WEB-INF/well-known/`; they claim `/i/*` and
  `/trip/chatInvite.jsf` on every host the app answers on. Apple's file lists those paths; Android's claims the
  whole host, so its paths are the ones each app build's manifest lists. A trip's pages, the embed
  `/trip/tripPage.jsf?trip=<id>` and the full site page `/trip/tripDetails.jsf?trip=<id>` (medjugorje#155: the
  apps open that trip, or its Discover page when signed out), are NOT claimed yet: the apps already parse them,
  but Apple's file applies to every installed version at once, and the App Store build before that release drops
  such a link, so claiming them early would swallow every trip link tapped on an iPhone. Add them to Apple's file
  (and to `WellKnownFilesPwIT`) only once the iOS release that handles them is live on the App Store. The
  phones, in turn, must claim every host a link can be minted on (`SiteUrls.appLinkBaseUrlForTrip`):
  `unitetrip.com`, `*.unitetrip.com`, and the shared-site host from `chat.mail.baseUrl` for an organization
  without a subdomain (today `visitqueenofpeace.com`).
  A link on a host neither app lists opens the browser instead, which is how the first live link failed
  (2026-10-15). A new shared-site domain therefore means a release of both apps.
  **An organization's custom domain is never an invite host** (owner decision 2026-11-13): a custom domain
  is added online, with no app release, so no app claims it. An org with a subdomain gets its invite links on
  `https://{slug}.{base}` (claimed through `*.unitetrip.com`) even when it has a custom domain, while its mail
  and page links (`SiteUrls.baseUrl`) use the custom domain. A new link that must open the app (anything
  under the paths the association files claim) is minted through `SiteUrls.appLinkBaseUrl`, never
  `baseUrl`.

## Authorization model -- read before touching

- `ChatCommands.canParticipate(tripId, me)` is THE definition of chat access:
  `isTripMember || guestJoined(row)`. **Only a guest-marked JOINED row grants access** -- a plain JOINED
  row (rejoin, roster backfill) never does, so no path that materialises ordinary rows can become a back
  door.
- `readDenial` reads the membership row FIRST and refuses LEFT/REMOVED **before** any grant: an admin
  REMOVE ousts members and guests alike, and an invite cannot bypass it (`redeemInvite` refuses a REMOVED
  caller). `postDenial` accepts `isTripMember || guestJoined(row)`.
- **Every redemption and every first post leaves a JOINED row** (`ChatJoin`, 2026-09-20). Before that, a
  redeem by anyone who could already participate was a silent no-op: no row, no `uses` increment, no
  audit, so a family member never appeared on the roster, in `@all`, in the digest or in the mention
  list, and the link's Uses stayed 0. The row is BOOKKEEPING, not a grant -- it is guest-marked only for
  someone with no standing of their own (`!isTripMember`), so the locked rule above is untouched and a
  link can never outlive the family membership or privilege it was clicked with. A participant's row
  carries `invitedVia` (shown as a "via invite" tag beside their name) and takes `joinedAt` from the
  CHANNEL's creation, the same floor `materialize` uses, so materialising it shrinks nobody's history.
  `ChatJoin.byPosting` does the same on a first post, after the message is durable and never failing the
  send; roster members are skipped, since the trip itself already lists them everywhere.
- `rejoin` refuses anyone who is neither a trip member nor an existing guest -- before this, any session
  could write itself a JOINED row (harmless then, a hole once rows mean access). A LEFT guest may rejoin;
  `ChatMembership.with*` all carry `guest`/`invitedVia`, and dropping them in a new copy method would
  silently lock guests out (`ChatMembershipTest` pins every one).
- `viewDenial` (`ChatJoin.viewDenial`, wrapped by `ChatCommands.viewDenial`) is the read gate for an actual
  OPEN (the REST feed, the chat page's opening GET) and one of two places a LEFT row is reversed without a
  click: a trip member whose row says LEFT is put back and let in, audited as `CHAT_JOIN` "put back by
  opening the chat after leaving on ... (removed from the trip)". Coming off a trip marks the row LEFT and
  being added back never un-marked it, so a re-added traveler opened the chat to a blank thread
  (2026-10-21). The digest, export, roster and notification fan-out keep asking `readDenial` and change
  nobody's standing; a LEFT GUEST still gets `LEFT_CHANNEL` and the Rejoin button; REMOVED is never
  reversed. The page runs it only on the opening GET (`membershipStateForPage`), because initPage re-runs
  on the Leave button's postback and would undo the leave in the same request.
- The other is the trip save itself (`ChatJoin.byTripReAdd`, from `TripCommands.saveTrip`): someone the
  save puts back on the roster whose row says LEFT with reason "removed from the trip" is put back, audited
  as `CHAT_JOIN` "put back on being added to the trip again ...". Opening the chat alone was not enough: until
  they opened it, `@all`, mention mail, push and the digest all skipped them (2026-11-26, a registration
  flipped to Pending and straight back missed a trip-wide `@all`). A Leave chosen while still on the trip
  keeps its own reason and is not reversed by this; REMOVED never is.
- `tripForChatPage` overrides `TripCommands.getTripForUser` for chat: that method serves page-level
  visibility, so it answers null for a guest or a non-manager family member, and the wrapper fills that
  gap for anyone `canParticipate` admits. (Until 2026-09-20 the resolver also silently fell back to "any
  trip you can see" for a REFUSED `?trip=`, which showed a non-member somebody else's chat; an explicit id
  is now that trip or null everywhere, and `chat.xhtml` redirects to the profile page with
  `TripCommands.NO_TRIP_ACCESS_MESSAGE` as a growl.)
- The trip navigation (`TripNavCommands`): Chat follows `canParticipate`, but Overview, Details and Itinerary
  follow the member pages' own rule (`trip.seesMemberPages`), and People, To-do's and My balance each ask the
  narrower rule their own page admits by -- a guest gets exactly Chat and Photos (the album page admits a reader
  of the trip's chat). The chat's back arrow (`exitUrlForTrip`) follows the Overview's rule, not the chat's.

## Storage

- `chat_invites` table: PK `channelId`, SK `selector`; attrs `validatorHash` (SHA-256 -- the table never
  holds a working link; the full URL exists only in the minting session), `createdBy`, `created`,
  `expires` (epoch sec, doubles as TTL; redemption re-checks it because TTL lags), `uses` (best-effort).
  `ChatInviteDAO` is deliberately UNCACHED (rows authorize; a revoked link must die immediately), and for
  the same reason its point read is strongly consistent and its one read-modify-write is conditional
  (2026-11-12): `recordUse` puts with `attribute_exists(selector)`, so counting a use can never write back
  a link that was revoked after the redemption read it. It answers `false` in exactly that case.
- Guest reverse lookup: synthetic rows in `chat_members` under PK `person:{personId}`, SK = channel id -- one
  partition query feeds `myChats`, keeping the no-GSI/no-scan design, and is cached per person (an `AdjacencyCache`,
  `docs/caching.md`). These rows are NOT `ChatMembership` JSON; only `ChatDAO`'s
  `addGuestChannel`/`listGuestChannelIds`/`removeGuestChannel` touch them. `purgeChannel` orphans them harmlessly
  (`myChats` skips missing channels); re-clicking an invite self-heals a lost one.
- Redeem writes the `uses` increment FIRST (2026-11-12; it was third), then the membership row, then the
  reverse row, non-transactionally. The increment is the conditional write above, so it doubles as "is this
  link still alive": a link revoked mid-redemption is refused as `invalid` (audited as a `CHAT_JOIN`
  failure) before anybody has been let in through it. Losing a later write leaves a use counted for nobody
  (the count is informational) or hides the chat from that person's own list, and re-clicking heals both.
  The idempotent branch is an existing JOINED row that already says they are in (guest-marked, or any row
  for a participant): reverse row only, no count, no audit.

## Knobs, audit, free behavior

- `KnownSettings`: `chat.invites.enabled` (off = no new links AND no redemptions; existing guests stay),
  `chat.invites.expiryDays` (default 30, capped at the channel's archive time),
  `chat.invites.maxPerChannel` (expired rows are pruned when counting).
- Audit: `CHAT_INVITE` (mint/revoke), `CHAT_JOIN` (redeem, incl. FAILURE for bad/expired tokens and
  refused rejoins).
- These surfaces read the trip roster unioned with explicit JOINED rows, so anyone OFF the roster needs a
  row to appear in them at all: digests (`ChatDigestSender.collectForTrip`), mention roster
  (`rosterJsonForTrip`), `@all` (`ChatNotifications.everyoneIn`), moderation (mute/remove), roster listing
  on `admin/chatSettings.jsf` (badged "guest" or "via invite"; it also lists/revokes outstanding links).
  Redeeming an invite or posting once is what creates that row for a family member, a `tripView` holder or
  a site admin -- note that means an admin who posts in any trip's chat gains a row and a My Chats entry
  there, which is the same "privilege holder" rule.

## Tests

`ChatGuestAccessTest` (behavior, incl. the participant/LEFT/removed redeem cases and joining by posting),
`ChatMembershipTest` (marker survival + `withProvenance`), `ChatCommandsTest` (a `tripView` holder's first
post), `ChatInviteDAOTest` (rows), `ChatInvitePwIT` (browser end-to-end on the Summer Demo seed: mint w/ QR,
logged-out login round-trip, guest posts, guest-only Chat tab, admin badge + revoke) and
`ChatFamilyJoinPwIT` (two owned trips: a family member posting, and one redeeming, each landing on the
admin roster without a guest tag; the second also asserts Uses = 1).

## Ops

`cdk deploy TripApp` creates `chat_invites` + the task-role grant BEFORE the app deploy; enable PITR on
the table by hand afterwards (the monthly backup wildcard picks it up automatically).
