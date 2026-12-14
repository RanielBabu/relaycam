# RelayCam

**A low-latency remote camera platform for live production.**

RelayCam is a new project exploring how phones and other cameras can provide responsive, high-quality video to live-production tools while keeping camera controls, tally, and diagnostics reliable.

This repository currently contains the product and architecture research that will guide the first implementation. The media prototype will be built from a clean foundation rather than extending the original ChurchCam application.

## Working goals

- Low-latency, measurable live video
- Hardware-assisted video encoding where available
- WebRTC-oriented media transport
- Reliable camera and lens selection
- Focus peaking, focus, ISO, shutter, white balance, zoom, resolution, and frame-rate controls
- Explicit camera capability and applied-value reporting
- Separate media, control, tally, and intercom planes
- OBS-compatible receiving workflow
- Production-grade diagnostics and reconnect behavior

## Documents

- [Product brief draft](docs/product-brief-draft.md)
- [VDO.Ninja camera pipeline research](docs/research/vdo-ninja-camera-pipeline.md)
- [Detailed VDO.Ninja technical specification](docs/research/vdo-ninja-detailed-technical-spec.md)
- [Existing ChurchCam foundation audit](docs/research/old-app-foundation-audit.md)

## Status

Research and architecture definition. No application implementation has been copied into this repository yet.

## Name

`RelayCam` is the current project name. It is intended to sound credible as both a personal project and a portfolio/CV project while leaving room for a broader camera platform than a single church-production use case.
