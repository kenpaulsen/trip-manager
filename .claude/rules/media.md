---
paths:
  - "trip/src/main/java/org/paulsens/trip/media/**"
  - "trip/src/main/java/org/paulsens/trip/web/ChatUploadServlet.java"
  - "trip/src/main/java/org/paulsens/trip/action/ChatPhoto*.java"
  - "trip/src/main/java/org/paulsens/trip/action/MediaCommands.java"
  - "trip/src/main/java/org/paulsens/trip/model/MediaItem.java"
  - "trip/src/test/java/org/paulsens/trip/media/**"
---

# Chat-photo pipeline (`media/`)

- **Memory**: every `PhotoProcessor` entry point runs inside `DecodeBudget` (one process-wide budget of 1024 MB;
  an operation reserves three working copies of the raster its header promises, waits up to 20 s, and is
  otherwise refused as "busy"), and one image may decode to at most `DecodeBudget.MAX_DECODED_BYTES` (320 MB:
  the pixel cap alone let a 16-bit RGBA PNG through at 800 MB). A new entry point that decodes MUST go through
  `budgeted(...)`; a nested call shares the outer reservation. The reservation is returned when the work ENDS, by
  the task itself, never when a caller told "busy" stops waiting (an interrupt cannot stop the codec, which still
  holds its rasters); only a task that never started is returned by its caller. `budgeted` is also what moves the
  work (and the header read, libheif's for HEIC) off the request's virtual thread onto `ImageWork`'s two platform
  threads (`threading.md`); never decode outside it.
- **Library uploads** (`MediaCommands.upload`, `/media-upload`): the stored Content-Type comes from the bytes
  (`UploadType`), never from the browser; anything not an image, PDF, video or audio is a download-only
  attachment (`docs/security-headers.md`, "nosniff").
- **Organization photos** (`action/OrgPhotos`, `web/OrgPhotoUploadServlet` at `/org-photo-upload`; slot
  `org-photos`, keys `[org/{orgId}/]org-photos/{n}-{random}.jpg`): a picture uploaded from a device for this site's
  pages
  through the "Choose a Photo" dialog. ONE gate, `AlbumLibrary.mayAdd`, asked for the listing, the pick and the
  upload; the owner is the SITE's organization, never one the request names (the servlet reads no parameter). They
  are library rows, not album photos: `AlbumPhotoSource` must never list that slot, which is what keeps them out of
  the chat's picker and the app API; `MediaResource` answers the slot's listing to nobody and an item by id only
  to its manager, and the library pick lists (`libraryItems`, `FileType.choicesFor`) leave the slot out. Whether a
  slot is this one is `OrgPhotos.isSlot`'s to say (through `MediaCommands.slotName`). The servlet asks who may
  BEFORE `getPart`. A pick returns the row's own address and copies nothing; an upload is
  re-encoded by `AlbumLibrary.storeImage`, the tail of the album copy. `docs/album-picker.md`, "Choose a Photo".

- `media/` -- the chat-photo pipeline (P4 media, landed 2026-08-07): `PhotoProcessor` (two renditions per
  upload -- untouched original + ≤800px display copy; HEIC transcodes to full-res JPEG; animated GIF passes
  through), `ImageFormat` (magic-byte sniffing), `ChatPhotoStaging` (upload→send authorization). Uploads go
  through `web/ChatUploadServlet` (`/chat-photos/*`, own multipart-config in the live web.xml -- the chat
  page's JSF form must NEVER go multipart, Tomcat's `maxPartCount` counts ordinary fields). Album rows land
  in the media table under slot `tripChat-{tripId}`; message removal deletes photos everywhere (album
  semantics: retention expiry does NOT). Rotation (`PhotoProcessor.rotate`, `QuarterTurn`, `RotationGuard`):
  chat photos and receipts turn IN PLACE and bump `rev` (clients append `?r=N`; never fire REMOVED for a
  rotated chat key), while profile, badge, lodging and branding images get a NEW key.
- **An existing media row is rebuilt only through a `MediaItem.with...` copier** (`withPlacement`, `withEdits`,
  `withHidden`, ...), never field by field through a constructor: the compatibility constructors default a newer
  field, and a title edit once reset `rev` that way, flipping every chat reference to the photo.
- A rotation's CDN invalidation is one wildcard path per photo: the CDN cache policy ignores query strings, so
  `?r=N` alone does not refresh an edge copy. `RotationGuard` is JVM-local (409 on a concurrent turn), which holds
  only while ONE server serves the photo.
- Staged chat-photo uploads are swept (objects DELETED) ~24 h after upload (`ChatPhotoStaging.TTL`) even when a
  message now references them, so a manual restore copies the objects to fresh keys first. A direct write to the
  media table needs its top-level `album` attribute (`MediaDAO.albumOf`) AND a cache clear (the `MEDIA` scope): the
  table is cached one album at a time and a loaded album is trusted until its 6 h soft TTL, so without both
  `PhotoChatCommands.mediaFor` answers "Photo not found." (`docs/caching.md`, "Media, one album at a time"). Only
  `MediaDAO.getAllMedia` scans (the admin media page, the key-claim checks); never add another whole-table read.
  Uploads log nothing on success.
- **Profile background removal runs in the BROWSER** (since 2026-11-29;
  `../medjugorje/webapp/resources/trip-js/bgRemove.js`, U^2-Net small under ONNX Runtime Web, both vendored in
  `trip-js/vendor/`). `ProfilePhotoCommands.startBgRemoval` only parks the slot's current picture and re-serves it
  SAME-ORIGIN (`/profile-photos/preview/{token}`: a CDN image would taint the canvas), and `applyBackground` stores the
  posted PNG data URL through `processProfile` like any upload (size-capped before decoding). Never bring model
  inference back onto the server: the onnxruntime jar was 93 MB and ~283 MiB of native memory per session on a single
  task with an OOM history (medjugorje#186).
