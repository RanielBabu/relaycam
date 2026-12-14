# VDO.Ninja reverse-engineering study and RelayCam adaptation brief

**Status:** research PRD / architecture brief (editable)
**Repository studied:** [`steveseguin/vdo.ninja`](https://github.com/steveseguin/vdo.ninja)
**Pinned source:** commit [`33c7a5b0de019c6cba26edfe2552fd005cc15f39`](https://github.com/steveseguin/vdo.ninja/commit/33c7a5b0de019c6cba26edfe2552fd005cc15f39), “Fix camera restoration and overlapping screen share status”.
**Method:** source and README inspection at the pinned commit; citations use GitHub line anchors where practical. This report intentionally does not modify or vendor VDO.Ninja application code.

## Executive decision

**Forking VDO.Ninja is not sufficient by itself for RelayCam’s mandatory controls and tally.** It is a strong browser/WebRTC media foundation, and the pinned tree already contains substantially more than a simple camera page: remote camera control, browser camera constraints, OBS Browser Source integration, tally state, P2P signaling integration, WHIP/WHEP clients, scenes, bitrate requests, and extensive recovery instrumentation. However:

* VDO.Ninja’s repository is primarily a static frontend. Production signaling, TURN, authentication/call-in, and some integrations are separate deployments (README lines [92–104](https://github.com/steveseguin/vdo.ninja/blob/33c7a5b0de019c6cba26edfe2552fd005cc15f39/README.md#L92-L104), [127–135](https://github.com/steveseguin/vdo.ninja/blob/33c7a5b0de019c6cba26edfe2552fd005cc15f39/README.md#L127-L135)).
* Browser APIs cannot promise manual focus, ISO, shutter, white balance, lens control, or PTZ; controls are capability-driven and silently unavailable on unsupported devices. Native camera/driver integrations are needed for deterministic RelayCam controls.
* Its tally is primarily an OBS/browser-source state bridge and a guest-side visual indicator—not a complete RelayCam production tally service with durable source identity, explicit program/preview buses, authorization, audit history, and native-camera guarantees.
* The VDO.Ninja code has a useful protocol shape to adapt, but RelayCam should define its own authoritative control/tally protocol and use VDO.Ninja concepts selectively.

Legend used below: **FACT** is directly observed in source; **INFERENCE** is a reasoned conclusion; **UNKNOWN** means the frontend alone cannot establish it.

## 1. Product roles and user flows

### Roles

1. **Publisher / camera operator:** opens a `push`/camera link, grants camera/microphone access, chooses devices and capture options, and publishes one or more tracks.
2. **Viewer / director:** opens a `view` or `scene` link, receives remote streams, controls layout, mute, requested resolution/bitrate, and (when enabled) camera/device/image controls.
3. **OBS operator:** uses a VDO.Ninja view URL as an OBS Browser Source. OBS exposes `window.obsstudio`; VDO.Ninja synchronizes source visibility, active state, streaming, recording, virtual camera and scene details.
4. **Studio / mixer operator:** uses `studio/index.html` or `control.html` for a room-oriented preview rail, selected stage, layouts, and remote camera controls.
5. **WHIP/WHEP endpoint operator:** publishes to or plays from an HTTP WebRTC endpoint, including external media servers and Twitch WHIP.
6. **Infrastructure operator:** deploys static frontend, signaling WebSocket server, STUN/TURN, optional SFU/Media Server, and separately deployed call-in/auth services.
7. **Integration developer:** embeds via IFRAME API, `postMessage`, OBS browser APIs, or external Stream Deck/Companion tooling.

README describes the product as low-latency remote video for OBS, with director control, smartphone camera use, WHIP/WHEP, and self-hosted SFUs ([README L14–23](https://github.com/steveseguin/vdo.ninja/blob/33c7a5b0de019c6cba26edfe2552fd005cc15f39/README.md#L14-L23)).

### Core flows

```mermaid
flowchart LR
  P[Publisher browser/native app] -->|getUserMedia / screen capture| M[Local MediaStream]
  M --> R[WebRTC sender]
  R --> S[Signaling WebSocket]
  S --> V[Viewer/director]
  R -->|direct ICE path| V
  R -->|TURN relay when needed| V
  V --> O[OBS Browser Source]
  V --> D[Director/mixer UI]
  R --> W[WHIP ingest]
  W --> X[SFU/CDN/Twitch/media server]
  X --> H[WHEP playback]
```

**FACT:** the frontend can be served statically without a build step, but the local HTTP server only serves the frontend; rooms still use configured signaling and relay services (README [L96–112](https://github.com/steveseguin/vdo.ninja/blob/33c7a5b0de019c6cba26edfe2552fd005cc15f39/README.md#L96-L112)).

**INFERENCE:** the normal room path is a signaling-assisted mesh of browser peer connections. “SFU support” is an alternate path/configuration, not an SFU implementation in this repository.

## 2. Camera acquisition and controls

### Acquisition and device identity

The browser path uses `navigator.mediaDevices.getUserMedia`; device discovery uses `enumerateDevices` and constraint application. `callin.js` demonstrates defensive device enumeration ([callin.js L273–286](https://github.com/steveseguin/vdo.ninja/blob/33c7a5b0de019c6cba26edfe2552fd005cc15f39/callin.js#L273-L286)). Permission is required before browsers reveal useful labels/device IDs. The URL/session model stores selected video/audio device and reconnects/replaces tracks rather than assuming a stable hardware API.

The control UI groups reported constraints into:

* **lens:** `pan`, `tilt`, `zoom`, `focusMode`, `focusDistance`
* **image:** `exposureMode`, `exposureTime`, `exposureCompensation`, `iso`, `whiteBalanceMode`, `colorTemperature`, `brightness`, `contrast`, `saturation`, `sharpness`, `torch`
* **capture:** `width`, `height`, `frameRate`, `aspectRatio`, `resizeMode`, `facingMode`

This is explicit in `control.html` ([L1280–1309](https://github.com/steveseguin/vdo.ninja/blob/33c7a5b0de019c6cba26edfe2552fd005cc15f39/control.html#L1280-L1309)). Numeric, enum, and boolean controls are generated only when the remote camera reports a matching capability ([control.html L1894–1900](https://github.com/steveseguin/vdo.ninja/blob/33c7a5b0de019c6cba26edfe2552fd005cc15f39/control.html#L1894-L1900)). **FACT:** this is capability negotiation, not a guarantee that the sensor implements the feature.

### Manual controls and fallback behavior

* **Focus:** quick relative focus controls and “Reset autofocus” produce `ptzFocus`/`ptzAutofocus` actions ([control.html L1969–1997](https://github.com/steveseguin/vdo.ninja/blob/33c7a5b0de019c6cba26edfe2552fd005cc15f39/control.html#L1969-L1997)). Browser camera focus generally means `focusMode`/`focusDistance` constraints when supported.
* **Zoom:** relative zoom buttons produce `ptzZoom`; numeric `zoom` is also rendered when reported. This is digital/driver-defined browser zoom unless a native PTZ bridge interprets it.
* **Pan/tilt:** the UI sends continuous `ptzPan`/`ptzTilt` messages at approximately 110 ms while held, with coarse/fine step selection ([control.html L1903–1967](https://github.com/steveseguin/vdo.ninja/blob/33c7a5b0de019c6cba26edfe2552fd005cc15f39/control.html#L1903-L1967)).
* **ISO/shutter/white balance:** the UI exposes `iso`, `exposureTime`, `whiteBalanceMode`, and `colorTemperature` if the browser track reports them. The source does not turn unsupported browser capabilities into a software emulation. **FACT:** RelayCam must treat these as `supported`, `accepted`, or `rejected/unsupported` per operation.
* **Device/lens selection:** device selection is a constraint/track replacement operation. A physical lens selector, focal-length readout, motorized iris, or deterministic shutter may require a native app, UVC/vendor SDK, or camera gateway; VDO.Ninja cannot supply that through `getUserMedia` alone.
* **Fallback:** unsupported controls are omitted; constraints can fail; users may fall back to browser defaults, alternate devices, lower resolution/frame rate, or a synthetic/test media path. The UI’s remote settings panel labels controls “Reported by this camera” ([control.html L2166–2184](https://github.com/steveseguin/vdo.ninja/blob/33c7a5b0de019c6cba26edfe2552fd005cc15f39/control.html#L2166-L2184)).

### RelayCam requirement

RelayCam should define a camera capability schema separate from raw `MediaTrackCapabilities`, with an explicit per-control result:

```json
{
  "cameraId": "cam-01",
  "control": "shutter",
  "requested": "1/60",
  "status": "applied|clamped|unsupported|failed",
  "actual": "1/60",
  "source": "browser|native|vendor-sdk",
  "timestamp": "..."
}
```

This prevents a UI control from implying that a browser accepted a value when the sensor ignored it.

## 3. Frame processing, canvas/effects, encoding, adaptation

### Processing

VDO.Ninja supports direct camera tracks plus processed tracks. The codebase contains canvas/effects/ML paths and a synthetic test-media implementation. The latter is a useful concrete example: it creates a canvas, sets requested dimensions and FPS, paints frames, and calls `canvas.captureStream(targetFps)` (`lib.js` [L1471–1551](https://github.com/steveseguin/vdo.ninja/blob/33c7a5b0de019c6cba26edfe2552fd005cc15f39/lib.js#L1471-L1551)). If `captureStream` is unavailable, the synthetic video track is disabled (**FACT**). Effects can therefore change the media source before it reaches the sender, but browser background throttling and GPU/ML support remain platform-dependent.

### Encoding and codec selection

WebRTC’s negotiated codec is browser/SDP dependent. The `codecs.html` tool detects `RTCRtpSender.getCapabilities`, MediaRecorder, WebCodecs, WebRTC encode/decode, scalability modes, and hardware acceleration. URL parameters can request `vp8`, `vp9`, `h264`, `av1`, `h265`, or `webp`; the documentation warns that support varies and fallback is required ([codecs.html L443–524](https://github.com/steveseguin/vdo.ninja/blob/33c7a5b0de019c6cba26edfe2552fd005cc15f39/codecs.html#L443-L524)). This detection is diagnostic; it does not make a codec universally available.

The source stores optional SVC `scalabilityMode` and WHIP codec/bitrate settings in the session (`webrtc.js` [L1665–1685](https://github.com/steveseguin/vdo.ninja/blob/33c7a5b0de019c6cba26edfe2552fd005cc15f39/webrtc.js#L1665-L1685); `main.js` [L1240–1251](https://github.com/steveseguin/vdo.ninja/blob/33c7a5b0de019c6cba26edfe2552fd005cc15f39/main.js#L1240-L1251)). **UNKNOWN:** the exact final codec chosen for every browser is not statically determinable; inspect SDP and `RTCOutboundRtpStreamStats` at runtime.

### Bitrate/resolution adaptation

There are two distinct mechanisms:

1. Receiver/director sends requested bitrate or dimensions to a publisher. Scene visibility and OBS source visibility feed an optimization path; hidden sources can be assigned an optimized bitrate (`lib.js` [L4052–4071](https://github.com/steveseguin/vdo.ninja/blob/33c7a5b0de019c6cba26edfe2552fd005cc15f39/lib.js#L4052-L4071)).
2. The control console budgets the selected preview separately from background rail previews. Its UI explicitly says this is “Per operator, not the program feed” and limits the selected preview while leaving others at a lower rail rate ([control.html L2186–2229](https://github.com/steveseguin/vdo.ninja/blob/33c7a5b0de019c6cba26edfe2552fd005cc15f39/control.html#L2186-L2229)).

The sender-side implementation ultimately depends on WebRTC sender parameters and browser congestion control. **INFERENCE:** a requested bitrate is a target, not a hard wire guarantee; congestion control, codec, CPU, and receiver policies can override it. RelayCam should display requested and observed bitrate separately.

### Timestamps and buffering

The browser camera track supplies capture timestamps; canvas capture and WebRTC preserve a media clock rather than RelayCam assigning application timestamps to each frame. The session includes jitter/audio buffering modes and a minimum receiver jitter-buffer policy (`main.js` [L3718–3720](https://github.com/steveseguin/vdo.ninja/blob/33c7a5b0de019c6cba26edfe2552fd005cc15f39/main.js#L3718-L3720)). Audio has optional sync/buffer modes (`webrtc.js` [L1059–1065](https://github.com/steveseguin/vdo.ninja/blob/33c7a5b0de019c6cba26edfe2552fd005cc15f39/webrtc.js#L1059-L1065)). **UNKNOWN:** exact per-browser buffer depth is runtime implementation behavior, not a fixed VDO.Ninja constant.

## 4. Complete transport lifecycle

```mermaid
sequenceDiagram
  participant C as Camera browser
  participant WS as Signaling WSS
  participant V as Viewer/director
  participant ICE as STUN/TURN
  participant E as WHIP/WHEP server
  C->>C: getUserMedia, constraints, effects
  C->>WS: join room / advertise stream identity
  V->>WS: request stream
  WS-->>C: peer/session request
  C->>C: RTCPeerConnection + add tracks
  C->>V: SDP offer/answer via signaling
  C->>ICE: gather ICE candidates
  V->>ICE: connectivity checks
  C-->>V: SRTP media direct or TURN-relayed
  V->>C: data-channel controls (bitrate, scene, OBS/tally state)
  V->>V: attach remote tracks to video/audio
  C->>E: optional WHIP SDP POST
  E-->>C: SDP answer
  V->>E: optional WHEP SDP exchange
```

### Signaling and peer connections

**FACT:** VDO.Ninja’s frontend relies on signaling servers in separate repositories. The README names `websocket_server`, advanced `&wss2=`, older fanout `&wss=`, and warns that hosting the frontend does not deploy signaling or relay services ([README L127–135](https://github.com/steveseguin/vdo.ninja/blob/33c7a5b0de019c6cba26edfe2552fd005cc15f39/README.md#L127-L135)). The frontend holds room IDs, stream IDs, UUIDs, queued ICE candidates, peer state, and reliability counters.

The typical lifecycle is: obtain media → initialize `RTCPeerConnection` with ICE configuration → exchange offer/answer/candidates through the signaling channel → open data channels → send initial settings → attach tracks → monitor stats/connection state. On a fresh viewer connection, the receiver sends settings and immediately synchronizes OBS/tally state (`webrtc.js` [L24814–24845](https://github.com/steveseguin/vdo.ninja/blob/33c7a5b0de019c6cba26edfe2552fd005cc15f39/webrtc.js#L24814-L24845)).

### ICE/STUN/TURN

`getTURNList()` fetches a region-aware server list, caches it for an hour, uses `session.stunServers`, adds TURN credentials, and falls back to a baked-in list if the service fails (`webrtc.js` [L493–572](https://github.com/steveseguin/vdo.ninja/blob/33c7a5b0de019c6cba26edfe2552fd005cc15f39/webrtc.js#L493-L572)). Privacy/relay mode sets `iceTransportPolicy = "relay"` (`webrtc.js` [L527–535](https://github.com/steveseguin/vdo.ninja/blob/33c7a5b0de019c6cba26edfe2552fd005cc15f39/webrtc.js#L527-L535)). `callin.js` has a Google STUN fallback when no configured ICE servers exist ([L502–506](https://github.com/steveseguin/vdo.ninja/blob/33c7a5b0de019c6cba26edfe2552fd005cc15f39/callin.js#L502-L506)).

### P2P, SFU, WHIP, WHEP

* **P2P/mesh:** the default remote guest/viewer path uses browser peer connections; each viewer can create a relationship with a publisher.
* **SFU/media server:** supported by configuration/integration, but the SFU is not implemented in this repository. README points to external/self-hosted SFU and Meshcast services.
* **WHIP output:** URL parameters configure an endpoint and token (`main.js` [L1191–1229](https://github.com/steveseguin/vdo.ninja/blob/33c7a5b0de019c6cba26edfe2552fd005cc15f39/main.js#L1191-L1229)). The concrete Twitch path creates a peer connection, adds tracks as `sendonly`, creates an offer, waits for ICE gathering with a two-second timeout, POSTs `application/sdp` with bearer authorization, then applies the SDP answer (`main.js` [L2864–2907](https://github.com/steveseguin/vdo.ninja/blob/33c7a5b0de019c6cba26edfe2552fd005cc15f39/main.js#L2864-L2907)).
* **WHEP input:** `whepplay`/`whep` configures playback and a default two-second ICE wait (`main.js` [L1167–1184](https://github.com/steveseguin/vdo.ninja/blob/33c7a5b0de019c6cba26edfe2552fd005cc15f39/main.js#L1167-L1184), [L1253–1260](https://github.com/steveseguin/vdo.ninja/blob/33c7a5b0de019c6cba26edfe2552fd005cc15f39/main.js#L1253-L1260)).

### Reconnects, keyframes, failure modes

Observed design elements include queued/expired ICE counters, invalid-state answer suppression, candidate errors, relay escalation/restoration, WHEP WebSocket fallback, peer-recovery attempts, automatic WHEP fallback, media-stall detection/restarts, connecting watchdog, and dropped description queues (`webrtc.js` [L1560–1578](https://github.com/steveseguin/vdo.ninja/blob/33c7a5b0de019c6cba26edfe2552fd005cc15f39/webrtc.js#L1560-L1578)). WHIP has optional keyframe controls for output and new viewers (`main.js` [L1231–1237](https://github.com/steveseguin/vdo.ninja/blob/33c7a5b0de019c6cba26edfe2552fd005cc15f39/main.js#L1231-L1237)). The explicit Twitch connection handler resets UI on failed/disconnected state (`main.js` [L2915–2924](https://github.com/steveseguin/vdo.ninja/blob/33c7a5b0de019c6cba26edfe2552fd005cc15f39/main.js#L2915-L2924)).

**Failure classes for RelayCam:** permission denial; device unplug/track ended; unsupported constraints; stale signaling; invalid SDP state; ICE exhaustion; TURN outage/credential expiry; NAT/firewall; codec mismatch; encoder overload; receiver autoplay policy; media stall; app/tab suspension; OBS source hidden or destroyed. RelayCam should make these observable as typed, user-actionable states instead of one generic “offline” badge.

## 5. Signaling server implementation (separate official repository)

The frontend README points to `steveseguin/websocket_server`; this study also inspected its pinned commit [`5b65d419d17db58142591ff6881f9ae4e9d8ba7c`](https://github.com/steveseguin/websocket_server/commit/5b65d419d17db58142591ff6881f9ae4e9d8ba7c), “Harden signaling input handling and document self-hosted setup”. This is important: it is signaling only, not a media relay or website (server README [L1–4](https://github.com/steveseguin/websocket_server/blob/5b65d419d17db58142591ff6881f9ae4e9d8ba7c/README.md#L1-L4)).

### Protocol variants

* `server.js`: generic fanout to every other connected client.
* `vdoninja.js`: filtered fanout using room/stream filtering.
* `vdoninja_advanced.js`: stateful routing with server-assigned UUIDs, stream lookup, waiting viewers, room listings, director ownership, and migration. The README explicitly says these are different wire protocols and that URL selection is `wss=` for fanout versus `wss2=` for advanced routing ([README L7–17](https://github.com/steveseguin/websocket_server/blob/5b65d419d17db58142591ff6881f9ae4e9d8ba7c/README.md#L7-L17)).

### Advanced routing behavior

```mermaid
sequenceDiagram
  participant V as Viewer WSS client
  participant S as Advanced signaling server
  participant P as Publisher WSS client
  V->>S: play(streamID)
  alt stream absent
    S-->>V: queue viewer by streamID
  else stream present
    S->>P: offerSDP(UUID=viewer)
  end
  P->>S: SDP/ICE message addressed to viewer UUID
  S->>V: forward message with server-owned sender UUID
  V->>P: answer/ICE message
  S->>P: forward message
```

**FACT:** the advanced server holds `clients`, `streams`, `streamIDs`, callback viewers, directors, room membership, and room lists ([vdoninja_advanced.js L52–61](https://github.com/steveseguin/websocket_server/blob/5b65d419d17db58142591ff6881f9ae4e9d8ba7c/vdoninja_advanced.js#L52-L61)). Disconnect cleanup removes the client, stream mapping, director mapping, room membership, and queued callbacks ([L76–96](https://github.com/steveseguin/websocket_server/blob/5b65d419d17db58142591ff6881f9ae4e9d8ba7c/vdoninja_advanced.js#L76-L96)).

`play` queues a viewer when the stream is absent and asks the publisher for an SDP offer when it exists ([L139–160](https://github.com/steveseguin/websocket_server/blob/5b65d419d17db58142591ff6881f9ae4e9d8ba7c/vdoninja_advanced.js#L139-L160)). `seed` prevents a live connection from changing stream ID and rejects an ID already owned by another live connection ([L162–198](https://github.com/steveseguin/websocket_server/blob/5b65d419d17db58142591ff6881f9ae4e9d8ba7c/vdoninja_advanced.js#L162-L198)). Addressed messages require a UUID; the server replaces the client-supplied sender identity and deletes `from` before forwarding ([L120–135](https://github.com/steveseguin/websocket_server/blob/5b65d419d17db58142591ff6881f9ae4e9d8ba7c/vdoninja_advanced.js#L120-L135)).

Room joining can claim a director role, returns a member listing, notifies existing members, and supports director-authorized migration between rooms ([L200–261](https://github.com/steveseguin/websocket_server/blob/5b65d419d17db58142591ff6881f9ae4e9d8ba7c/vdoninja_advanced.js#L200-L261)). **FACT:** this is useful routing state, but the server source does not establish application-level authentication/authorization for a RelayCam control plane; room IDs and protocol messages must be wrapped with RelayCam authorization and rate limits.

### Operational implications

The signaling README requires trusted WSS certificates, warns that a successful WSS connection proves signaling only, and says STUN/TURN/media traversal is separate ([README L33–47](https://github.com/steveseguin/websocket_server/blob/5b65d419d17db58142591ff6881f9ae4e9d8ba7c/README.md#L33-L47), [L107–113](https://github.com/steveseguin/websocket_server/blob/5b65d419d17db58142591ff6881f9ae4e9d8ba7c/README.md#L107-L113)). The advanced process can fall back from TLS to HTTP if certificate setup fails, so a process being “up” is not proof that WSS works. Node reads certificates at startup; certificate renewal needs a controlled restart. The README states that automated tests cover signaling/TLS/routing but not physical media or OS certificate installation ([L150–160](https://github.com/steveseguin/websocket_server/blob/5b65d419d17db58142591ff6881f9ae4e9d8ba7c/README.md#L150-L160)).

**RelayCam adaptation:** fork the routing concepts only after defining authenticated camera ownership, stable camera identity, operator scopes, room ACLs, message size/rate limits, replay protection, audit events, and explicit tally authority. Treat signaling as a control-plane dependency; never infer that media is healthy from WSS health.

## 6. How OBS receives video

The primary documented path is an **OBS Browser Source**, not a proprietary transport: the operator adds a VDO.Ninja view/scene URL to OBS. The browser page receives WebRTC media and renders it into the page/DOM; OBS captures that rendered page. README’s quick start explicitly says “Add your Camera to OBS” ([README L27–34](https://github.com/steveseguin/vdo.ninja/blob/33c7a5b0de019c6cba26edfe2552fd005cc15f39/README.md#L27-L34)).

Within an OBS Browser Source, VDO.Ninja detects `window.obsstudio`, reads source/scene state, and synchronizes it. `getTallyState()` exports `visibility`, `sourceActive`, `streaming`, `recording`, and `virtualcam` (`lib.js` [L4074–4097](https://github.com/steveseguin/vdo.ninja/blob/33c7a5b0de019c6cba26edfe2552fd005cc15f39/lib.js#L4074-L4097)). External/native OBS receiver paths are separate projects; README lists a Ninja OBS Plugin and custom OBS builds ([README L59–69](https://github.com/steveseguin/vdo.ninja/blob/33c7a5b0de019c6cba26edfe2552fd005cc15f39/README.md#L59-L69)).

## 7. Tally: what exists and what does not

### What VDO.Ninja implements

VDO.Ninja **does have tally behavior**, but it is distributed across OBS integration, scene visibility, data-channel messages, IFRAME API events, and guest rendering.

1. URL flags enable or disable a visible tally style: `tally`, `tallyoff`, `notally`, `disabletally`, `to` (`main.js` [L4522–4529](https://github.com/steveseguin/vdo.ninja/blob/33c7a5b0de019c6cba26edfe2552fd005cc15f39/main.js#L4522-L4529)).
2. The common envelope contains `source`, `UUID`, `streamID`, `connected`, an `obsState` object, and `sceneDisplay` (`lib.js` [L4074–4097](https://github.com/steveseguin/vdo.ninja/blob/33c7a5b0de019c6cba26edfe2552fd005cc15f39/lib.js#L4074-L4097)).
3. `obsState` includes `visibility`, `sourceActive`, `streaming`, `recording`, and `virtualcam`; null is used when disconnected or unknown.
4. Snapshots cover local OBS state and remote peers; emissions use `pokeAPI("obs-state")` and IFRAME `tally` notifications (`lib.js` [L4099–4134](https://github.com/steveseguin/vdo.ninja/blob/33c7a5b0de019c6cba26edfe2552fd005cc15f39/lib.js#L4099-L4134)).
5. An IFRAME `sceneState` message can set remote `obsState.visibility` and `obsState.recording`, then send the message to connected peers (`main.js` [L9525–9532](https://github.com/steveseguin/vdo.ninja/blob/33c7a5b0de019c6cba26edfe2552fd005cc15f39/main.js#L9525-L9532)).
6. Guest-side `applySceneState()` derives `visibility`, “on deck”, and `recording` from remote OBS state and scene membership; an explicit `tallyOverride` supports states 0–3 (`lib.js` [L4997–5045](https://github.com/steveseguin/vdo.ninja/blob/33c7a5b0de019c6cba26edfe2552fd005cc15f39/lib.js#L4997-L5045)).
7. `getStreamInfo` returns stream labels, IDs, per-stream tally snapshots, and a top-level tally array to the embedding parent (`main.js` [L9833–9855](https://github.com/steveseguin/vdo.ninja/blob/33c7a5b0de019c6cba26edfe2552fd005cc15f39/main.js#L9833-L9855)).
8. New viewers receive current OBS/tally state immediately (`webrtc.js` [L24834–24841](https://github.com/steveseguin/vdo.ninja/blob/33c7a5b0de019c6cba26edfe2552fd005cc15f39/webrtc.js#L24834-L24841)).

### Program/preview semantics

**FACT:** the code models source visibility, OBS source active state, scene membership/display, recording, and streaming. It derives a guest state roughly equivalent to:

* **live/program:** source is active, visible in the scene, and streaming/recording where applicable;
* **preview/on-deck:** source is visible/scene-associated but not active in program;
* **off:** source hidden/inactive/disconnected;
* **override:** explicit numeric tally override can force states.

**INFERENCE:** this is functionally program/preview-ish, but it is not a standards-backed, independently authoritative preview/program bus. The state is influenced by the OBS Browser Source’s local scene and messages sent over the VDO.Ninja peer/data channel. There is no evidence in this repository of a dedicated tally server, durable event log, SMPTE/AMWA tally protocol, or authenticated multi-operator arbitration.

### Identity and OBS integration limits

Identity uses VDO.Ninja `streamID` plus per-connection `UUID`; screen variants append `:s` in the tally envelope. Labels are separately exposed through stream info. That is sufficient for a room session but not a durable camera identity across reconnects unless RelayCam adds a stable camera UUID and epoch.

**Does VDO.Ninja have OBS tally?** Yes, when running as an OBS Browser Source and `window.obsstudio` is available. **Does it provide native OBS plugin tally by this frontend?** No; the plugin is a separate project. **Does it provide a complete RelayCam tally backend?** No. **Does it distinguish program/preview?** It derives visibility/active/on-deck/recording states, but RelayCam should define explicit `program`, `preview`, `standby`, `offline`, and `unknown` values rather than relying on the derived booleans.

## 8. Security, licensing, deployment, operations

### Security

* Serve camera pages over HTTPS; localhost is an exception for local development. Browser permissions, autoplay, cross-origin iframe policy, and `postMessage` origin validation are trust boundaries.
* Room/password/hash links are bearer-like capabilities. Do not put long-lived control credentials in public URLs; use scoped, expiring operator tokens for RelayCam.
* TURN credentials and signaling endpoints are operational secrets. The pinned frontend contains fallback TURN credentials; a RelayCam fork must not blindly inherit third-party infrastructure or credentials.
* Validate all remote control actions server-side/native-side. A UI’s capability list is not authorization.
* Treat labels, chat, room names, and metadata as untrusted content; avoid HTML injection and log leakage.
* Relay mode can improve privacy by forcing `iceTransportPolicy: relay`, but increases cost and creates relay availability dependence.

### Licensing and upstream obligations

The repository includes AGPLv3 (`AGPLv3.md`, `LICENSE`, `LICENCE`). A network-accessible modified version of covered code generally triggers AGPL source-offer obligations; obtain legal review before embedding a fork in a proprietary RelayCam product. Third-party assets have their own licenses. The README also notes separate native apps and projects—do not assume their code or licenses are part of this repository.

### Deployment

Minimum production topology:

```mermaid
flowchart TB
  CDN[HTTPS static frontend] --> B[Publisher/viewer browsers]
  B <--> SIG[Authenticated signaling WSS]
  B --> STUN[STUN]
  B --> TURN[TURN relay pool]
  B -. optional .-> SFU[SFU / WHIP-WHEP media server]
  OBS[OBS Browser Source] --> CDN
  OPS[Operator API] --> SIG
  OPS --> TALLY[Authoritative RelayCam tally service]
```

For RelayCam, separate static assets, signaling, media relay, control API, tally authority, and observability. Add TLS, health checks, regional TURN capacity, rate limits, room lifecycle/cleanup, clock synchronization, and metrics for join latency, ICE path, bitrate, stalls, reconnects, and control acceptance.

## 9. Component and state models

```mermaid
flowchart LR
  UI[main.html / studio / control] --> Session[session state in webrtc.js]
  Session --> Media[media acquisition and effects in lib.js/main.js]
  Session --> Peer[WebRTC peer lifecycle in webrtc.js]
  Peer --> Signaling[external websocket_server]
  Peer --> Relay[external STUN/TURN]
  Peer --> Data[control / OBS / tally data channels]
  Data --> Tally[lib.js tally envelope + scene state]
  Peer --> Render[video/audio DOM + OBS Browser Source]
  Peer --> Whip[whip.html / WHEP paths]
```

```mermaid
stateDiagram-v2
  [*] --> Idle
  Idle --> Permission: request camera/mic
  Permission --> Capturing: granted
  Permission --> Error: denied/unsupported
  Capturing --> Signaling: join room
  Signaling --> Negotiating: offer/answer
  Negotiating --> Connecting: ICE checks
  Connecting --> Live: connected + tracks
  Live --> Reconfiguring: device/constraint/control request
  Reconfiguring --> Live: replace/apply succeeds
  Live --> Recovering: stall/disconnect/ICE failure
  Recovering --> Live: peer/relay restart succeeds
  Recovering --> Error: retries exhausted
  Live --> Stopped: hangup/track ended
  Error --> Permission: user retry
```

```mermaid
sequenceDiagram
  participant OBS as OBS Browser Source
  participant V as VDO.Ninja viewer
  participant P as publisher
  OBS->>V: source visibility/active/streaming/recording state
  V->>P: obsState + sceneDisplay data message
  P->>P: applySceneState / tallyOverride
  P-->>V: tally API / IFRAME notifications
  V-->>OBS: rendered tally indicator (if enabled)
```

## 10. Feature-to-implementation mapping

| RelayCam concern | VDO.Ninja evidence | Reuse assessment |
|---|---|---|
| Browser camera capture | `getUserMedia`, device enumeration, track replacement | Reuse concepts; add authoritative device service |
| Lens/focus/zoom | capability-driven controls; `ptz*` messages | Reuse message shape; require native adapters for guarantees |
| ISO/shutter/WB | raw browser constraints when reported | Add typed acknowledgements and vendor/native path |
| Effects/canvas | `canvas.captureStream`, effects/ML assets | Reuse selectively; test latency/GPU cost |
| Codec/bitrate | codec detector, URL preferences, WebRTC stats | Reuse negotiation ideas; make policy server-owned |
| P2P | WebRTC peer lifecycle | Strong candidate for fork/library extraction |
| TURN | dynamic list/cache/fallback/relay policy | Rebuild credentials and operations for RelayCam |
| SFU | external integration | Choose and operate a real SFU; do not expect this repo to provide one |
| WHIP/WHEP | `whip.html`, `whep.html`, `main.js` output path | Reuse client behavior after endpoint/security review |
| OBS receive | Browser Source rendering; separate OBS plugin | Browser Source is simplest MVP; native plugin is later |
| Tally | `obsState`, `sceneDisplay`, `tallyOverride`, IFRAME API | Protocol inspiration only; build authoritative service |
| Stable identity | room/stream/UUID/label | Add persistent camera UUID and session/epoch |
| Operations | frontend docs and external service references | Must build RelayCam deployment, metrics, auth, support |

## 11. Recommended RelayCam adaptation plan

### Phase 0 — contract first

Define stable camera identity, operator identity, permissions, control capability schema, control result schema, program/preview state machine, event ordering, and reconnect epochs. Specify that `unknown` is distinct from `off`.

### Phase 1 — browser MVP

Use a VDO.Ninja-like static client and WebRTC P2P path for camera preview. Implement device selection, resolution/FPS, mute, basic focus/zoom where supported, and a server-authoritative tally API. Use Browser Source output for OBS. Do not promise ISO/shutter/WB until a capability result is confirmed.

### Phase 2 — production transport

Add authenticated signaling, TURN pool, relay-only privacy mode, room authorization, metrics, typed reconnect states, and an SFU for one-to-many/program distribution. Add WHIP/WHEP only after endpoint lifecycle, bearer-token handling, ICE trickle policy, and keyframe behavior are tested.

### Phase 3 — deterministic camera control

Build a native Android/desktop gateway or vendor SDK adapter for cameras requiring reliable manual focus, ISO, shutter, white balance, lens, or PTZ. Keep browser controls as best-effort fallback and report actual applied values.

### Phase 4 — production tally and OBS integration

Make tally authority server-side with explicit `program`, `preview`, `standby`, `offline`, and `unknown`. Push signed state updates to camera gateways and browsers. Implement OBS Browser Source compatibility first; add a native OBS plugin only if direct source lifecycle/tally/latency requirements justify it.

### Phase 5 — verification

Test browser/device matrix; permission revocation; unplug/replug; camera switching; unsupported constraints; encoder overload; codec fallback; packet loss; NAT types; TURN-only; SFU overload; WHIP/WHEP server failure; OBS scene/source transitions; reconnect identity; stale tally messages; clock skew; and operator authorization races.

## 12. Facts, inferences, unknowns checklist

### Facts established at the pinned commit

* The repository is a no-build static frontend and sample-app repository; production backends are separate.
* It supports browser camera/device constraints, effects/canvas paths, WebRTC P2P flows, external STUN/TURN, WHIP/WHEP clients, and OBS Browser Source state integration.
* It has tally-related flags, state envelopes, scene/OBS synchronization, IFRAME/API notifications, and guest-side rendering.
* It exposes a director/control UI with capability-driven lens/image/capture controls and preview bitrate budgeting.

### Inferences

* Default room media is a signaling-assisted peer mesh; SFU is a configured external path.
* Requested bitrate/resolution is advisory under browser congestion control.
* The tally model approximates program/preview semantics through OBS visibility/active/scene state but is not a standalone production tally authority.

### Unknowns not answerable from this repository alone

* Exact signaling-server message schema and server authorization guarantees.
* Production TURN credential issuance, rotation, quotas, and retention policies.
* Which camera models expose each manual control through each browser/OS.
* Exact runtime codec, hardware encoder, jitter buffer, and keyframe behavior for a given browser/device.
* SFU implementation and scaling characteristics.
* Native iOS/Android app internals and whether they expose controls unavailable to the browser.
* Whether an external OBS plugin supplies a different transport/tally model than the Browser Source path.

## Primary source index

* [README.md](https://github.com/steveseguin/vdo.ninja/blob/33c7a5b0de019c6cba26edfe2552fd005cc15f39/README.md)
* [main.js](https://github.com/steveseguin/vdo.ninja/blob/33c7a5b0de019c6cba26edfe2552fd005cc15f39/main.js)
* [lib.js](https://github.com/steveseguin/vdo.ninja/blob/33c7a5b0de019c6cba26edfe2552fd005cc15f39/lib.js)
* [webrtc.js](https://github.com/steveseguin/vdo.ninja/blob/33c7a5b0de019c6cba26edfe2552fd005cc15f39/webrtc.js)
* [control.html](https://github.com/steveseguin/vdo.ninja/blob/33c7a5b0de019c6cba26edfe2552fd005cc15f39/control.html)
* [callin.js](https://github.com/steveseguin/vdo.ninja/blob/33c7a5b0de019c6cba26edfe2552fd005cc15f39/callin.js)
* [codecs.html](https://github.com/steveseguin/vdo.ninja/blob/33c7a5b0de019c6cba26edfe2552fd005cc15f39/codecs.html)
* [AGPLv3.md](https://github.com/steveseguin/vdo.ninja/blob/33c7a5b0de019c6cba26edfe2552fd005cc15f39/AGPLv3.md)
* External backend references named by README: [websocket_server](https://github.com/steveseguin/websocket_server), [offline_deployment](https://github.com/steveseguin/offline_deployment), [Ninja OBS Plugin](https://steveseguin.github.io/ninja-obs-plugin/).
