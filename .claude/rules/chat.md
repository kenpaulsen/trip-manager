---
paths:
  - "trip/src/main/java/org/paulsens/trip/chat/**"
  - "trip/src/main/java/org/paulsens/trip/model/chat/**"
  - "trip/src/main/java/org/paulsens/trip/moderation/**"
  - "trip/src/main/java/org/paulsens/trip/action/*Chat*.java"
  - "trip/src/main/java/org/paulsens/trip/api/*Chat*.java"
  - "trip/src/test/java/org/paulsens/trip/chat/**"
---

# Chat (`chat/`, `model/chat/`)

- `chat/` -- per-trip chat runtime: the daily digest (`ChatDigestRun`, a job of `docs/scheduler.md`,
  Valkey-coordinated so it is sent once however often it is run), notifier
  chain, rate limiter, long-poll nudge registry. Design doc: `chat-design.md` at the workspace root. Several
  chat decisions deliberately reverse the obvious approach -- read the design doc before changing behavior.
  Non-members participate via whole-family access or invite links (QR code + `chat_invites` table; guests
  are explicit guest-marked membership rows) -- read `docs/chat-invites.md` before touching chat
  authorization (`canParticipate`/`readDenial`/`rejoin`) or `ChatMembership` copy methods.
  Channels are no longer only per-trip: each chat photo gets a `photo:{s3Key}` channel for its comment
  thread and image reactions, which roll up (SUM) into the carrying message's chips -- read
  `docs/photo-comments.md` before touching photo threads, the summary fold, or `purgeChannel`.
  Notification recipients are route-neutral candidates (`ChatNotifications.eligible`, membership only);
  each route applies its own preference -- email `mentionEmail`, push `ChatNotifyPref.pushMode`.
  Bodies carry a small formatting markup (`**bold**`, `*italic*`, `__underline__`, `~~strike~~`, `- ` and
  `1. ` list lines), parsed by `model/chat/ChatMarkup` and rendered per surface (`chat/ChatBodyHtml` for
  mail, `ChatMarkup.plain` for push and reply snippets, `chatFormat.js` on the site, `ChatMarkup.swift` in
  the app) -- read `docs/chat-formatting.md` before touching any body renderer; the three parsers share one
  conformance table.
- **A `ChatAttachment` with `ref` true only REFERENCES a photo another message owns** ("Choose from Albums" in the
  chat; a send key `album:{mediaId}`, never staged). The key is the photo's identity, so anything that deletes,
  rotates, re-flags, album-records or thread-parents BY KEY must pass a reference by: `deleteEverywhere`,
  `deleteRenditions` and `recordAlbumRows` act on owned attachments only, `ensureChannelsForMessage` skips them,
  rotation and visibility refuse. A new by-key path needs the same guard. `docs/album-picker.md`, "A chat reference".
- `ChatPhotos.getChatPhotos()` is ONE static instance on purpose -- never give it ChatCommands'
  FacesContext/application-map lookup: the upload servlet has no FacesContext and the JSF send does, so a
  context-sensitive lookup splits the staging registry across two instances and every photo "is no longer
  available" at send.
- `ChatPage.reactionsVersion == 0` means NOT REPORTED (cold cache, long-poll timeout), never "no reactions"; an
  EMPTY page still carries the version (the only path a reaction reaches a client that already holds the message).
  Reaction emoji are an allowlist (`ChatEmoji`); `#` is refused (it would shift the SK fields).
- `ChatPage.avatars` is resolved in the API layer (`BaseResource.avatarUrls`: an absolute URL needs the request
  host) for the SAME key set as `displayNames`; someone with no picture is ABSENT (never null or ""), and a
  named-but-absent id is how a client clears a cached picture. `PhotoChatResource` sends the same map.
- `ChatSettings` reads the EXACT legacy `false/0/0` triple (allowMedia, maxAttachments, maxBytes) as "never
  chosen" and upgrades it to the defaults; `maxAttachmentsPerMessage = 0` beside modern fields is an admin's
  "text only". Removing one photo is a PER-ATTACHMENT tombstone (never a list removal, no `editedAt`, no mail):
  capture the attachment before the write clears its keys. "Share publicly" lives TWICE (`ChatAttachment.hidden`
  + `MediaItem.hidden`), flipped together only by `ChatPhotoEdits.setVisibility`.
- Drafts (`CacheKeys` `...draft:{channelId}:{personId}`, 24 h TTL, no near-cache so the indicator clears on the
  next render) store the `@{id}` mention form, never display labels (a restored label mentions nobody);
  `saveDraft` is lenient (clamps, drops unclaimable refs, empty = delete); `send()` deletes the draft after the
  durable save. A record's extra boolean accessor (`isEmpty()`) needs `@JsonIgnore`, or Jackson writes a phantom
  field and then rejects it on read.
- Off-request mail renders through `ELUtil.renderWithoutJsf` (`ELUtil.eval` returns null without a FacesContext,
  and once mailed the literal "null"); `MailTemplates` escapes every String, needs `Raw` to opt out, and REJECTS
  domain objects. `PrivilegeCommands.createPrivilege` REPLACES the member list.
- `ChatNotifications`' default notifier lives in a class-init holder and a test override is a SEPARATE field:
  a lazily built shared notifier was clobbered by a late background dispatch from a previous test (the class
  failed as a class, passed alone). Never go back to read-null-then-build-and-store.
- The read cursor is in Valkey for 90 days (`CHAT_CURSOR_TTL`, renewed by the read itself:
  `CacheClient.getValueAndRenew`, one GETEX) AND on the reader's `chat_members` row
  (the fallback: `ChatDAO.saveCursor`/`getCursor`, 2026-12-26; under a week's TTL a quiet chat read "1 unread"). The row
  write is a put CONDITIONAL on the stored text just read, never `saveMembership`, with the cached row written
  BEFORE the table and the partition invalidated when the put is refused: a read receipt racing an admin's REMOVE or
  mute would write JOINED back, to the table or to the cache the gates read. The cursor must be a canonical message
  id (it is the client's string, on a row that authorizes). Only `ChatJoin.byReading` decides whether a read may
  CREATE a row (roster member and full history only): a row puts a reader in `@all` and the digest, and its
  `joinedAt` is a history floor.
- `ChatCommands.isTripMember` answers for the person a request is made BY: it also says yes when whoever is signed
  in is a site admin. To judge anybody else (a person merge's keeper) ask `ChatStanding.own`, the person-only part
  both share: roster, `tripView`, family on the roster. A JOINED row gets the digest, `@all` and push with no
  standing check, so never write one for someone `ChatStanding.own` refuses (`PersonMerge.keepersRow`).
- `ChatNudgeRegistry.park` opens the channel AND adds the waiter inside ONE `channels.compute`; split them and a
  concurrent last leave orphans the new waiter for the full long-poll timeout.
