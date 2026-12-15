# SoundBeam architecture map

## Runtime components

```mermaid
flowchart LR
  Desktop[Electron desktop shell] -->|spawns| Relay[Express + Socket.IO relay]
  Relay --> HostUI[public/host.html]
  Relay --> ListenerUI[public/listen.html]
  HostUI -->|session token + LAN URL| Orb[public/orb.js + optical-codec.js]
  Orb -->|temporal chrominance frames| Camera[Android Camera2 scanner]
  Camera -->|decoded URL + 24-bit token| ListenerUI
  ListenerUI -->|join + listener state| Relay
  Relay -->|device/audio events| HostUI
  Capture[WASAPI / parec loopback] -->|48 kHz stereo PCM| Relay
  Relay -->|Socket.IO audio chunks| ListenerUI
  ListenerUI --> DSP[Web Audio EQ / compressor / stereo width]
  Android[Native Android shell] -->|WebView loads /join from host| ListenerUI
  Android -->|foreground playback service| KeepAlive[Audio focus + wake/Wi-Fi locks]
```

## State ownership

The relay is authoritative for active listener sockets, device IDs, audio readiness, host mute state, active capture, and pairing-session validity. Pairing sessions are created by a host-role socket, carry a random session ID and 24-bit optical token, expire after two minutes, and can complete once. A successful join receives a separate 256-bit reconnect credential; only its SHA-256 digest is held in the relay, and the browser stores the credential per host origin. It expires after 24 hours without activity and is revoked when the host removes that connected device. This lets Socket.IO reconnect without replaying the one-time optical token. The optical codec remains `SB-OPTIC v1` so the Android decoder’s IPv4, port, token, pilot and CRC format stays compatible. The session ID selects a stable visual treatment; the token/session map, not color, determines identity.

The host page owns the selected local LAN address internally, pairing presentation, device rows, host controls and host-side visual transitions. It prefers a Wi-Fi-like interface name, then a private IPv4 address. The phone page owns local volume and DSP settings; it sends readiness, mute, volume and preset state to the relay. Android owns camera lifecycle, stored host origin, install permission flow, APK download/install session, notifications, audio focus and wake/Wi-Fi locks. WebView player visuals and playback state come from the listener page and relay events.

## Pairing sequence

The desktop Add Device action emits `pairing.create` with its internally selected host URL. The relay creates a random UUID session and a collision-checked random 3-byte token, marks it displayed, and returns it to that host socket only. The host encodes the URL and token with the existing optical codec and displays a session-seeded orb. Reopening the modal retains the same session and visual identity; creating another session cancels the previous displayed session for that host. On decode, the listener submits the token in its `join` payload. The relay rejects expired, cancelled, reused, unknown or owner-disconnected sessions, marks a valid token completed once, and emits `pairing.authenticating` followed by `pairing.completed` to the owning desktop. Only the matching `pairing.completed` starts particle dissolution. The socket join then appears in the device list. The session UUID is not transmitted optically; the relay maps the decoded one-time token to the session.

Direct-LAN join remains supported for recovery and is labeled Direct LAN; it is not shown as optically verified. Device ping, host mute, removal, tuning-change and audio events continue to use the existing Socket.IO listener isolation and room membership.

## Audio sequence

The desktop captures Windows loopback through the WASAPI helper or Linux output-monitor audio through `parec`, producing signed 16-bit, 48 kHz stereo PCM. Socket.IO distributes chunks to listener sockets and volatile stereo level updates to the UI. Per-listener backpressure skips audio chunks when that listener’s transport queue backs up. The browser/WebView decodes PCM into a Web Audio graph with gain, high-pass, bass shelf, mud/clarity peaks, treble shelf, compressor, optional stereo-width matrix and output gain. Android’s foreground service holds playback-related resources while linked or streaming.

## Update and APK distribution

The relay serves HTML and JavaScript directly from `public/`. `/api/web-version` hashes the active UI/codec assets; host and listener clients poll it and offer a reload when the served version changes. This gives already-open pages a compatible update prompt; the Android WebView receives these web changes from the host on reload without requiring a new native APK.

`/api/download-info` reports an APK only when an allowed build/package path exists, including version, size and SHA-256. The desktop dialog renders a QR that points only to `/download/android.apk`; that route serves the package with Android APK MIME type. The Android listener checks the downloaded APK version, downloads it only from the saved host origin, checks SHA-256, stages it with Android PackageInstaller and lets Android request user confirmation. Android enforces signing-key continuity during installation.

The current update flow is host-served rather than a remote signed asset repository: it has no staged web bundle, rollback slot, compatibility negotiation beyond the single active relay API, or desktop Electron auto-updater. APK metadata and checksum are served by the same host as the APK; the package manager still rejects an APK signed by a different key. Production distribution needs a protected release-signing key and an update origin that remains reachable independently of a host session.

## Main implementation files

- `server.js`: relay lifecycle, capture, Socket.IO events, pairing sessions, LAN discovery, APK metadata/QR and web version manifest.
- `public/host.html`: desktop host studio, temporary pairing modal, connected-device controls and APK download dialog.
- `public/listen.html`: browser/Android WebView player, browser orb scanner, tuning DSP and update checks.
- `public/orb.js`, `public/optical-codec.js`, `public/orb-scanner.js`: animated orb, unchanged optical payload codec and browser scanner.
- `android/app/src/main/java/com/audiorelay/mobile/MainActivity.java`: Android shell, hidden recovery sheet, WebView/native bridge, APK update install flow.
- `android/app/src/main/java/com/audiorelay/mobile/OrbScannerActivity.java`, `OpticalOrbCodec.java`: Camera2 temporal-color scanner and compatible decoder.
- `android/app/src/main/java/com/audiorelay/mobile/AudioKeepAliveService.java`: foreground playback and disconnect notification.
- `desktop/main.js`: Electron process starts the local relay, then opens the host studio.
