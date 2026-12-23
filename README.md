# BlueBridge — Bluetooth-only Android chat (prototype source)

A WebView-based Android application: HTML/CSS/JavaScript UI + Kotlin Bluetooth Classic RFCOMM transport.

## What this prototype includes
- Nearby Bluetooth discovery and manual peer connection.
- RFCOMM listener so each phone can accept incoming connections.
- Text and small file/photo packets (prototype cap: ~7 MB).
- Basic group broadcast to all connected peers.
- Store-and-forward relay with a hop limit (TTL=6) and message-ID deduplication.
- Local WebView chat UI; no internet permission or network stack is declared.

## Important limitations — read before use
This is a **development prototype, not a production-secure messenger**. It has not been compiled or tested on physical devices in this environment. It does not yet provide cryptographic end-to-end encryption, persistent SQLite history, robust read receipts, robust delivery receipts, reliable background operation, resumable/chunked file transfer, or automatic peer discovery/connection for arbitrary unpaired devices. The UI currently marks outgoing messages as sent; it does not claim they were delivered. The native layer emits a basic acknowledgement but the UI's per-message receipt rendering is not implemented.

The current mesh implementation forwards packets over already-established RFCOMM connections only. It does not form a self-healing mesh by itself. Each phone must remain open and connected, and the relay topology is limited by Android's Bluetooth Classic connection limits and device/vendor behaviour. A relay is not a guaranteed path to every device.

The current file payload is base64 inside a JSON line, so throughput and memory use are not efficient. Keep files small. The file payload limit is enforced approximately.

## Build
1. Install Android Studio (current stable) and Android SDK Platform 35.
2. Open this `BlueBridge` folder in Android Studio.
3. Let Gradle sync. Use JDK 17.
4. Build > Build Bundle(s) / APK(s) > Build APK(s).
5. Install `app/build/outputs/apk/debug/app-debug.apk` on at least two Android phones.

No INTERNET permission is declared. Bluetooth permissions are requested at runtime on Android 12+.

## Pair and test
1. Enable Bluetooth on both phones.
2. Open BlueBridge on both phones and allow Nearby devices permission.
3. Keep both app screens open. Tap Scan on both devices.
4. Connect to a discovered peer. Android may ask to pair/confirm the connection.
5. Send a text or small photo/file.
6. For a relay test, connect A-B and B-C, then send from A. Relay behaviour depends on each device's live socket topology.

## Architecture
- `MainActivity.kt`: Bluetooth permission handling, RFCOMM server/client, packet relay and JS bridge.
- `assets/index.html`: UI structure.
- `assets/style.css`: responsive chat styling.
- `assets/app.js`: UI state and bridge calls.

## Security and next engineering steps before real-world use
- Add authenticated device identities and audited end-to-end encryption (e.g. Noise Protocol Framework / vetted library; do not invent crypto).
- Replace `addJavascriptInterface` with origin-restricted WebMessageListener where available, or strictly keep the packaged local asset as the only WebView content. Do not load remote content into this WebView.
- Add message signing, replay protection, sender/room membership validation, and encrypted local storage.
- Implement a proper binary framing protocol with chunked/resumable transfer and size quotas.
- Implement durable message queue, ACK propagation, retry/backoff, TTL expiry, and delivery/read receipts.
- Add foreground service + notification for user-visible background connectivity, with explicit battery/performance controls.
- Add multi-device interop tests across Android versions and OEMs.
