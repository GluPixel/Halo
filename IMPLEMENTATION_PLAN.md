# Halo implementation plan

## Research round 2 decisions (Part 1: UI and BLE)

### Typing indicators: opt-in, masked by default, per-chat off switch

- Evidence (CHI 2023, dl.acm.org/doi/full/10.1145/3544548.3581248): live typing cut NASA-TLX 43.45%,
  frustration 77.18%, stress 60.53%, and raised perceived success 44.43%; 20% felt exposed or
  self-censored. Benefit is real but consent is the design constraint.
- Build: off by default; enabling is per conversation. Masked mode sends only "typing…" and is the
  default after enabling; live text is a second, separate opt-in. Clear immediately on send, on empty
  input, and after 3.5 s idle. Signals are one hop and are never stored or replayed to a reconnecting
  peer (same model as MeshTalk, github.com/chartmann1590/bluetooth-chat).
- Chat list: unread badge wording ("3 important, 47 total"), smart mute with snooze, jump-to-recent
  (getstream.io/blog/chat-ux). Only the mute part is wired today; snooze and jump-to-recent are next.

### Store-and-forward UI: sent vs arrived, never read

- Evidence (ACM CSCW 2026, dl.acm.org/doi/full/10.1145/3816955, N=42): a single tick reads as sent and
  a double tick as arrival confirmed, but users misread double ticks as read receipts. Over DTN there
  is no read state to report, so the UI must not imply one. Showing last contact, direct peers and
  hop count improves topology understanding, but does not increase tolerance for delay.
- Build: `◌` sending, `✓` handed to the mesh, `✓✓` peer confirmed arrival (only from a real ACK). No
  read receipt anywhere, and the delivery screen cannot advance past arrived. Received bubbles show
  `direct` or `N relays`; the chat header keeps last-seen and link count. (This corrects the earlier
  brief that asked for read ticks.)

### BLE throughput: target 2M PHY + DLE + MTU 502

- Hard numbers: Qualcomm QCC711 (docs.qualcomm.com/doc/80-Y7085-7) 1M+MTU 517 ~285 kbps, 2M+MTU 517
  385.8, 1M+DLE+MTU 517 759.4, 2M+DLE+MTU 517 1378.4, encrypted 2M+DLE 1332.4. Nordic nRF5340 1373
  kbps. Phones ~600 kbps down, 250-680 up. iOS ~30 ms interval, ATT ~244, ~400-800 kbps. Android 14+
  can be forced to MTU 517, 11.25 ms, ~700-1400 kbps. MTU 502 is exactly two full LL packets
  (244+251); 512 or 517 wastes a third PDU. Request 502 (falling back to whatever is granted), request
  2M PHY with 1M fallback, and ask Android for the 11.25 ms high-priority interval.
- Bench: Google Bumble (`--att-mtu 23..517`, `--extended-data-length`, `--mode gatt/l2cap`) at 2, 5
  and 20 devices, payloads 100 B / 1 KB / 10 KB. Log negotiated MTU, PHY and frame size per link; DLE
  and interval are not exposed by the public Android API, so record what was requested.
- iOS stays the low bench: plan around ~400 kbps until measured, not the Android peak.

## Research round 4 decisions (retention, no-app, transport, DTN)

### Retention: build for trust, not dark patterns

- Evidence (HCI 2024, doi:10.1155/2024/8439194): WhatsApp's persuasive design maps to loyalty through
  reminders (push, badge, vibration, tones), social-role cues (last seen, read receipt, status,
  enter/exit, disappearing-message notices), suggestions, and a simple no-login UI, via attitudinal
  loyalty to continuance intention. Defaults carry the weight.
- Evidence (Montag et al. 2019, PMC6679162): gray/blue double ticks drive reply pressure, FoMO and a
  wellbeing cost; default-on read receipts amplify it.
- Evidence (McKenna et al., JYU 2024, urn:nbn:fi:jyu-202501151265): people choose by context, content
  and features; they stay for ease, reliability, working with others, rich content, an existing
  network, findability, visible send state, E2E, and free. Switching cost is not a retention asset.
  (JDMCT 2023: Telegram ahead of WhatsApp on usability, reliability, functionality, convenience.)
  (PACM HCI 2025, doi:10.1145/3757401: people switch channel by topic, urgency and mood; inertia keeps
  them in the last thread.)
- Build rules:
  - Return hooks are informational only. Opt-in unread badge with "N important / M total", quiet hours
    and snooze, coarse/opt-in last-seen. No guilt copy, no streak or "come back" nags.
  - Keep arrival ticks (DTN-corrected) but read receipts stay opt-in and off by default; never default
    a blue read tick on, and never imply read across store-and-forward.
  - Zero-friction no-account first run; clear sent/arrived state; search and history; fast-open last
    chat; share/bridge so one non-user does not block a conversation.

### No-app delivery: capability matrix, stated plainly

- Web Bluetooth runs in Android and desktop Chromium only: Chrome, Edge and Opera
  (WebBluetoothCG implementation status; caniuse ~78.8% global). Android Chrome works (Android 6+).
  Firefox does not. Safari/WebKit has no Web Bluetooth and no support planned (WebKit bug 101034; W3C
  CG 2024-09, Reilly Grant). iOS has only third-party browsers that all run WebKit.
- iOS is not zero-app: Bluefy (App Store, iOS 12+), C. Browser, or the iOSWebBLE Safari extension
  polyfill (user installs and enables it). So `halo.app/join` is zero-app on Android Chrome and desktop
  Chrome, but on iPhone needs Bluefy/C. Browser/iOSWebBLE or a non-BLE fallback. **Never claim iOS
  Safari works.**
- Join-link build: capability-detect. If `navigator.bluetooth` exists, run the BLE web/PWA flow
  (HTTPS plus user gesture; `requestDevice` filtered to `MESH_SERVICE_UUID`; GATT connect/read/write/
  notify; central-only, no background relay). Else on iOS show an Open-in-Bluefy/C. Browser call to
  action. Else fall back to SMS/relay.
- Extra no-app fallback: a captive Wi-Fi portal (ProxyBox pattern, proxybox.us/help/pairing) where the
  device advertises a setup AP and any phone joins to a local page, no app and no BLE; good for
  onboarding and iOS. Also a Wi-Fi local web UI when on the same LAN. BLE web stays primary on Android.

### Faster transport: bench-driven

- Bottleneck: a GATT read-chunk loop costs about 80 ms per round trip, gated by the connection
  interval, so roughly 6.3 KB/s at 509 B chunks and 1.6 KB/s at 128 B (StackOverflow 77343657).
  Fix: server-push notifications (many packets per connection event) or L2CAP CoC, not a
  request/response ack per chunk (Interrupt/Memfault BLE throughput primer).
- L2CAP CoC (LE Credit-Based Flow Control): a direct stream with no per-operation ATT overhead;
  Android 10+ / iOS 11+ `openL2capChannel`, PSM published through a GATT characteristic or advert
  (octet-stream.net). Better for bulk but less ubiquitous and some stacks are buggy, so keep the GATT
  fallback. Nordic Academy prefers CoC for large device-to-device transfers.
- MeshLive measured maxima (phone): GATT default about 1100 kbps but one large frame occupies the
  whole airtime; Classic RFCOMM about 1500 kbps but needs bonding/pairing; LE L2CAP CoC about
  1200 kbps experimental (PSM in a GATT characteristic), some stacks buggy. Never silently swap
  transports.
- Selected default: GATT notifications for reliability; L2CAP CoC experimental behind a capability
  check; Classic RFCOMM optional.
- Levers: short connection interval 7.5-30 ms lowers latency and raises throughput; Android
  `CONNECTION_PRIORITY_HIGH` (11.25-15 ms) but the phone decides and the iOS floor is about 30 ms.
  DLE plus 2M PHY dominate. MTU 502 fits two LL packets (244+251) while 512 wastes a third, so request
  502/517. Some stacks do one packet per connection event (about 29 kbps), so verify the MD bit and
  queue depth.
- Bench plan: 2/5/20 devices at 100 B/1 KB/10 KB; log PHY, MTU, DLE, interval and packets per
  connection event.

### Store-carry-forward: what "long time" means

- Definition: "long time" means days, through a persisted outbox plus human movement, not infinite.
  A carried message needs a human trip inside its window; latency is minutes to hours.
- Knit defaults (getknit.app, v2.11.0): direct, group and Nearby carry messages, reactions, receipts
  and profile. Direct is offered to every met phone; group to any phone lacking it (non-members carry
  sealed); Nearby stays plaintext. Window: 24 h direct/group after send, 6 h Nearby. Cap 1000
  messages per device and 200 per person/group/room; when full, drop oldest from the most-carried.
  Expiry clock runs from send time so all copies expire together, and delivered copies still expire
  (sealed receipts keep the carrier blind). A forwarded carried copy gets a fresh 8 hops, so it can
  cross more than 8 phones over time. Calls are never stored.
- Offline Protocol SDK defaults (offlineprotocol.com mesh docs): base TTL 8 hops; ACK timeout about
  10 s with 1000 in flight; retry backoff 1 s doubling to 5 min, up to 10 attempts; no-transport
  parked/probed 15 s to 10 min then re-driven on peer or link return; outbox persisted 7 days across
  restart; dedup 5000 ids kept 7 days; priorities Critical/High/Medium/Low.
- Briar/Bridgefy/STC lessons (eikendev "Breaking Bridgefy Again"; islandscholar ir_26487; Briar):
  hop TTL byte plus tracking, store and sync on encounter, outbox/ack-history/inbox tables, FIFO,
  keep both hop and time TTL to cap loops and storage, and tag TTL by days (24 h to a week).
- Build defaults: TTL 7-8 hops plus a time TTL (24 h direct/group, 6 h public/nearby); dedup at least
  1000 ids per 5 min short-term plus persisted ids for the outbox window; persisted outbox 24 h to
  7 days, configurable; sealed carrier so relays never see plaintext; ACK plus backoff; caps 1000
  total and 200 per peer/room. Do not regress the BitChat params already adopted (TTL 7, dense cap 5,
  dedupe 1000/5 min, jitter, GCS sync, delivered only on admission/relay accept).

## Research round 5 decisions (iOS limits, background, Wi-Fi Aware, gateway)

### iOS reality: stop overpromising

- CoreBluetooth background: iOS suspends BLE when the app is backgrounded; scan results are infrequent
  and de-duplicated even with background modes. Thali's iOS p2p report (thaliproject.org/iOSp2p) shows
  background apps cannot discover other background apps (both central, neither advertising the service
  ID), so background discovery fails; the static-address workaround is limited and costs privacy.
  Radar's iOS limitations note matches: iOS suspends BLE activity in the background with infrequent
  delivery.
- MultipeerConnectivity is foreground only: Apple's docs say background stops advertising and browsing
  and disconnects sessions, and resume needs re-establishing. It is deprecated in Xcode 27 / iOS 27 in
  favour of the Network framework (Apple TN3213; Offline Protocol, "What is Multipeer Connectivity").
  Apple DTS, as quoted by Offline Protocol, says it has not worked over Bluetooth for about 10 years;
  it is peer-to-peer Wi-Fi only, with an 8-peer session limit.
- Consequence: there is no reliable iPhone-to-iPhone background store-carry-forward mesh like Android.
  Build rule: the iOS app relays only while foreground or in an active session. For no-app or iPhone,
  use gateway paths (Android Chrome Web Bluetooth where supported, captive-portal Wi-Fi web chat, or
  installing Bluefy/C. Browser). Never claim iOS background mesh.

### Android background: doable with care

- A foreground service with a persistent notification keeps the mesh alive (BitChat's
  MeshForegroundService pattern). BLE scan/advertise and Wi-Fi Aware need runtime permissions:
  location/nearby, and Android 13+ NEARBY_WIFI_DEVICES for Wi-Fi Aware.
- Battery: duty-cycle scan and advertise, and treat GATT connections as the expensive part.

### Wi-Fi Aware (NAN): optional high-throughput Android transport

- Android 8+ Wi-Fi Aware (developer.android.com Wi-Fi Aware): publish/subscribe discovery, then a
  bi-directional data path (`WifiAwareNetworkSpecifier` plus `ServerSocket`/`Socket`). Higher
  throughput and longer range than BLE, works with no AP and no internet; good for bulk and sync.
- Prototypes: the grjte/bitchat-android fork and NodleCode's `WifiAwareMeshServiceStable.kt`
  (publish+subscribe, peer id exchange, ServerSocket with a PSK, socket stream, TTL 7,
  storeForwardManager cache and sendCachedMessages). The fork claims about 5x range and 100x bandwidth
  over BLE but warns it is NOT SECURE: hardcoded PSK "bitchat_secret", no crypto-agreed passphrase, and
  gaps in connection handling. The SJSU trick pairs Wi-Fi Aware with Signal PQXDH (limited iOS-Android
  interop). messy-app uses Wi-Fi Aware as a native Kotlin transparent byte pipe (cost 2 versus BLE 4)
  but field testing is pending. Aalto thesis Yang 2021 built a Wi-Fi Aware transport plugin for Briar.
- Build rule: add Wi-Fi Aware as an optional Android transport behind a capability and permission
  check, used for bulk sync and direct data-path messaging; never hardcode a PSK, derive a per-peer key
  from the identity handshake; fall back to BLE; mark field-test-pending until multi-OEM tested; no
  iOS interop.

### No-app gateway that also works on iOS: captive-portal web chat

- Pattern: a node hosts a Wi-Fi AP plus captive portal plus a local web chat, with no internet and no
  install, on any browser. Proofs: PhantomChat (ESP32 AP, DNS captive portal, WebSocket, volatile RAM,
  Apache-2.0), LOCALINK (ESP8266 AP, captive portal, WebSocket), MeshBridge (RPi AP, dnsmasq captive
  portal, Socket.IO bridged to Meshtastic), lchampz/offline-hotspot (RPi Nerves plus Phoenix captive
  portal) and LANimals (LAN chat and file share). OS captive-portal detection opens the browser from a
  redirect (Apple and Android probes).
- Build rule: "Gateway mode" on the app or node (phone hotspot or RPi) serves a local PWA chat over
  Wi-Fi, redirects through a captive portal, and bridges messages into the mesh store-and-forward. The
  user joins the SSID, the browser opens, and they chat through an ephemeral web session mapped to a
  mesh identity. Limits to state plainly: joining the AP drops the user's internet, AP range only, and
  captive-browser quirks. This is the universal no-app path for iPhones.

### Routing and delivery: Spray-and-Wait, PRoPHET and receipt states

- Binary Spray-and-Wait (Spyropoulos, SIGCOMM 2005; Wan et al. 2015): the source starts with L copies;
  a node holding n>1 hands `ceil(n/2)` to a peer with none and keeps `floor(n/2)`; at n=1 it waits for
  a direct encounter or a destination-only final hop. It caps overhead against delivery, and L scales
  with density (4 in dense crowds, 6-8 when sparse). Binary beats source-only Spray-and-Wait once
  enough replicas exist; opptain's Android stack ships PRoPHET, Epidemic and Spray-and-Wait.
- PRoPHETv2 (Wan et al. 2015 table): `Pencounter 0.5`, `beta 0.9`, `gamma 0.999`, which raises delivery
  a little and overhead more than the old 0.75/0.25/0.98. Use it only where contact patterns repeat,
  and age predictabilities so stale ones decay.
- Policy: direct messages use Binary Spray-and-Wait (L=6-8, dense cap 4) with a destination-only final
  hop; public/room traffic uses fanout-limited epidemic with TTL; control and ACKs get the smallest TTL.
  Buffer eviction: expired (time TTL) first, then delivered-ACKed, then oldest or lowest-priority; never
  drop the sender's own outbox until delivered or expired. TTL is hop TTL (7, dense 5) AND time TTL
  (direct/group 24 h, nearby/public 6 h, configurable to 7 days). Dedup by message-id digest: LRU 5000
  kept 7 days, persisted for the outbox window, plus a short 1000/5 min cache.
- Receipts: distinct states `queued` -> `sent` (local radio admitted) -> `relayed` (carrier transport
  admitted, optional) -> `arrived` (recipient ACK). No read receipts over DTN. ACKs stay small, with a
  bounded TTL and dedup. Retries use exponential backoff (1 s doubling, cap 5 min, about 10 attempts)
  and re-drive on peer or link return.

### Security: what not to copy

- BitChat audit lessons (Cure53; "Breaking BitChat"): no static peer ids in cleartext, no cleartext
  nicknames or static keys in announces; rotate ephemeral 16-byte ids (15 min) but keep the pinned
  long-term identity verified by QR/safety number; forward secrecy for offline seals via prekeys, with
  Noise X only as a fallback when no prekey bundle exists. NodleCode's Wi-Fi Aware fork hardcodes a
  PSK and is an insecure prototype: never copy it.
- Sealed-carrier rule: relays and couriers carry ciphertext only, with minimal metadata (a
  daily-rotating HMAC-style recipient routing tag, paired with prekeys for forward secrecy).

## Decisions on the eight questions

1. **Stack: native Android (Kotlin + Java).** The existing code is a complete BLE mesh already; a
   React Native or Flutter rewrite would throw that away and still need a native BLE module. Keep
   native, programmatic UI, no XML layouts.
2. **Backend: none for v1.** No server is needed for nearby phone-to-phone messaging. When a
   ciphertext mailbox is added, it is one small VPS (coturn is unrelated; a tiny HTTP/WebSocket
   service storing opaque blobs, 30 days, 10 MB). **SMS:** Twilio Programmable Messaging when funded,
   after A2P 10DLC registration; budget roughly US$0.008 per segment plus carrier/registration fees.
   Never auto-send SMS.
3. **Markets: Android-first, NZ/ANZ testers now, US later.** iOS is a later native target; iOS
   background BLE advertising is unreliable, so iOS is foreground-first.
4. **E2EE on SMS: required.** The SMS body is only a short link. The key lives in the URL fragment,
   which the browser does not send to the server, so the relay sees ciphertext. The carrier still sees
   the link, metadata and timing. If the fragment is stripped, offer link plus a 6-digit code.
5. **Max media:** 10 MB per file over Wi-Fi Direct / Nearby Connections; inline images thumbnail-first,
   100-300 KB, sent over BLE only when small.
6. **No-app recipient at launch: no.** Launch with share sheet and honest "invite by link" copy.
   SMS/RCS web reader is phase 4. The app cannot make a phone without compatible code forward packets;
   that claim is never made.
7. **Interop: no at launch.** Optional BitChat bridge later, isolated behind an adapter.
8. **Min OS: Android 8.0 (API 26).** Matches the current `minSdk`.

## What this code drop implements

### Security hardening

- `KeyVault.kt`: identity PKCS#8 sealed with an Android Keystore AES-256-GCM key; one-time migration
  from plaintext hex (`MeshRuntime.loadOrCreate`).
- `AndroidManifest.xml`: `allowBackup=false`, `fullBackupContent` + `dataExtractionRules` exclude
  databases, prefs and files.
- `SafetyNumber.kt` + `PeerScreen`: 60-digit safety number from both public keys (sorted, so both
  phones match), with a verify/unverify action stored in `peers.verified`.
- Verified/muted state shown in the chat header.

### BLE fast path

- `BleMesh.kt`: MTU request set to 502 (two full LL packets), frame cap 499, 2M PHY preferred with 1M
  fallback, ~11.25 ms high connection priority, negotiated MTU/PHY logged in the connection log.
- Typing/presence use `Node.sendEphemeral`: TTL 1, one hop, never stored or forwarded.
- Scan duty cycle 3 s on / 15 s off instead of continuous low-latency scanning, for all-day battery.
- Existing fragment pipeline and single-link-per-pair rule kept.

### Typing and DTN UI

- `Messenger` `KIND_TYPING` payload inside the existing E2EE private envelope; no message row, no ACK.
- `MeshRuntime` holds typing in memory only, expires it after 3.5 s, and sends at most one signal per
  1.5 s while the input changes.
- `PeerScreen` toggles typing per chat and live text separately; `ChatScreen` shows "typing…" or the
  live preview above the composer.
- `Store.kt` schema v5 adds `msgs.hops` and peer `typing` / `typing_live`.

### Persistent outbox

- `Store.kt` schema v5: `outbox` table plus `msgs.status`, `msgs.hops`, and peer
  `pin/mute/archived/verified/typing/typing_live`.
- `MeshRuntime.sendPrivate`: if mesh is off or the peer is not known, the message is stored with
  status `sending` and queued instead of failing.
- `MeshRuntime.flushOutbox`: retries every 5 s, backoff 2 s -> 5 min, per-peer cap 100, deletes on
  successful send, records the real message id so delivery receipts still land.
- Bubble ticks: `◌` sending, `✓` sent, `✓✓` arrived (only with a recipient ACK). No read receipts.

### Retention shell

- Home filters: All, Unread, Saved, Nearby, Archived (horizontal scroll).
- Long-press a conversation: pin, mute, archive, save/unsave.
- Pinned chats sort first; muted chats suppress notifications; archived chats leave the main list.
- Queued count shown per conversation and in the header status line.

### Startup crash fix (app closed about 5 s after opening)

- Cause: the 3 s announce is a broadcast, so `MeshRuntime`'s `Messenger.Sender` got a null recipient
  and forced it non-null, which threw on the main thread and closed the app. Clearing the cache
  changed nothing because the fault was in code, not data.
- `Packet.java`: the constructor turns a null or wrong-sized recipient into the all-zero
  `BROADCAST` id, so a broadcast can never crash the sender or be mistaken for a private message.
- `MeshRuntime.kt`: `send` and `sendEphemeral` pass the recipient through unchanged (null stays
  null). This also fixes the public room and public reactions, which used the same path.
- `MeshRuntime.kt`: the 3 s announce, 8 s avatar announce and 5 s outbox retry run on the main
  thread; each is wrapped in try/catch, writes to the connection log, and always re-posts itself.
- `BleMesh.kt`: every GATT, scan and advertise callback and every scheduled task runs through
  `guarded(...)`, so a radio or permission failure shows in the status line instead of closing the app.
- `MeshService.kt`: `onStartCommand` cannot throw, and `startForeground` falls back from the typed
  call to the plain one.
- `CrashLog.kt`: an uncaught exception is written to preferences and shown once on the next start,
  and the full trace stays in Profile > Connection log for that run.
- `MainActivity.kt`: a failure while building the first screen shows an error screen with the cause
  instead of closing the app.
## Next slices, in order

1. **Mailbox relay (store-forward over the internet).** New `Mailbox.kt` (HTTPS/WebSocket client),
   rotating 16-byte recipient tag (HMAC of day bucket + long-term secret), ciphertext only, delete on
   ACK, 30-day TTL, 10 MB cap. Server: small stateless-ish blob store. Tests: offline delivery across
   cities, tag unlinkability.
2. **Noise ratchet.** Replace the hand-built `Crypto.seal` with libsodium Noise XX/X: X25519 +
   ChaCha20-Poly1305 + BLAKE2s, per-message keys, safety numbers from the Noise handshake. Keep the
   current wire envelope version bump (`Packet` version 2).
3. **Media.** Wi-Fi Direct / Nearby Connections for 32 KB+ bytes; thumbnail-first inline images;
   content-addressed blobs; resumable transfer.
4. **No-app fallback.** Capability-detect join page. Zero-app on Android Chrome and desktop Chrome
   via Web Bluetooth (HTTPS + user gesture, GATT central-only). On iOS show an Open-in-Bluefy/C.
   Browser call to action, then SMS/RCS link to a minimal web reader; captive Wi-Fi portal and LAN web
   UI as extra routes. Share-sheet invite; never auto-send. Never claim iOS Safari works.
5. **Groups.** <=20 members, TTL flood hop 5, 10-220 ms jitter, sender-key group ratchet.
6. **Cross-device / web client.** QR device pairing, sealed key transfer, browser client over the
   mailbox relay.
7. **Metrics.** Local-only counters for activation, 2-way chat rate, p50/p95 send latency, delivery
   at 1 m / 1 h / 24 h, hops, battery per hour. No analytics SDK.
8. **BLE bench.** Bumble rig at 2/5/20 devices and 100 B/1 KB/10 KB; record MTU, PHY, DLE and interval
   where obtainable; treat iOS as the ~400 kbps low bench until measured.

## Next code slice: retention controls and no-app join

- Settings (My profile): quiet hours (start/end, default off), snooze (15 min / 1 h / 8 h), and a
  coarse last-seen toggle (off, nearby/away only, or exact age). Read receipts stay absent; the
  delivery glyph already stops at arrived.
- Unread badge: opt-in, wording "N important / M total"; important means direct or mentioned. No
  streak, no guilt string, no re-nag.
- First-run: no account, one tap to the mesh; reopen lands on the last chat.
- Join page (`join/index.html`, static): detect `navigator.bluetooth`. If present, run the Web
  Bluetooth flow (HTTPS plus user gesture, `requestDevice` filtered to `MESH_SERVICE_UUID`, GATT
  read/write/notify, central-only). If absent and iOS, show Open-in-Bluefy / C. Browser. Else show the
  SMS/relay and Wi-Fi portal routes. Feature-detect only, never assume Safari works.
- Acceptance: build green; simulator checks unchanged; join page degrades to a clear call to action on
  a browser with no Web Bluetooth.

## Next code slice: transport modes and DTN defaults

- Transport: keep GATT notifications as the default path and stop acking each chunk; queue frames and
  drain several per connection event. Add an L2CAP CoC path behind a capability probe (Android 10+),
  publish the PSM through a GATT characteristic, and fall back to GATT when the probe fails or the
  first write errors. Never switch transports silently; log the chosen mode in the connection log.
- Connection tuning: request MTU 502/517, 2M PHY with 1M fallback, `CONNECTION_PRIORITY_HIGH` while
  transferring, and read back the effective interval, MTU, PHY and DLE to log.
- Bench harness: extend `tools/MeshSim` (or a `tools/BleBench` rig) to run 2/5/20 devices at
  100 B/1 KB/10 KB, recording MTU, PHY, DLE, interval and packets per connection event; store the
  numbers in the plan so regressions show.
- DTN defaults: TTL 7 hops plus time TTL 24 h direct/group and 6 h public/nearby; expired copies drop
  on the next scan or flush. Dedup keeps at least 1000 ids for 5 min and persisted ids for the outbox
  window. Persisted outbox default 7 days, configurable to 24 h. Caps 1000 total and 200 per
  peer/room, evicting oldest from the most-carried when full. Carried copies stay sealed; a forward
  gets a fresh hop budget of 8. ACK plus the existing backoff; parked sends re-drive on peer or link
  return. Calls are never stored.
- Routing: implement Binary Spray-and-Wait for direct messages (L=6-8, dense cap 4, destination-only
  final hop) and fanout-limited epidemic with TTL for public/room. Replace the single "sent" flag with
  the four receipt states (`queued`, `sent`, `relayed`, `arrived`) so the UI glyph and logs agree.
  Keep PRoPHET behind a flag (Pencounter 0.5, beta 0.9, gamma 0.999) until contact-pattern data exists.
- Transport matrix as an enum: `BLE_GATT` (default), `BLE_L2CAP_COC` (experimental),
  `WIFI_AWARE` (optional Android), `WIFI_DIRECT` (optional), `LAN_TCP`, `GATEWAY_WEB`. Each is
  capability-detected and logged, and the app never swaps transports silently.
- Bench: 2/5/20 devices, GATT notify vs L2CAP CoC vs Wi-Fi Aware socket, at 100 B/1 KB/10 KB; log PHY,
  MTU, DLE, connection interval, packets per event and PSM; measure cold-start discovery and a 30 min
  run in background plus foreground service.
- Copy: replace any "forever"/unbounded promise in UI and README with the honest line: carried
  messages can take days and need someone to carry them; they expire at their time TTL.
- Acceptance: build green; simulator passes existing 49 checks plus new TTL-expiry, dedup-window,
  cap-eviction, fresh-hop, Spray-and-Wait copy-split and receipt-state assertions; bench report
  recorded.

## Next code slice: gateway mode and Wi-Fi Aware

- Gateway mode: add a "Share by Wi-Fi" action. Start a local-only hotspot (Android
  `LocalOnlyHotspot`), run an HTTP server serving a small PWA chat from assets, and redirect unknown
  hosts to it so OS captive-portal detection opens the browser. Back the web chat with a versioned
  JSON/WebSocket bridge into `MeshRuntime`, giving each web session an ephemeral identity that maps to
  a mesh peer. Show the SSID, an optional short passphrase and a QR in app. State in the UI that the
  joiner loses internet while connected.
- Wi-Fi Aware: probe support (`WifiAwareManager.isAvailable`), request NEARBY_WIFI_DEVICES on
  Android 13+, publish/subscribe a service, and open a `ServerSocket` data path. Derive the session key
  from the existing identity handshake and never ship a fixed PSK. Use it for bulk sync first, keep BLE
  as the default and fall back on any error. Log transport mode per transfer.
- iOS: no background mesh claim anywhere. The iOS target (later) runs foreground-only, and the join
  page offers Bluefy/C. Browser plus the gateway route.
- Acceptance: gateway chat works from an iPhone browser on the local AP with no install and no
  internet; messages reach the mesh and come back; BLE-only devices are unaffected; Wi-Fi Aware probe
  and fallback behave on a device without support; simulator checks still pass.

## Known risks

- iOS background BLE advertising is unreliable; expect foreground-only on iPhone.
- SMS cost, A2P approval and STOP handling.
- E2EE versus reach: no-app recipients break E2EE at the carrier unless the link carries the key.
- Crowd congestion and battery drain with many nearby nodes.
- Store review for BLE background and SMS permissions.

## v6 UI slice (this drop)

- `MainActivity.kt` now carries all five screens in code to the UI Designer's spec v2: Home (status
  strip, search field, filter chips, conversation rows with avatar, preview, time, unread badge,
  nearby dot), Chat (day separators, mine/theirs bubbles, reply quote, reaction pills, delivery
  glyphs, typing line, send button), Nearby (signal bars, distance words, waiting pill, empty
  states), Peer profile (60-digit safety number, verify, saved contact, typing switches) and My
  profile (avatar and photo picker, name editor, own key with copy, mesh on/off, older-build switch,
  connection log, build number).
- Shared controls: 56dp setting rows, accent switches that refresh without re-saving, 44dp buttons,
  8dp radius, 48dp status strip, 80dp empty-state icons.
- `Ui.kt` gains the 12dp delivery glyph (`TickView`: clock, check, double check, failure mark), the
  signal-bars view, the empty-state icon view and rounded avatar view.
- Build fix in this slice: `TickView` stroke width used a deprecated dp helper with a fractional
  value; it now uses display density directly.
- Verified: `gradle --offline assembleDebug` BUILD SUCCESSFUL; mesh core simulator `tools/MeshSim`
  passes all 49 checks (direct, relayed, six-phone chain, pairing, rotating IDs, typing, public
  room, old-build compatibility, buffer caps, forgery rejection, store-and-forward, receipts).

## v7 UI slice: designer screens built into the app

Implemented off the UI Designer's seven 1080x2400 screens (plus light Home), still plain Android
views, no new dependencies.

- Home rebuilt to the mock: 64dp bar with the "Halo" wordmark, a rounded status pill reading
  "Mesh active · N peers" (green dot when peers are in range, amber while scanning, grey when the
  mesh is off), a search glyph, and the "DT" profile avatar that opens My profile.
- Search now sits in one rounded field with a magnifier glyph and the "Search chats, keys, peers"
  hint; filter chips are All / Unread / Saved / Nearby / Archived.
- New 44dp outbox strip above the list: clock glyph, "N messages waiting for a carrier" and an
  "Outbox" link that opens Nearby. It only shows when `MeshRuntime.queuedCount()` is above zero.
- Conversation list is now sectioned: PINNED and "ALL CHATS · N", with 72dp rows, avatar, name,
  verified mark, nearby dot, time, unread badge and a trailing chevron. Pinned chats are pulled
  into their own section and excluded from the All count, matching the mock.
- FAB is a 60dp accent circle with a pencil glyph instead of a plus.
- Chat header gains an info glyph that opens the peer sheet, alongside the existing tap-to-open.
- Incoming messages now render as plain text on the page with a separate rounded meta pill
  (time + hop count) under the bubble, matching screen 02; outgoing bubbles keep the in-bubble time
  and the waiting/sent/arrived/failed glyphs. Reply quote, reaction pill, Retry and the typing line
  are unchanged.
- Nearby gains a flat concentric-ring radar header (peer dot per phone in range) and 64dp rows with
  avatar, verified shield, signal bars, distance word, last-seen and the amber waiting pill.
- New onboarding screen (screen 06): brand mark, "STEP 1 OF 2", the Bluetooth / Nearby devices /
  Notifications rows, a "Start mesh" button that requests the runtime permissions, and the privacy
  footer. Shown instead of the bare OS prompt when permissions are missing; a granted result lands
  on Home and starts the mesh.
- Verified: `gradle --offline assembleDebug` BUILD SUCCESSFUL on this slice; APK 1,072,992 bytes.
- Still to map from the mocks: Settings as its own screen (screen 05) is currently the My profile
  screen, and the QR block on peer detail lives on the standalone verify flow (both noted by the
  designer as acceptable deviations).


## v9 slice: transport matrix, Wi-Fi Aware probe, and Share by Wi-Fi gateway

- `Transports.kt`: added `TransportMode` (`BLE_GATT`, `BLE_L2CAP_COC`, `WIFI_AWARE`, `WIFI_DIRECT`,
  `LAN_TCP`, `GATEWAY_WEB`) and `TransportMatrix.probe(...)` to detect 2M PHY and Wi-Fi Aware
  availability, attach a `WifiAwareSession` when permitted, log capabilities in `Connection log`,
  and keep `BLE_GATT` as the explicit default with clean fallback.
- `WifiGateway.kt`: added "Share by Wi-Fi" using `LocalOnlyHotspot` + an embedded `ServerSocket`
  HTTP server with captive-portal redirects (`/generate_204`, `/hotspot-detect.html`,
  `/connecttest.txt`, `/ncsi.txt`) serving a self-contained web chat (`/`, `/api/messages`,
  `/api/send`) bridged into `MeshRuntime.sendGatewayMessage(...)` for Nearby/Public mesh.
- `MainActivity.kt` & `AndroidManifest.xml`: added `ACCESS_WIFI_STATE`, `CHANGE_WIFI_STATE`,
  `ACCESS_NETWORK_STATE`, and `NEARBY_WIFI_DEVICES`, plus the "Share by Wi-Fi" row in My profile
  showing SSID, passphrase, local URL, connected guest count, and the internet-loss notice.
