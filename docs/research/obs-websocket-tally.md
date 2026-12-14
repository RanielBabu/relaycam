# OBS WebSocket tally research (issue #6)

**Research date:** 2026-11-28
**Question:** What OBS WebSocket exposes for PROGRAM/PREVIEW/IDLE tally, synchronization, authentication, and recovery. This records API facts only; it does not select an application architecture.

## Findings

### Per-source program and preview state

OBS WebSocket v5 has `GetSourceActive`, compatible with inputs and scenes. Its response is `videoActive` (“whether the source is showing in Program”) and `videoShowing` (“whether the source is showing in the UI (Preview, Projector, Properties)”). This is **not** a pair of dedicated, mutually-exclusive PROGRAM/PREVIEW booleans: `videoShowing` includes more than Preview and may be true alongside `videoActive`. Do not interpret it alone as “in Preview.” [Protocol: GetSourceActive](https://github.com/obsproject/obs-websocket/blob/master/docs/generated/protocol.md#getsourceactive)

The API separately supplies the current Program scene (`GetCurrentProgramScene`) and current Preview scene (`GetCurrentPreviewScene`, where supported by the active studio-mode setup). Their change events are `CurrentProgramSceneChanged` and `CurrentPreviewSceneChanged`. Scene-item membership/enabled state can be queried using `GetSceneItemList`; changes to an item's enable state emit `SceneItemEnableStateChanged`. These are scene-level facts from which a client may reason about a particular source's membership, but the API does not name a single “source tally” request that returns exclusive PROGRAM/PREVIEW/IDLE. [Protocol: scene requests](https://github.com/obsproject/obs-websocket/blob/master/docs/generated/protocol.md#getcurrentprogramscene), [GetCurrentPreviewScene](https://github.com/obsproject/obs-websocket/blob/master/docs/generated/protocol.md#getcurrentpreviewscene), [GetSceneItemList](https://github.com/obsproject/obs-websocket/blob/master/docs/generated/protocol.md#getsceneitemlist), [events](https://github.com/obsproject/obs-websocket/blob/master/docs/generated/protocol.md#eventsubsciption)

### Events and initial synchronization

The protocol is event-driven after identification. `Identify` can specify `eventSubscriptions`; subscribed events arrive as `Event` messages. There is no protocol-defined automatic full-state snapshot delivered as part of identification. Current state is obtained with explicit requests such as current scene and scene-item/source queries. Therefore a client needing initial state must request it; event subscriptions alone are not a snapshot. [Protocol: Identify](https://github.com/obsproject/obs-websocket/blob/master/docs/generated/protocol.md#identify-opcode-1), [Event](https://github.com/obsproject/obs-websocket/blob/master/docs/generated/protocol.md#event-opcode-5)

Relevant notifications include program/preview scene changes and scene-item enable changes. `InputActiveStateChanged` is marked high-volume and is disabled unless the corresponding subscription bit is requested; it reports input active-state changes, not an all-purpose program/preview classification. [Protocol event definitions](https://github.com/obsproject/obs-websocket/blob/master/docs/generated/protocol.md#events)

### Authentication

Authentication is optional at the protocol level; when OBS requires it, `Hello` contains a salt and challenge and the client includes the derived authentication string in `Identify`. The documented derivation uses SHA-256 and Base64; the password itself is not sent as the authentication field. OBS also documents enabling/disabling authentication and configuring the server in its official setup guide. [Protocol: authentication](https://github.com/obsproject/obs-websocket/blob/master/docs/generated/protocol.md#authentication), [OBS setup guide](https://obsproject.com/kb/obs-websocket-connection-guide)

### Reconnect and recovery

A WebSocket connection that drops is no longer an identified session. The protocol has `Reidentify` to change subscriptions after identification, but it is not a reconnect or state-replay mechanism. A newly established connection goes through `Hello`/`Identify` again and must resubscribe; because no full snapshot is pushed automatically, the client needs fresh state requests after reconnect to re-establish a current view. OBS events describe transitions and do not constitute a durable event log. The protocol also exposes request failures/status codes; callers should treat failed requests and transport loss as unavailable/unknown state rather than assuming the last observed tally remains current. [Protocol connection flow and Reidentify](https://github.com/obsproject/obs-websocket/blob/master/docs/generated/protocol.md#connection-flow), [RequestStatus](https://github.com/obsproject/obs-websocket/blob/master/docs/generated/protocol.md#requeststatus)

## Source references

- OBS Project, [obs-websocket protocol documentation](https://github.com/obsproject/obs-websocket/blob/master/docs/generated/protocol.md) (official repository; generated protocol reference).
- OBS Project, [OBS WebSocket connection guide](https://obsproject.com/kb/obs-websocket-connection-guide).
- Issue context: [RelayCam #6](https://github.com/RanielBabu/relaycam/issues/6).

**Scope note:** This report does not settle how RelayCam maps scene membership, visibility, nested scenes, studio mode, or OBS versions into its product's three labels. Those semantics require a product decision and, for edge cases, validation against supported OBS versions.
