# Measuring tablet-to-OBS video latency

**Question.** Repeatable, no-special-equipment measurement of phone/tablet camera-to-laptop/OBS latency, using two dedicated Samsung Galaxy Tab A 8.0 (2019) SM-T295 tablets (Android 11), highest supported camera resolution, target that 99% of frames reach OBS in under 80 ms; fresh discovery per run, three runs per device.

## Findings

Software timestamps on the tablet and OBS statistics alone cannot prove end-to-end capture-to-OBS latency unless the two endpoints share a verified clock/timebase and the video frames retain traceable capture timestamps. Camera2's `SENSOR_TIMESTAMP` is start of exposure of the first sensor row. Android explicitly says timestamps are comparable with system time (including `elapsedRealtimeNanos`) only when `SENSOR_INFO_TIMESTAMP_SOURCE` is `REALTIME`; `UNKNOWN` timestamps are only comparable within that camera and cannot be accurately compared with other subsystem clocks. Therefore do not subtract host receive time from sensor timestamp on assumption alone. Even with REALTIME, validate host/device clock mapping and account for row readout, encoding, network, decode/render, and measurement instrumentation.

OBS View > Stats is useful for detecting rendering lag and output/network drops, but those are counts/ratios, not a per-frame capture-to-render latency histogram. Its “Missed Frames” counter describes OBS render-thread pacing. A passing OBS stats panel does not establish the 80 ms percentile requirement.

Best practical no-special-equipment method: record the live tablet feed in OBS while also filming a visible timing stimulus and the laptop display with a third camera/phone capable of high-frame-rate video. But only two tablets are specified, so a fully independent optical measurement can be done with one tablet showing a stopwatch/animated counter while the other streams it and the laptop display is captured by the same tablet only if another camera is available. Without that, use an on-screen frame counter/timing pattern in the tablet camera scene and correlate emitted/received frame IDs in logs; this measures software pipeline age only if timestamps share a validated clock. A more defensible accessible setup is to film a rapidly changing visual timer (e.g. laptop full-screen millisecond counter) with the streaming tablet and record the OBS preview/output plus the timer in the second tablet's high-frame-rate video; compare the displayed source time at the physical scene and OBS monitor in individual recorded frames. This avoids clock synchronization, but accuracy is bounded by both recording frame rate/exposure and display scanout; it is not suitable to distinguish sub-frame differences at 30/60 fps.

For a repeatable acceptance test, define the endpoint explicitly (first OBS-rendered frame containing the capture vs encoder/output delivery), use stable lighting and identical OBS profile/scene, record raw per-frame identifiers and timestamps if available, discard warm-up, and calculate empirical p99 (specify nearest-rank convention) across a long continuous sample for each discovery run. Three runs per tablet are repetitions, not enough to characterize rare tail behavior unless each run contains many thousands of frames. Report per-run p99 and worst observed value; never pool devices to hide a failing unit.

## Resolution and discovery

Do not assume a marketing resolution is the supported streaming resolution. Query Camera2 `SCALER_STREAM_CONFIGURATION_MAP` for the actual camera ID and output format/size combinations; the largest JPEG size is not necessarily a supported real-time YUV/PRIVATE stream configuration or sustainable at desired frame rate. Log camera ID, format, dimensions, frame rate, and stream combination selected on every fresh discovery attempt. Android documentation describes querying output sizes from the stream configuration map. Device-specific available modes must be measured on the actual SM-T295/Android 11 units; the model name alone does not establish a specific Camera2 mode or concurrent stream support.

## Suggested protocol

1. On each tablet, independently start a fresh camera discovery, record enumerated camera IDs, characteristics, timestamp source, and supported output sizes for the exact streaming format. Select the highest resolution that the actual streaming pipeline can configure and sustain; record failure/fallback rather than silently substituting.
2. Keep OS/app/OBS versions, network topology, bitrate, frame rate, lighting, laptop load, and OBS canvas/output settings fixed. Run three separate discovery-and-stream attempts per device, restarting the app/camera between attempts.
3. Capture a long sample per run. Prefer frame IDs plus source/host timestamps with verified clock conversion; otherwise use optical comparison and label its frame-quantized uncertainty. Track missing/duplicate IDs, received frames, OBS render lag and output drops separately.
4. Compute p99 end-to-end age only for a method with defensible common timing; report sample count, p99, max, loss/duplicates, resolution/FPS, and uncertainty. Treat unavailable common clock or coarse optical resolution as “not established,” not as proof of <80 ms.

## Sources

- Android Developers, [`CaptureResult.SENSOR_TIMESTAMP`](https://developer.android.com/reference/android/hardware/camera2/CaptureResult#SENSOR_TIMESTAMP): exposure-start semantics and timestamp comparability conditions.
- Android Developers, [`CameraCharacteristics.SENSOR_INFO_TIMESTAMP_SOURCE`](https://developer.android.com/reference/android/hardware/camera2/CameraCharacteristics#SENSOR_INFO_TIMESTAMP_SOURCE): `UNKNOWN` vs `REALTIME` clock bases.
- Android Developers, [Camera2 stream configuration / output-size querying](https://developer.android.com/media/camera/camera2/multiple-camera-streams-simultaneously): query output sizes through `SCALER_STREAM_CONFIGURATION_MAP` for the required format.
- OBS Project, [`obs-video.c`](https://github.com/obsproject/obs-studio/blob/master/libobs/obs-video.c): render-thread missed-frame accounting (`lagged_frames`).
- OBS Project, [`obs.h`](https://github.com/obsproject/obs-studio/blob/master/libobs/obs.h): raw video callbacks and frame-stat APIs; these provide OBS-side data, not source capture-to-render latency by themselves.

**Limitations.** No device-specific SM-T295 capture test or external high-speed camera was performed for this research. The optical method's resolution depends on available recording frame rate and display behavior. OBS statistics diagnose drops/lag but do not independently measure source-to-OBS latency. The 80 ms p99 claim requires frame-level timing with a validated shared timebase or an explicitly quantified optical method.
