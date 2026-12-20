# RelayCam MVP foundation

Minimal Android 11+ camera sender with a local-network WebRTC connection to RelayCam Studio and a dedicated OBS Browser Source receiver. The phone app uses Android Camera2 via WebRTC's Camera2 capturer. Each Studio/OBS receiver gets an independent direct WebRTC peer connection from the phone; the small laptop process only serves the pages and forwards WebRTC signaling.

## Run Studio

Requirements: Node.js 20+ and npm. From the repository root:

```sh
npm install
npm start
```

Open `http://<laptop-LAN-IP>:8080` in a current browser, enter a phone ID (for example `tablet-a`), and click **Add phone feed**. Repeat with a distinct ID for each phone; Studio maintains an independent preview and connection state for each. Each phone app must use the matching laptop address and phone ID, then grant camera access and tap **Start feed**. Use **Make Target** to select which phone future camera commands will target; changing the target does not pause or alter any feed. The phone preview remains local to the phone, and **Stop feed** closes that phone's camera and peer connections.

The phone and laptop must be on a network that allows client-to-client traffic. WebRTC uses no TURN relay; STUN may assist discovery, but this MVP is intended for a shared local network. The signaling endpoint is unencrypted and has no pairing/authentication; use only on a trusted LAN. A firewall may need to allow the Studio port and WebRTC UDP traffic.

## OBS Browser Source

Each Studio feed displays its own URL, such as `http://<laptop-LAN-IP>:8080/obs?id=tablet-a`. Add one OBS **Browser Source** per phone and use that phone's URL so the source remains uniquely mapped. Enable **Shutdown source when not visible** only if you accept reconnecting whenever it is hidden. Each source has a separate direct WebRTC connection to its phone and shows an offline/waiting overlay when that phone is not sending.

## Build and test

Open the root folder in Android Studio (current stable; Android SDK 35 and JDK 17 required) and let Gradle sync, then run the `app` configuration on an Android 11+ physical device. Set `local.properties` only if Android Studio does not find your SDK. Command-line build when Gradle is installed: `gradle :app:assembleDebug`.

The automated tests run with `npm test` (Node.js 20+ and Google Chrome installed). They start the real signaling process; tests cover signaling/offline state, two concurrent synthetic phones mapped to separate Studio previews and OBS Browser Sources, target selection while both feeds keep playing, and single-phone browser WebRTC delivery. Synthetic frames validate browser transport and receiver mapping, not Android camera capture or physical-device performance.

## Acceptance status and limits

This remains an incomplete #12 MVP. Implemented code includes camera capability discovery and control commands, focus-peaking previews, direct phone-to-OBS tally, and bounded automatic feed retry with failure notifications. Studio displays available stream metadata, but complete diagnostics and quality acceptance are not established. Pairing and audio are not implemented. Physical Android video and OBS Browser Source operation have been exercised on two Samsung SM-T295 tablets; see the device support record. Physical camera-control/profile/peaking checks, controlled OBS tally transitions and reconnect synchronization, and the full retry scenarios remain unverified. Latency and frame-rate acceptance remain unmeasured. Synthetic browser tests establish transport and receiver recovery behavior only; they do not establish Android camera behavior, OBS WebSocket integration, or physical-device performance. Emulators are interaction-only evidence, not camera support evidence.
