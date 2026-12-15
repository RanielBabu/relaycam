# Android 11 minimum and device support matrix

Relaycam's MVP supports Android 11 (API 30) and later. Initial agentic testing uses two project-dedicated Samsung Galaxy Tab A 8.0 (2019) devices (SM-T295, Android 11, build RP1A.200720.012 / T295XXS6CWG2). Their testing window is ongoing, with no planned end date. At discovery, both were connected to the same local Wi-Fi subnet (192.168.1.0/24). These are two units of one model, not a representative phone matrix. A camera control unavailable on a device must be presented as unavailable rather than treated as a device-acceptance failure. Phone emulators are included for layout and interaction testing only; real devices remain the evidence for physical lenses and camera-control support.

## Physical test record

| Device | Model / Android / build | App build | Camera and stream result |
| --- | --- | --- | --- |
| Tablet A | Samsung SM-T295 / Android 11 / RP1A.200720.012.T295XXS6CWG2 | RelayCam 0.1.0, integration commit `b3208dc` | Camera permission granted. Physical-camera frames decoded in Studio, the `/obs` receiver page, and the OBS desktop Browser Source `RelayCam Tablet A`; observed 180×320. The image was very dark, so useful scene content is not established. Stopping this feed showed Offline in Studio and the offline overlay in `/obs`. |
| Tablet B | Samsung SM-T295 / Android 11 / RP1A.200720.012.T295XXS6CWG2 | RelayCam 0.1.0, integration commit `b3208dc` | Camera permission granted and live preview visible. Physical-camera frames decoded in Studio, the `/obs` receiver page, and the OBS desktop Browser Source `RelayCam Tablet B`; observed 180×320 and later 360×640. In a concurrent run, its video continued after Tablet A was stopped. |

Both APKs were built with the repository's Gradle 8.11.1 wrapper, JDK 17, and Android SDK 35, then installed on the tablets. Studio and the purpose-built `/obs` receiver page were exercised concurrently over the local network. OBS desktop was tested by creating a separate `RelayCam Physical Test` scene with one Browser Source per tablet and verifying decoded frames from both. These temporary test sources were added without changing the pre-existing scene or source. Camera-control results, latency, frame-rate stability, and the formal per-device latency gate remain untested; this app version does not yet implement remote camera controls.
