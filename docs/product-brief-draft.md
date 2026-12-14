# RelayCam — Product Brief Draft

> Working document, not a final specification. Edit freely as product decisions become clearer.

## 1. Product idea

RelayCam turns a phone into a responsive, remotely controlled production camera for live video. It should feel closer to a professional camera monitor than a generic webcam: low-latency video, useful manual controls, reliable connection behavior, and clear feedback for the camera operator and director.

The first version should prioritize a trustworthy media path over feature volume. We will start a separate repository rather than extend the existing ChurchCam prototype directly.

## 2. Problem

Existing phone-camera workflows often force a choice between:

- low latency with visibly reduced quality;
- better quality with too much delay;
- manual setup that is difficult during a live production; or
- camera controls that are disconnected from the actual video feed.

RelayCam should make the important tradeoffs explicit and measurable rather than hiding them behind a single quality preset.

## 3. Product goals

### Primary goals

1. Deliver a live phone-camera feed with consistently low, measurable end-to-end latency.
2. Preserve as much camera detail as the network, encoder, and receiver can support.
3. Provide dependable manual camera controls for a real operator.
4. Make camera connection, identity, and status understandable at a glance.
5. Keep video transport separate from control, tally, discovery, and intercom features.
6. Work with the intended live-production receiver, initially OBS.
7. Make failures recoverable without requiring the operator to restart everything.

### Success criteria for the first usable release

These are targets to validate on real devices, not assumptions:

- Video reaches the receiver with a measured latency target of **under 100 ms on a favorable local network**.
- The system reports latency, bitrate, frame rate, resolution, and connection state.
- Video reconnects after a temporary network interruption without restarting the app.
- A director can identify a camera and its current tally state without manual guesswork.
- Camera settings remain stable while the stream is running.
- The app does not silently fall back to a quality level that makes the feed unusable.

## 4. Non-goals for the first release

- Reproducing every feature of VDO.Ninja.
- Building a general-purpose video conferencing product.
- Supporting every phone model and every camera capability immediately.
- Implementing multi-camera production switching inside the phone app.
- Replacing OBS.
- Adding advanced AI tracking before the core media path is reliable.
- Supporting arbitrary internet traversal before the local-network workflow is proven.
- Preserving compatibility with every endpoint in the existing ChurchCam prototype.

## 5. Users

### Camera operator

Uses the phone as a camera. Needs a clear preview, reliable controls, battery/network warnings, and confidence that the feed is live.

### Director or producer

Receives one or more camera feeds in OBS or another production tool. Needs quick source identification, tally feedback, predictable latency, and the ability to communicate with the operator.

### Developer/operator

Sets up the system, diagnoses connection problems, and needs useful telemetry instead of opaque failures.

## 6. Core experience

### Camera startup

1. Operator opens RelayCam.
2. The app requests camera and microphone permissions only when needed.
3. The app selects a default rear camera and a safe initial capture profile.
4. The app displays a local preview and connection status.
5. The app discovers or connects to the production control service.
6. The receiver connects to the camera feed.
7. The operator sees a clear connected/live state and any active tally.

### During production

- The camera feed continues while the operator uses the control surface.
- Settings changes are applied without stopping the stream where the device supports it.
- The operator can change lens, zoom, focus, exposure, white balance, and frame profile.
- The director can see camera reachability and latency.
- Tally changes reach the phone quickly and visibly.
- Temporary failures show a diagnosis and recover automatically when possible.

### Shutdown

- The operator can stop streaming explicitly.
- The app releases camera and microphone resources cleanly.
- The receiver and control service see the device leave rather than waiting indefinitely for a timeout.

## 7. Video requirements

### Capture

- Use the device camera APIs directly through a deliberate capture abstraction.
- Support rear-camera selection first; add front and physical-lens selection where reliable.
- Expose only capture modes supported by the active device.
- Avoid forcing a high-resolution capture mode that the encoder or network cannot sustain.
- Preserve timestamps from capture through transport.
- Use backpressure that favors current frames over an ever-growing queue.

### Encoding

- Prefer hardware-accelerated video encoding where the device supports it.
- Start with H.264 for broad receiver compatibility.
- Make bitrate, frame rate, keyframe interval, and resolution observable and configurable.
- Define behavior when the encoder cannot sustain the requested profile.
- Measure quality and latency separately; a low bitrate must not be described as high quality.

### Transport

- Evaluate native WebRTC as the default low-latency transport.
- Keep signaling/control separate from media bytes.
- Support direct local-network media first.
- Design reconnect, keyframe recovery, congestion response, and receiver compatibility before adding internet traversal.
- Do not make MJPEG or a custom binary WebSocket protocol the primary transport unless measurements demonstrate a compelling reason.
- Keep an optional diagnostic/compatibility stream only if it is inexpensive to maintain.

### Media telemetry

The system should expose, at minimum:

- capture resolution and frame rate;
- encoded resolution and frame rate;
- codec;
- target and actual bitrate;
- dropped frames;
- encoder queue/backpressure state;
- transport round-trip time;
- receiver/transport packet loss where available;
- reconnect count and last failure reason;
- battery and thermal state.

## 8. Mandatory camera features

The following are **must-have features**, not optional follow-up work. The new app is not ready for feature expansion until these controls work reliably on the supported device matrix.

### Camera and lens selection

- Choose which physical camera is active: front, rear, ultrawide, wide, telephoto, macro, or another exposed lens.
- Show the selected camera/lens by stable name and useful characteristics where available.
- Switch lenses without accidentally selecting a digital crop that looks like an optical lens.
- Report when a requested lens is unavailable or cannot be switched while streaming.
- Preserve the selected lens across reconnects when the device supports it.

### Focus peaking and focus

- Provide real-time focus peaking in the operator preview.
- Make focus peaking an overlay or analysis branch that does not alter the transmitted media unless explicitly requested.
- Support autofocus, focus lock, and manual focus distance where the camera exposes those capabilities.
- Support tap-to-focus or a manual focus control where the platform allows it.
- Make focus-peaking intensity or visibility adjustable if the overlay becomes distracting.

### ISO / exposure sensitivity

- Support automatic ISO and manual ISO where supported.
- Display the currently applied value, not only the requested value.
- Show when the device rejects a requested ISO range.
- Define how ISO interacts with automatic exposure, shutter speed, and exposure compensation.

### Shutter speed / exposure time

- Support automatic shutter speed and manual exposure time where supported.
- Display the applied shutter value in an operator-friendly unit such as milliseconds or shutter notation.
- Prevent invalid combinations of shutter speed and frame rate.
- Make the interaction between manual shutter, manual ISO, and exposure compensation explicit.

### White balance

- Support automatic white balance.
- Support manual white-balance temperature or the closest device-supported control.
- Display the applied white-balance mode/value.
- Show failure or approximation when the device cannot provide the requested Kelvin value.

### Resolution and frame rate

- Allow the operator to choose a supported capture/stream resolution profile.
- Support at least the profiles required by the target production workflow, subject to device capability.
- Keep capture resolution, encoded resolution, and receiver resolution distinguishable.
- Allow frame-rate selection where supported.
- Explain when a profile is reduced because of encoder, thermal, bandwidth, or receiver limits.
- Never silently claim 4K or another profile when the transmitted stream is lower resolution.

### Zoom and framing

- Support physical lens selection separately from zoom.
- Support continuous optical, sensor, or digital zoom according to device capabilities.
- Clearly identify whether a zoom change is optical, sensor crop, or software crop.
- Preserve maximum useful detail when framing changes.
- Keep software pan/tilt and crop out of the critical encoded path unless the operator explicitly enables them.

### Control behavior

- Unsupported controls must be disabled or clearly marked, not appear to work silently.
- A control change must show pending, applied, or failed state.
- Camera controls must not block video delivery.
- Automatic exposure and manual exposure must have an explicit relationship.
- Any software crop must disclose its effect on effective detail.
- Every mandatory control needs a device-capability test and a real-device acceptance test.

### Mandatory camera acceptance checklist

For each supported device and camera lens:

- Select the lens and verify that the active physical camera changes.
- Enable focus peaking and verify that edges update in real time without increasing stream latency unacceptably.
- Change focus between auto, locked, and manual where supported.
- Change ISO and verify the applied value.
- Change shutter speed and verify the applied value.
- Change white balance and verify the applied mode/value.
- Change resolution and frame rate and verify the encoded stream metadata.
- Change zoom and verify whether the change is optical, sensor, or software.
- Disconnect and reconnect the receiver, then verify the selected settings remain coherent.

## 9. Operator interface

The initial operator surface should be small and readable:

- live viewfinder;
- connection and tally state;
- battery, thermal, and network warnings;
- lens and zoom controls;
- focus controls;
- exposure controls;
- white-balance controls;
- stream profile and quality state;
- connection details and diagnostics;
- start/stop streaming.

Avoid a large settings dashboard until the capture and transport behavior is stable.

## 10. Director and receiver experience

The first receiver target is OBS.

The director should be able to:

- identify each camera by a stable device name;
- see whether it is connected, streaming, stale, or disconnected;
- see current latency and stream quality;
- receive PROGRAM, PREVIEW, and IDLE tally states;
- send a simple talkback message or push-to-talk audio when that feature is enabled;
- recover from a camera reconnect without rebuilding the entire scene.

Receiver integration should avoid requiring the relay to proxy the video path on a local network.

## 11. Control plane

The control plane is separate from media transport and owns:

- device identity and pairing;
- discovery or explicit connection setup;
- camera settings commands;
- tally state;
- heartbeat and telemetry;
- intercom signaling/audio;
- authorization and session lifecycle.

The control plane must not be required to carry every video frame.

### Security baseline

- Do not assume an unauthenticated trusted LAN forever.
- Pair devices intentionally.
- Authenticate control commands.
- Avoid putting secrets in URLs.
- Define certificate and local-network behavior before internet support.
- Make the threat model visible in the product documentation.

## 12. Proposed technical shape

```text
Camera app
├── CameraSource
│   └── camera selection, capture, focus, exposure, white balance, zoom
├── VideoPipeline
│   ├── timestamping
│   ├── hardware encoder
│   └── quality/backpressure policy
├── MediaTransport
│   └── WebRTC first; receiver-specific adapters later
├── ControlClient
│   └── pairing, settings, tally, heartbeat, telemetry
├── OperatorUI
│   └── preview and camera controls
└── Diagnostics
    └── latency, bitrate, drops, thermal, reconnect history

Production side
├── Signaling/control service
├── Device registry and status
├── Tally integration
├── OBS integration
└── Optional director intercom
```

The boundaries are more important than the exact package names. The camera source should be testable without a network; the transport should be testable without a real camera; and the control plane should not own media encoding.

## 13. Development phases

### Phase 0 — Measurement harness

- Choose two or three representative Android devices.
- Define a repeatable glass-to-glass latency measurement.
- Record baseline results for the existing MJPEG prototype.
- Select the initial OBS/browser receiver path.

### Phase 1 — Media proof of concept

- Open the rear camera.
- Encode H.264 using the device hardware encoder.
- Send video over the selected WebRTC implementation.
- Receive it in the target OBS workflow.
- Display timestamps, bitrate, frame rate, drops, and latency.

Exit condition: the media path is measurable and reliable on target hardware.

### Phase 2 — Camera operator foundation

- Add camera selection and supported manual controls.
- Add local preview and connection state.
- Add reconnect and clean shutdown.
- Add basic device identity and pairing.

### Phase 3 — Production integration

- Add tally.
- Add device registry and director status.
- Add OBS source integration.
- Add diagnostics and operational logging.

### Phase 4 — Quality and resilience

- Add adaptive quality policy.
- Add thermal and battery behavior.
- Test Wi-Fi congestion, roaming, backgrounding, screen-off behavior, and process death.
- Add optional intercom.

### Phase 5 — Advanced features

- Face following.
- Focus peaking.
- Advanced overlays.
- Internet traversal.
- Multiple receivers or SFU support.

## 14. Acceptance test themes

### Latency

- Measure capture-to-receiver delay with a synchronized visual/audio test.
- Test favorable LAN, congested LAN, and reconnect scenarios.
- Record median and high-percentile results, not only the best sample.

### Quality

- Compare detail at fixed bitrate and fixed latency targets.
- Test motion, low light, high contrast, and fast camera movement.
- Record resolution, codec, bitrate, and frame rate with each sample.

### Reliability

- Stop and restart the receiver.
- Toggle Wi-Fi or move between access points.
- Background and foreground the camera app.
- Lock and unlock the phone.
- Run until thermal throttling or low battery conditions occur.

### Controls

- Verify supported and unsupported capabilities.
- Change settings while streaming.
- Confirm failures are surfaced to the operator.
- Confirm a bad setting cannot silently stop the stream.

### Operations

- Pair a new device.
- Identify multiple devices.
- Confirm tally transitions.
- Recover a disconnected camera.
- Verify control authorization.

## 15. Open decisions

- Confirm the final product name and check repository, domain, and trademark availability for `RelayCam`.
- Android-only first, or iOS support in the initial architecture?
- WebRTC native library and version?
- Local-only first, or internet connectivity from the beginning?
- OBS receiver mechanism: browser source, native plugin, WHIP/WHEP, or another adapter?
- H.264 only initially, or VP8/VP9/HEVC where supported?
- Required minimum Android version and supported device list?
- Is intercom required for the first usable release?
- Is background streaming required on all supported devices?
- What is the acceptable latency/quality tradeoff in poor Wi-Fi conditions?
- What is the pairing and authentication experience?
- What metrics are required for a production launch?

## 16. Initial repository principle

The new repository should start with a small, testable media proof rather than a complete clone of the existing app.

The existing ChurchCam code can be consulted for:

- camera-control behavior;
- tally vocabulary and state semantics;
- relay/admin lessons;
- crop/follow math;
- feature migration candidates.

It should not be copied wholesale into the new repository before the media architecture is validated.

## 17. Reference material

- [`docs/research/vdo-ninja-camera-pipeline.md`](./research/vdo-ninja-camera-pipeline.md)
- [`docs/research/old-app-foundation-audit.md`](./research/old-app-foundation-audit.md)
- [VDO.Ninja official repository](https://github.com/steveseguin/vdo.ninja)
- [WebRTC 1.0 specification](https://w3c.github.io/webrtc-pc/)
- [WebCodecs specification](https://w3c.github.io/webcodecs/)

---

## Notes for editing

Use this document to make product decisions, not to freeze implementation prematurely. When a decision becomes firm, move it into a short architecture decision record or a versioned technical specification. Keep targets that require measurement labeled as targets rather than promises.
