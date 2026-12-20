# Push notifications -- direct APNs + FCM + Web Push

Read this before touching anything under `push/`, `action/PushCommands`, `api/PushResource`, the
`pushMode` field of `ChatNotifyPref`, the recipient policy in `chat/ChatNotifications`, or the three
event hooks (`RegistrationCommands.approvePending`, `PaymentCommands.recordNow`,
`SupportChatCommands.notifyAdmins`). It is the backend half of the 2026-09-13 push plan; the website
(service worker, manifest, profile fieldset, `push-secret.sh`) lives in `../medjugorje/`, the app in
`../UniteTrip/`.

Ships dark: `push.enabled` (Settings → Push notifications) is the master switch and is `false` until the
secret is deployed and the App Store build is out.

## Shape

```
ChatCommands.send ─► ChatNotifications ─► CompositeChatNotifier ─► EmailChatNotifier
                                                                 └► PushChatNotifier ─┐
RegistrationCommands.approvePending ─► PushNotifications.registrationApproved ────────┤
PaymentCommands.recordNow (RECORDED, !sandbox) ─► PushNotifications.paymentRecorded ──┤
SupportChatCommands.notifyAdmins ─► PushNotifications.supportRequest ─────────────────┤
                                                                                       ▼
                     PushSender (push.enabled → person switch → devices → dedupe claim → quiet hours → badge)
                              │                              │                   │                      │
              PushDevices (person_data "push-devices")  ApnsClient (ios)   FcmClient (android)   WebPushClient (web)
                                                             │                   │                      │
                                        api[.sandbox].push.apple.com   fcm.googleapis.com v1   each browser's push service
```

Everything downstream of a request runs on a fresh virtual thread (`TripThreads.startAs(AuditActor.system(),
…)`), synchronous inside: `HttpClient.send`, never a `CompletableFuture` (`ArchitectureTest`). Nothing in the
push path can fail the request that triggered it; every gateway answers a `PushOutcome`, never throws.

## Model

**One `PersonDataValue` per person** under the reserved `DataId` `push-devices` (the `BlockListCommands`
idiom): no table, no CDK, no PITR step; deleted with the account (`AccountDeletionCommands` removes every
person-data row). Content is a `PushPrefs`:

```json
{"enabled": true, "quietHoursStart": "22:00", "quietHoursEnd": "07:00", "timeZone": "America/Los_Angeles",
 "devices": [
   {"kind": "ios", "token": "<hex>", "environment": "production|sandbox", "selector": "<refresh selector>",
    "label": "Ken's iPhone (iPhone17,1)", "appVersion": "1.0.0 (19)", "registeredAt": 1757800000, "lastSeenAt": 1757800000},
   {"kind": "android", "token": "<FCM registration token>", "selector": "<refresh selector>",
    "label": "Google Pixel 9", "appVersion": "1.0.0 (19)", "registeredAt": 1757800000, "lastSeenAt": 1757800000},
   {"kind": "web", "endpoint": "https://web.push.apple.com/…", "p256dh": "<b64url>", "auth": "<b64url>",
    "label": "Safari on Mac", "origin": "https://acme.unitetrip.com", "registeredAt": 1757800000, "lastSeenAt": 1757800000}
 ]}
```

- `enabled` defaults to **true**: registering a device is the opt-in. Quiet hours need both ends
  (`HH:mm`, in `timeZone`, UTC when unset; may cross midnight; start inclusive, end exclusive).
- **Cap 20 devices**, oldest `lastSeenAt` evicted. Phones (iOS and Android) upsert by token (re-registration
  keeps `registeredAt`), web upsert by endpoint.
- **Validation at the door:** iOS token = 32–512 lower-case hex, environment `production|sandbox`;
  Android token = 64–4096 characters of `[A-Za-z0-9_:-]` that are not all hex (an FCM registration token is
  case-sensitive and stored as given, no environment: one Firebase project serves every build). For both,
  `selector` must be a REFRESH/REMEMBER row of the caller's (`getAuthToken(selector, Cached.NO)`, never
  ACCESS) -- 403 otherwise. Web endpoint = absolute `https://` URL with a host (or `http://localhost` for
  the local recipe), `p256dh` = 65-byte uncompressed P-256 point, `auth` ≥ 16 bytes, both base64url. Shape
  only, never reachability.
- **Listing id** (`PushDevice.id()`): iOS = last 8 hex of the token; Android = last 8 hex of SHA-256(token);
  web = first 16 hex of SHA-256(endpoint). A token or endpoint never leaves the server; removal accepts the
  id or (a phone) the full token. `PushDevice.isPhone()` / `PushPrefs.phones()` name the two app kinds
  together: they get the badge and the silent refresh.
- **Per-channel choice** lives on the chat membership row: `ChatNotifyPref.pushMode` = `OFF | MENTIONS |
  ALL`, absent → `ALL` since 2026-12-16, the owner's default (the getter normalises too, for
  Java-serialized sessions written before the field). A traveler with no row at all holds the default too:
  the every-message fan-out walks the trip's people as well as the rows. The OLD `push` field
  (`DeliveryMode`) is read-only-legacy: `defaults()`/`withEmail` wrote `"push":"OFF"` into every row while
  push was inert, so it is never interpreted.

### Pruning -- who removes a device

| Trigger | Path |
|---|---|
| Sign-out / devices UI revoke | `TokenService.revokeFamily` → `PushDevices.removeBySelector` (the phone's refresh selector, iOS and Android alike) |
| Password change, credential deletion, account deletion | `TokenService.revokeAllFor` → `removeAll` (every kind) |
| Site logout hook / Disable button | `POST /api/push/webpush/unsubscribe` → `removeWebByEndpoint` |
| Remove button (site or app) | `DELETE /api/push/devices/{id}` → `remove` |
| Push service says gone (`DROP_DEVICE`) | `PushSender.deliver` → `prune` (system actor) |
| Row full | `upsert` evicts the least recently seen |

Every write is a read-merge-write under `pushDeviceLockKey(personId)` (`push:v1:devlock:{id}`, 10 s TTL,
up to 5 × 50 ms waits, then proceed with a WARN). Audit: `PUSH_DEVICE_REGISTER` / `PUSH_DEVICE_REMOVE`,
target = the person, actor = the caller when known, else `System`.

## Sending (`PushSender`)

`sendAlert(personId, payload, dedupeKey)`, in order:

1. `push.enabled` (else `skipped=disabled`) → the person's `enabled` (`off`) → devices (`no-devices`; web
   devices only when `push.web.enabled`).
2. **Dedupe claim** `tryAcquireLock(chatNotifySentKey("{eventKey}|{personId}|PUSH"), 24 h)` -- the same
   marker shape and TTL as chat email, taken BEFORE any send so a retry or a second task cannot alert the
   same person twice for one event. Event keys: the chat message id; `reg:{tripId}:{personId}`;
   `pay:{paymentId}`; `sup:{msgId}`. A null key (the test endpoint) skips the claim.
3. **Quiet hours** → the alert stays an alert with `interruption-level: passive` and no `sound`.
4. **Badge** = unread messages across every chat (`unreadCount` summed over `ChatCommands.myChatsCounted`), computed
   once per recipient per alert, iOS only; a failing count sends without a badge.
5. One gateway send per device; `DROP_DEVICE` prunes the device under the lock. After any delivered alert
   the silent marker is claimed too (the alert already woke the app).

`sendSilent(personId)`: one `{"aps":{"content-available":1}}` per iOS device (never web -- a service worker
that shows nothing loses its permission), coalesced by `tryAcquireLock(pushSilentKey(personId),
push.silent.intervalMinutes)` -- the marker's TTL IS the schedule, no scheduler thread. `0` turns it off.

`NoopCacheClient` grants every lock (documented, not fought): production has Valkey and local mode
`InMemoryCacheClient`, the two modes that matter.

## Events

| Event | Where | Recipients | Kind |
|---|---|---|---|
| Mention / `@all` | `ChatNotifications.mentionsFor` | named people whose `pushMode ≠ OFF` | `chat.mention` |
| Reply to a quoted author | `replyFor` | the quoted author | `chat.reply` |
| Photo comment / photo mention | `photoMentionsFor` | uploader / named; preference read from the TRIP channel | `chat.photoComment` / `chat.mention` |
| Every message | `everyMessageFor` (ALL_MESSAGES) | explicit JOINED rows with `pushMode == ALL`, minus author and anyone already alerted | `chat.message` |
| Silent refresh | after every ALL_MESSAGES on a trip channel | `everyoneIn(trip)` minus author minus alerted | background |
| Registration approved | `RegistrationCommands.approvePending` | the person + family managers (`approvalRecipientIds`) | `registration.approved` |
| Payment recorded | `PaymentCommands.recordNow`, `!isSandbox` only | the payer | `payment.recorded` |
| Trip reminder | `ReminderSender` via `PushNotifications.tripReminder`, only for a facilitator-APPROVED message that has push text (`docs/reminders.md`) | each addressee of the reminder's mail | `trip.reminder` |
| Support request | `SupportChatCommands.notifyAdmins` (rides `push.enabled` only, not the mail switch) | joined admins minus requester | `support.request` |
| Test | `POST /api/push/test` | the caller | `test` |

**Recipient policy split (2026-09-13):** `ChatNotifications.eligible(channelId, author, person)` answers
membership only (a real person, not the author, not LEFT/REMOVED; an implicit member is a candidate).
Notifications carry route-neutral candidates; each route applies its own preference at delivery -- the
email route `mentionEmail` + a usable address (`EmailChatNotifier.deliver`), the push route `pushMode` +
devices. A person with a phone and no mailbox is still told, and vice versa.

**Family-manager fallback (2026-09-14, `chat/OnBehalf`):** a route that cannot reach the person hands the
notification to their family managers on that same route -- a parent registers a child and often not
themselves, so the child is the one mentioned and has neither mailbox nor phone. Email: no usable address
⇒ every `mailableManagers` (creator first). Push: `SKIPPED_NO_DEVICES` ⇒ every `managersOf` (a device is
the reachability test, as for approvals). Digest: no address ⇒ the mailable managers in one send, and only on a
chosen digest (`ChatNotifyPref.digestChosen`, the box ticked at registration; never the defaults of a row the
system wrote). Each manager is gated by their OWN preference, skipped when they were named directly (told once, as
themselves), and deduped under a key naming the child (`EMAIL:for:{childId}`), so two children in one
message mean two mails. Copy names the child ("Ada mentioned Lucy", "New messages … for Lucy") and the
footer says why the manager got it. Not for `ALL_MESSAGES` (a per-person choice) and never for `OFF`
(the person's own choice). Announcements follow the same fallback.

`ChatNotification.imageUrl` carries the display rendition of a media message's first attachment (or the
commented photo's full key) for the rich push -- null for a content-free (short-retention) channel, like the
snippet. Copy: snippet; `Open the chat to read it` when content-free; `📷 Photo` for a bare media message.

## Wire contract

REST (`api/PushResource`, `@Path("push")`, `@TripApi`, media type `application/vnd.trip.push.v1+json`,
`X-Trip-Api: 1` on cookie mutations, bearer callers exempt):

| Route | Body → Response |
|---|---|
| `PUT /api/push/devices` | `{kind?: ios\|android, token, environment (ios), selector, label, appVersion}` → `{devices:[…]}`; `kind` absent = `ios`; 400 bad token/env; 403 selector not the caller's |
| `DELETE /api/push/devices/{id}` | id = listing id or a phone's full token → `{removed:true}` (idempotent) |
| `PUT /api/push/webpush` | `{endpoint, keys:{p256dh, auth}, label}` → `{devices:[…]}` (origin = request host) |
| `POST /api/push/webpush/unsubscribe` | `{endpoint}` → `{removed:true}` (idempotent) |
| `GET /api/push/webpush/key` | → `{publicKey}` (VAPID, base64url); 404 until configured (local mode: a per-JVM throwaway pair) |
| `GET /api/push/prefs` | → `{enabled, quietHoursStart, quietHoursEnd, timeZone, devices:[{kind, id, label, environment (ios) \| origin (web) \| neither (android), registeredAt, lastSeenAt}]}` -- unset strings are `""` |
| `PUT /api/push/prefs` | `{enabled, quietHoursStart, quietHoursEnd, timeZone}` absent = unchanged, `""` clears; 400 `VALIDATION_FAILED` for a bad time/zone; answers the GET shape |
| `POST /api/push/test` | → `{sent, outcomes:[{kind,label,outcome}], skipped?}` |
| `GET/PUT /api/chat/channels/{id}/prefs` | gains `pushMode`: `OFF \| MENTIONS \| ALL` (PUT absent = unchanged; 400 for anything else) |

JSF bean `#{push}` (`PushCommands`): `isEnabledFor(id)`, `quietStart(id)`, `quietEnd(id)`, `quietZone(id)`
(`HH:mm` / zone id or `""`), `zoneChoices()` (`America/*`, `Europe/*`, `Pacific/*`, `Australia/*`,
`Asia/*`, `UTC`, sorted), `savePrefsFromUi(me, enabled, start, end, zone)` (growls only on refusal -- the
page growls success), `removeDeviceFromUi(me, id)`. `ChatCommands.saveChatPrefsFromUi(mentionEmail,
dailyDigest, pushMode, bgColor, bgImage)` and `pushModeForTrip(tripId, personId)` (enum name) serve the
chat prefs dialog. No overloads: EL picks overloads by runtime type.

APNs alert:

```json
{"aps": {"alert": {"title": "Autumn Pilgrimage", "subtitle": "Maria mentioned you", "body": "…"},
         "badge": 2, "sound": "default", "thread-id": "trip:<id>", "interruption-level": "active",
         "mutable-content": 1},
 "kind": "chat.mention", "link": "unitetrip://chat/<tripId>", "url": "https://…/trip/chat.jsf?trip=…",
 "channelId": "trip:<id>", "messageId": "…", "image": "https://files…/…-small.jpg"}
```

`image` + `mutable-content` only with an image; quiet hours drop `sound` and set `passive`. Background push:
`{"aps":{"content-available":1}}`, `apns-push-type: background`, priority 5, `apns-expiration: 0`,
`apns-collapse-id: refresh`. Alerts: priority 10, expiration now + 24 h. Kinds: `chat.mention`,
`chat.reply`, `chat.photoComment`, `chat.announcement`, `chat.message`, `registration.approved`,
`payment.recorded`, `trip.reminder`, `support.request`, `test`. Deep links: `unitetrip://chat/<tripId>`,
`unitetrip://trip/<id>/photos`, `unitetrip://trip/<id>/payments` (approval, payment and a balance reminder),
`unitetrip://trip/<id>` (every other reminder: the trip itself);
`support.request` has no `link`.

FCM (HTTP v1, `FcmClient.message`): a **data-only** message, so the Android app renders the notification
itself (a channel per kind, big picture from `image`, `setNumber(badge)`) and routes a tap through the same
`link`:

```json
{"message": {"token": "<FCM token>",
  "data": {"kind": "chat.mention", "title": "Autumn Pilgrimage", "subtitle": "Maria mentioned you", "body": "…",
           "threadId": "trip:<id>", "link": "unitetrip://chat/<tripId>", "url": "https://…", "channelId": "trip:<id>",
           "messageId": "…", "image": "https://files…/…-small.jpg", "badge": "2", "passive": "true"},
  "android": {"priority": "HIGH", "ttl": "86400s"}}}
```

Every data value is a string (FCM's rule). `badge` rides only on phones, `passive` only in quiet hours (the app
drops the sound). The silent refresh is `{"data": {"kind": "silent"}, "android": {"priority": "NORMAL", "ttl": "0s",
"collapse_key": "refresh"}}`; a passive alert also goes `NORMAL`, so doze may hold it, which is the point.

Web push (JSON inside aes128gcm): `{title, body, icon, image?, url, tag, kind}` -- `body` = `subtitle: body`
(a web notification has no subtitle line), `icon` = the org's logo (`BrandCommands.lookOf`) else
`/resources/images/UniteTripLogo.png` on the trip's site, `url` absolute via `SiteUrls.baseUrlForTrip`,
`tag` = the thread id. Headers: `Content-Encoding: aes128gcm`, `TTL: 86400`, `Urgency: normal` (`low`
when passive), `Topic` = first 32 chars of base64url(SHA-256(tag)) -- the header allows 32 URL-safe chars
and a channel id is neither.

## Gateways and outcomes

`PushGateway.send(device, payload)` → `PushOutcome`: `DELIVERED`, `DROP_DEVICE` (prune), `RETRY`
(transient), `AUTH` (our credentials), `FAILED`. All three clients sit on `PushTransport` (one synchronous
`HttpRequest → HttpResponse<String>`; the JDK HTTP/2 client in production, scripted in tests).

| | APNs (`ApnsClient`) | FCM (`FcmClient`) | Web Push (`WebPushClient`) |
|---|---|---|---|
| Auth | `authorization: bearer <ES256 JWT {iss: team, iat}>`, `kid` header; reused 50 min | `authorization: Bearer <OAuth2 access token>` from `GoogleAccessToken`: an RS256 assertion `{iss: client_email, scope: firebase.messaging, aud: token_uri, iat, exp: +1h}` traded at the token URI; reused until 5 min before expiry | `Authorization: vapid t=<JWT {aud: origin, exp: +12h, sub}>,k=<public point>`; reused 11 h |
| Host | `api.push.apple.com` / `api.sandbox.push.apple.com` by device `environment` | `fcm.googleapis.com/v1/projects/{project_id}/messages:send` | the subscription's endpoint |
| DELIVERED | 200 | 200 | 200 / 201 / 202 |
| DROP_DEVICE | 410; 400 `BadDeviceToken` / `DeviceTokenNotForTopic` | 404 / `UNREGISTERED`; 400 `INVALID_ARGUMENT` naming the token | 404 / 410 |
| AUTH | 403 → re-mint + one retry, then AUTH | 401 / 403 → re-mint + one retry, then AUTH; no access token at all | 401 / 403 → re-mint + one retry, then AUTH |
| RETRY | 429 / 5xx / IOException → one retry after 1 s, then RETRY | 429 / 5xx / IOException → one retry after 1 s, then RETRY | 429 / 5xx / IOException |
| FAILED | any other 4xx | any other 4xx (payload too large, other `INVALID_ARGUMENT`) | 400 / 413 / any other 4xx; unencryptable subscription |

`Es256Jwt` needs no library: `Signature.getInstance("SHA256withECDSAinP1363Format")` yields the JOSE
`r‖s` directly. `EcKeys` handles PEM (PKCS#8), raw scalar and uncompressed point (SunEC is in `java.base`
since JDK 22 -- no jlink module). `RsaKeys` reads the service account's PKCS#8 `private_key` and
`GoogleAccessToken` signs with `SHA256withRSA`; no Firebase Admin SDK, for the same reason there is no APNs SDK.

### Web push crypto notes (RFC 8291 / 8188, `WebPushCrypto`)

ephemeral P-256 pair → ECDH with the subscription's `p256dh` → `IKM = HKDF(auth, ecdh, "WebPush: info" ‖
0x00 ‖ ua_public ‖ as_public, 32)` → `CEK = HKDF(salt, IKM, "Content-Encoding: aes128gcm" ‖ 0x00, 16)`,
`NONCE = HKDF(salt, IKM, "Content-Encoding: nonce" ‖ 0x00, 12)` → AES-128-GCM over `plaintext ‖ 0x02` (one
record, no extra padding) → body `salt(16) ‖ rs=4096(4) ‖ idlen=65(1) ‖ as_public(65) ‖ ciphertext‖tag`.
HKDF is hand-rolled over `HmacSHA256` (one block suffices). `WebPushClientTest` reproduces the RFC 8291
Appendix A vector byte for byte with the appendix's keys and salt injected, and decrypts a random-key
message with an independent receiver written from the RFCs.

## Secrets and runtime

`PushSecrets` (the `ProcessorSecrets` shape): sysprop `trip.push.secret` / env `TRIP_PUSH_SECRET` names the
Secrets Manager secret `trip/push` = `{"apns":{"keyId","teamId","key":"<PEM>"},"vapid":{"publicKey",
"privateKey","subject"},"fcm":{<the Firebase service-account JSON, verbatim>}}` (VAPID `publicKey` =
base64url of the 65-byte point, `privateKey` = base64url of the 32-byte scalar; `fcm` needs `project_id`,
`client_email`, `private_key` and, optionally, `token_uri`). Read-only from the app, cached 60 s (a rotation
needs no restart; a stale cache is served while one background read replaces it, and only a secret never read
successfully is read inline), a broken part is logged and absent without taking the others down. Written by
`medjugorje/scripts/push-secret.sh` (`--fcm-service-account-file` for the Android half).

- **Local mode** mints a throwaway VAPID pair once per JVM (`isEphemeral()`), so `GET /api/push/webpush/key`
  answers and a browser can `subscribe()` locally; `PushRuntime` then hands out the recording
  `LoggingPushGateway` for EVERY kind, so no local send can reach a real push service.
- **Dev opt-in for real keys**: sysprop-only `-Dtrip.push.secretFile=<path to the same JSON>` (like
  `trip.cache.local.useConfigured`) -- real APNs sandbox / Safari pushes from a laptop.
- **Production without a secret**: a `LoggingPushGateway` answering `FAILED`, one WARN per JVM.
- `PushRuntime.setGateway(kind, gateway)` is the test seam; `PushRuntime.recorder()` is the local-mode
  recorder (`sent()` holds the last 200 sends; bodies are never logged, only kind and label).

Settings (`KnownSettings`, section "Push notifications"): `push.enabled` (false), `push.apns.topic`
(`org.paulsens.unitetrip`), `push.silent.intervalMinutes` (15, 0–240, 0 = off), `push.web.enabled` (true).

## Local recipe

```sh
# container up (medjugorje/scripts/local-backend.sh), API tokens enabled
# 1. a web device (any https endpoint; nothing is ever sent to it locally)
curl -s -X PUT localhost:8080/api/push/webpush -H 'X-Trip-Api: 1' -H 'Content-Type: application/json' \
     -b cookies -d '{"endpoint":"https://example.invalid/s/1","keys":{"p256dh":"BCVxsr7N_eNgVRqvHtD0zTZsEc6-VV-JvLexhqUzORcxaOzi6-AYWXvTBHm4bjyPjs7Vd8pZGH6SRpkNtoIAiw4","auth":"BTBZMqHH6r4Tts7J_aSIgg"},"label":"curl"}'
# 2. flip push.enabled on the admin Settings page, mention user2 from admin in a trip chat
# 3. the container log shows: push[DELIVERED] chat.mention -> web 'curl' (…); a re-send is deduped
# 4. POST /api/push/test answers {sent, outcomes}; GET/PUT /api/chat/channels/trip:<id>/prefs round-trips pushMode
```

Unit tests: `Push*Test`, `EcKeysTest`, `Es256JwtTest`, `ApnsClientTest`, `WebPushClientTest`,
`GatewayRuntimeTest`, `ApprovalRecipientIdsTest`, plus the push cases in `ChatMentionDispatchTest`,
`ChatNotifierTest`, `ChatNotifyPrefTest`, `ChatMembershipAndPrefsTest`, `ChatResourceTest`,
`TokenServiceTest`, `RegistrationStatusChangeTest`, `PaymentCommandsTest`, `SupportChatCommandsTest`.

## My email (`account/email.xhtml`, 2026-12-16)

The owner's "Checkup" pick: one page of plain questions for the signed-in person (never the acting-for subject),
problems first, one open at a time. It stores nothing of its own (`action/MyEmailCommands`):

- **Where does my email go?** The address, flagged only when it is not usable. Nothing records delivery yet (phase 5's
  delivery problems), so the page never claims mail "works". The address is also the sign-in, so a person never
  changes it: "Ask an administrator to change it" files `SupportChatCommands.fileEmailChangeRequest` (marker
  `[support:email-change]`, the one-open-request guard stops repeats). The owner's decision: someone at another
  person's open browser must not be able to take the account over with one edit.
- **What language is my email in?** Read from `Person.language`; it links to the profile, its one editor.
- **When does the trip chat email me?** Each trip chat's mention email and daily summary only, flipped through
  `ChatCommands.setEmailPrefs`, through the chat dialog's own controls (a switch per choice, 2026-12-20). Each
  switch posts the value it now shows, with its trip id baked in at render, so a page drawn before a change in the
  chat dialog never flips the choice back, and a list that moved only rewrites that chat's current value.
- **When do my phone and browser alert me?** The ONE place on the page for each chat's `pushMode` (the owner: the email
  question must not repeat it), through `ChatCommands.setPushMode`: the chat dialog's three-way choice, posting the
  value it shows. The master switch, quiet hours and devices stay on
  the profile and are linked from here.
- **Who gets my family's email?** For a family manager only: each member with no usable address and the managers
  `PersonCommands.mailableManagers` mails for them, flagged when that list is empty. Addresses are changed on the
  family page.

