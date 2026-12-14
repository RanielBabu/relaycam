# RelayCam MVP foundation

Minimal Android 11+ camera sender with a local-network WebRTC connection to RelayCam Studio and a dedicated OBS Browser Source receiver. The phone app uses Android Camera2 via WebRTC's Camera2 capturer. Each Studio/OBS receiver gets an independent direct WebRTC peer connection from the phone; the small laptop process only serves the pages and forwards WebRTC signaling.

## Run Studio

Requirements: Node.js 20+ and npm. From the repository root:

```sh
npm install
npm start
```

Open `http://<laptop-LAN-IP>:8080` in a current browser, enter the phone ID (default `phone-1`), and connect. On the phone, install/run the Android app, enter the laptop's LAN IP and port (for example `192.168.1.20:8080`) and the same phone ID, grant camera access, then tap **Start feed**. The camera preview is local to the phone; the Studio preview changes to the live feed after the WebRTC connection succeeds. **Stop feed** closes the camera and peer connections and shows the offline state.

The phone and laptop must be on a network that allows client-to-client traffic. WebRTC uses no TURN relay; STUN may assist discovery, but this MVP is intended for a shared local network. The signaling endpoint is unencrypted and has no pairing/authentication; use only on a trusted LAN. A firewall may need to allow the Studio port and WebRTC UDP traffic.

## OBS Browser Source

In Studio, use the displayed URL, normally `http://<laptop-LAN-IP>:8080/obs?id=phone-1`. In OBS add a **Browser Source**, paste the URL, enable **Shutdown source when not visible** only if you accept reconnecting whenever it is hidden, and set the source dimensions to match the production canvas. The source shows an explicit offline/waiting overlay when the phone is not sending. The OBS page has a separate direct WebRTC connection to the phone, so keep the phone running while testing both previews.

## Build and test

Open the root folder in Android Studio (current stable; Android SDK 35 and JDK 17 required) and let Gradle sync, then run the `app` configuration on an Android 11+ physical device. Set `local.properties` only if Android Studio does not find your SDK. Command-line build when Gradle is installed: `gradle :app:assembleDebug`.

The automated tests run with `npm test` (Node.js 20+ and Google Chrome installed). They start the real signaling process; one verifies signaling and offline state, and another uses headless Chrome to send generated canvas video frames over real WebRTC peer connections to both the Studio preview and the OBS Browser Source. The media test verifies both receivers decode the expected frame dimensions and advance playback. Synthetic frames validate the browser receiver/media path, not Android camera capture or physical device performance.

## Acceptance status and limits

This is the first runnable foundation, not the complete #12 MVP. It does not yet implement camera controls, capability discovery, tally, reconnection policy, diagnostics/quality metrics, pairing, audio, or a multiple-phone Studio selector. Test browser video decoding and OBS operation on the production laptop, and verify camera use on physical Android hardware before relying on it. No physical device, OBS, or under-80-ms latency acceptance was performed in this environment. Emulators are interaction-only evidence, not camera support evidence.
