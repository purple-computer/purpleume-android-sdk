# purpleUMe RTC SDK for Android

`com.purpleume:rtc` 0.1.0-beta.0. Kotlin, minSdk 24, [signaling protocol](https://purpleume.com/docs/protocol/) v1.
The public API mirrors the [Web SDK](https://github.com/purple-computer/purpleume-js-sdk): `Room`, `LocalParticipant`,
`RemoteParticipant`, `TrackPublication`, `Track`, the same events, error codes and disconnect
reasons. What differs is the Kotlin shape: `suspend` functions, `StateFlow` / `SharedFlow`, and
WebRTC renderers instead of media elements.

The first published version supports the region `global`: a token for `global` connects to
`wss://global.rtc.purpleume.com/rtc`.

> Status: beta. The API can change between beta versions.

> **Blur may appear as a black placeholder.** When moderation flags a track with action `blur`,
> only a `TextureViewRenderer` on Android 12+ (API 31) shows a real blur. Every
> `SurfaceViewRenderer`, and every renderer below API 31, shows opaque black instead until the
> flag clears. If your design needs the blurred look, attach video to `TextureViewRenderer` and
> expect black on older devices; if it needs artwork, draw your own from the `Moderation` event.
> Details under [Moderation](#moderation).

## Install

Add our Maven repository in `settings.gradle.kts`, next to `google()` and `mavenCentral()` (the
dependencies come from there):

```kotlin
dependencyResolutionManagement {
    repositories {
        google()
        mavenCentral()
        maven {
            url = uri("https://purpleume.com/maven")
            content { includeGroup("com.purpleume") }
        }
    }
}
```

Then in the module's `build.gradle.kts`:

```kotlin
dependencies {
    implementation("com.purpleume:rtc:0.1.0-beta.0")
}
```

Dependencies (all pinned): `io.github.webrtc-sdk:android:144.7559.15` (libwebrtc M144, the same
milestone as the iOS SDK), `kotlinx-coroutines` 1.9.0, OkHttp 4.12.0. JSON uses the platform's
`org.json`. The WebRTC native libraries add roughly 10-12 MB per ABI to an APK; ship ABI splits or
an app bundle.

### Verifying the files

Every file in the Maven repository has a PGP signature next to it (`.asc`). The signing key's
fingerprint is

```
D0A7 6591 2F9B 4098 BE44  17A7 7E53 167B 9DA3 5549
```

and the same is on [purpleume.com](https://purpleume.com/docs/android-sdk/#verify-the-files). Import
`https://purpleume.com/maven/KEYS`, check that `gpg` shows this fingerprint, then
`gpg --verify rtc-<version>.aar.asc rtc-<version>.aar`. With Gradle dependency verification, add
`<trusted-key id="D0A765912F9B4098BE4417A77E53167B9DA35549" group="com.purpleume"/>` to
`gradle/verification-metadata.xml`.

## Permissions

Merged from the SDK's manifest: `INTERNET`, `ACCESS_NETWORK_STATE`, `MODIFY_AUDIO_SETTINGS`,
`BLUETOOTH` (API 30 and below only), `FOREGROUND_SERVICE`, `FOREGROUND_SERVICE_MEDIA_PROJECTION`,
and the `ScreenCaptureService` declaration.

Declared and requested **by your app**:

| Permission | Needed for |
| --- | --- |
| `CAMERA` | `publishCamera` |
| `RECORD_AUDIO` | `publishMicrophone` |
| `POST_NOTIFICATIONS` (API 33+) | showing the screen-share / call notification (capture works without it) |

The SDK never shows a permission dialog. A `publish*` call without the runtime permission fails
with `PurpleumeException(code = DEVICE_PERMISSION_DENIED)`; request the permission and call again.

## Quickstart

```kotlin
val room = Room.connect(context, token)          // token from your server, never an API key

lifecycleScope.launch {
    room.events.collect { event ->
        when (event) {
            is RoomEvent.TrackSubscribed -> if (event.track.kind == TrackKind.VIDEO) event.track.attach(remoteRenderer)
            is RoomEvent.TrackUnsubscribed -> { /* the SDK already detached it */ }
            is RoomEvent.Moderation -> { /* flagged / cleared; autoBlur already hid the video */ }
            is RoomEvent.TrackModerationStatus -> { /* one track is not analysed, or is again */ }
            is RoomEvent.Disconnected -> showEnded(event.reason)
            else -> Unit                          // new events may appear in minor versions
        }
    }
}

val camera = room.localParticipant.publishCamera()       // needs CAMERA granted
room.localParticipant.publishMicrophone()                // needs RECORD_AUDIO granted
camera.track.attach(localRenderer)                       // self-view

room.localParticipant.switchCamera()
room.localParticipant.setMuted(TrackSource.MICROPHONE, true)
val stats = room.getStats()
room.disconnect()
```

- `Room.connect` is a `suspend` function; cancel the calling coroutine to abort it.
- `room.state` is a `StateFlow<RoomState>`; `room.events` is a `SharedFlow<RoomEvent>` without
  replay. Participants already in the room at connect time are in `room.remoteParticipants`, not
  in events; with `autoSubscribe` (default) their tracks arrive as `TrackSubscribed` events, so
  start collecting right after `connect` returns, and also walk `remoteParticipants` once.
- Every failure is a `PurpleumeException`; branch on `code` (`reason` refines it where the server
  says more, e.g. `FORBIDDEN` with `"moderation_unavailable_in_region"` on a refused connect).
  `else ->` branches are required: enums and events grow in minor versions.
- Where to connect is chosen from the token's `region` (`ConnectOptions.edge`, default
  `EdgeMode.AUTO`): normally the best edge node of the region, by round-trip time and load
  (`listRegions` + `/ping`). The cores (Fremont, Amsterdam) are a cover: the SDK connects to one
  directly only when no edge answers, and to the region's URL
  (`wss://{region}.rtc.purpleume.com/rtc?v=1`) when no core answers either. On an edge the room
  stays put when it moves between cores; a room connected to a core chooses again and joins as a
  new session when that connection is lost. `room.connectionInfo.via` says which (`EDGE`, `CORE`
  or `HOME`).
  `ConnectOptions(rtcUrl = "ws://10.0.2.2:8081")` overrides it for local development.
- `ConnectOptions(getToken = { fetchTokenFromMyServer() })` lets the SDK reconnect after the token
  expired, was rejected, or the server restarted.

### Rendering

`Track.attach` takes a `org.webrtc.SurfaceViewRenderer` or the SDK's `TextureViewRenderer`. The
SDK initialises the renderer with its shared EGL context (`PurpleumeRtc.eglContext`) on first
attach; call `renderer.release()` when the view is destroyed. Remote audio needs no attaching.
Read the video size from the frames (the renderer does): with simulcast it changes mid-stream.

### Reconnection

Handled by the SDK: `Reconnecting(attempt, delayMs)` per attempt, then `Reconnected(resumed)`.
`resumed = false` means the session was rebuilt (after a server restart, or when the resume
window lapsed): participant and track sids changed, local tracks were republished from the same
capture, subscriptions were restored, and the corresponding `TrackUnpublished` / `TrackPublished`
/ `TrackSubscribed` events were emitted. Renderers attached to local tracks keep rendering.
A change of the default network (Wi-Fi to cellular) triggers an ICE restart on its own.

After a resume (`resumed = true`) your own publications are brought in line with what the
server holds, with the events a live change would have made: `TrackMuted` when the server
muted or unmuted a track meanwhile, `TrackModerationStatus` when a track stopped being analysed
or is analysed again, and the cover of the preview follows (`block` and fail mode `closed`
black it out, `blur` blurs it). Your own mute always stands: when the server did not get it,
the SDK sends it again, and a reconnect never unmutes you.

### Limits

`RoomEvent.LimitExceeded.limit` and `PurpleumeException.limit` carry the identifier the server
names: `publish_tracks`, `subscribe_tracks` (a refused publish or subscribe),
`room_participants`, `project_participants` (a refused `Room.connect`, `LIMIT_EXCEEDED`),
`region_capacity` (`REGION_AT_CAPACITY`). Values the SDK does not know are passed on unchanged.
When the server names none, a refused publish or subscribe reports `publish_tracks` /
`subscribe_tracks`, a refused connect has `limit == null`, and a `LimitExceeded` not tied to a
call reports `"unknown"`.

### Simulcast and adaptive subscriptions

- `publishCamera` sends up to three layers (rids `q`, `h`, `f` at 1/4, 1/2 and full resolution).
  The number follows the shorter side of the capture, the same in every purpleUMe SDK: three from
  540 px, two (`h`, `f`) from 270 px, one encoding below that. The bitrate budget (at most
  `joined.limits.maxCameraBitrate`) is split 1 : 3 : 11, or 1 : 3 for two layers, and the parts
  add up to exactly the budget. `CameraOptions(simulcast = false)` sends one encoding. Screen
  shares are always one encoding. `publishTrack` simulcasts a camera track only with
  `PublishTrackOptions(simulcast = true)`.
- `RemoteTrackPublication.setQuality(VideoQuality.LOW | MEDIUM | HIGH | AUTO)` caps what you
  receive, without renegotiation. Use `LOW` for thumbnails.
- `RemoteTrackPublication.setPriority(n)`: when the downlink is short the server serves higher
  priorities first (screen shares always first). Give the visible or pinned tiles a higher value.
- `RemoteTrackPublication.paused` with `TrackPaused` / `TrackResumed`: the server stopped sending
  a video because the downlink cannot carry it. Show a placeholder.
- `TrackPublication.layers` lists the layers of a simulcast track, local or remote (`null` for a
  single encoding). The sizes are what the publisher intended until the server has measured them.

### Moderation

`Moderation` events fire for every participant's tracks, including your own. With
`ModerationOptions(autoBlur = true)` (default) a track flagged with action `blur` is hidden on
every renderer attached through `Track.attach`, and shown again when it clears.

**Blur may appear as a black placeholder.** What "hidden" looks like depends on the renderer and
the API level:

| Renderer | Android 12+ (API 31) | Below API 31 |
| --- | --- | --- |
| `TextureViewRenderer` | blurred with `RenderEffect` | black placeholder |
| `SurfaceViewRenderer` | black placeholder | black placeholder |

"Black placeholder" means the renderer stops receiving frames and is cleared to opaque black; put
your own "hidden" artwork behind or over it using the `Moderation` event. A `SurfaceView` draws
on a separate surface that a view effect cannot reach, and `RenderEffect` does not exist before
API 31, so use `TextureViewRenderer` where you want the blurred look and accept black elsewhere.
Sinks you add to `Track.mediaStreamTrack` yourself are not covered.

The same black placeholder, on every renderer and API level, is shown while the server withholds
a track, so that the renderer does not keep showing the last frame that arrived:

- a track flagged with action `block`;
- a track that is `UNAVAILABLE` (not analysed) while the fail mode is `CLOSED`: either
  moderation is down for the room (`ModerationStatus(available = false, failMode = CLOSED)`), or
  that one track cannot be analysed (`TrackModerationStatus(moderation = UNAVAILABLE, reason,
  failMode = CLOSED)`; reasons such as `"project_concurrency"`, treat unknown ones as opaque).

It looks the same as the blur fallback: tell the cases apart from the events and
`publication.moderation`. The placeholder goes when the track is analysed again.

`ModerationOptions(autoBlur = false)` turns off **only the blur** for action `blur` (render those
tracks yourself from the events). The placeholder for a withheld track is always applied, to
remote renderers and to your own preview alike, whatever `autoBlur` says.

Also on `Room` and `LocalParticipant`:

- `room.moderationStatus.processedIn`: the region analysing the frames right now. A
  `ModerationStatus` event with `available = true` and a new `processedIn` is a fail-over to
  another region, not a recovery.
- `room.localParticipant.videoModerated`: whether your video is being analysed right now.
- `room.localParticipant.unmoderatedReason`: set (`"remote_not_allowed"`, `"region_none"`) when
  your project asked for your video to be moderated and it is not. Check it after connecting.

### Audio routing

While connected the room drives an `AudioRouter` (`room.audio`): `MODE_IN_COMMUNICATION`, audio
focus for voice communication, and this route order: the route you chose with
`room.audio.setRoute(...)`; else a Bluetooth headset; else a wired headset; else the default,
which is the **speaker** (`AudioOptions(defaultRoute = AudioRoute.EARPIECE)` for phone-call
behaviour). Everything is restored on disconnect. `AudioOptions(manageAudio = false)` leaves the
audio session to you.

### Background behaviour

Without anything else, when no activity of your app is visible the SDK pauses camera capture
(Android stops background camera access anyway) and resumes it when you return; the connection
is kept as long as the OS keeps the process running, and is re-established by the normal
reconnection logic otherwise.

To keep a call alive in the background, opt in to `RoomForegroundService`: declare it in your
manifest (snippet in its KDoc: service entry plus the `FOREGROUND_SERVICE_*` permissions), then

```kotlin
RoomForegroundService.start(context, myOngoingCallNotification)   // while the activity is visible
// ...
RoomForegroundService.stop(context)                               // when the call ends
```

While it runs, camera capture continues in the background.

## Screen share setup

Nothing to add to your manifest: the SDK declares `ScreenCaptureService`
(`foregroundServiceType="mediaProjection"`) and its permissions, starts it when sharing begins and
stops it when the screen track is unpublished.

```kotlin
private val screenConsent = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
    val data = result.data
    if (result.resultCode == Activity.RESULT_OK && data != null) {
        lifecycleScope.launch { room.localParticipant.publishScreen(data) }
    }
}

fun startSharing() = screenConsent.launch(ScreenShare.createPermissionIntent(this))
fun stopSharing() = lifecycleScope.launch { room.localParticipant.unpublish(TrackSource.SCREEN) }
```

- The consent result is single-use (Android 14+): ask again for every share.
- Call `publishScreen` while your activity is in the foreground; the service cannot start from
  the background.
- When the user stops sharing from the system UI (or, on Android 15, locks the device) the SDK
  unpublishes the track and emits `TrackUnpublished`.
- `ScreenOptions(notification = ...)` replaces the default notification. Request
  `POST_NOTIFICATIONS` on Android 13+ if you want it to be visible.
- The token must allow the `screen` source. Screen audio is not captured in this version.

## ProGuard / R8

Nothing to configure: the AAR carries consumer rules (`consumer-rules.pro`) that keep
`org.webrtc.**` and `org.jni_zero.**` (called from native code by name), the two services and `TextureViewRenderer`'s
XML constructor. The sample's minified release build is part of the SDK's own verification.

## Logging

`ConnectOptions(logLevel = LogLevel.DEBUG)` prints to Logcat under the tag `purpleume`.
Connection tokens, resume tokens, SDP and TURN credentials are redacted before anything is
printed, at every level.

## Regions and RTT

```kotlin
val regions = listRegions()
val rtt = measureRtt("global")            // or measureRtt(regions.first())
```

Both work without a token and without a `Room`.

## Differences from the Web SDK

| Web | Android |
| --- | --- |
| `Room.connect(token, options)` | `Room.connect(context, token, options)` |
| `room.on(event, listener)` | `room.events.collect { }` (sealed `RoomEvent`) |
| `options.signal` (AbortSignal) | coroutine cancellation |
| `reconnect: false` | `reconnect = null` |
| `track.attach(element)` | `track.attach(SurfaceViewRenderer \| TextureViewRenderer)` |
| `publishScreen()` (browser picker) | `publishScreen(consentResultIntent)` |
| `unsupported_browser` | same code (`UNSUPPORTED_BROWSER`), kept for parity |
| event `connectionQuality` | `RoomEvent.ConnectionQualityChanged` |
| `PurpleumeError` | `PurpleumeException` (same members: `code`, `retryable`, `retryAfterMs`, `reason`) |
| `setQuality` / `setPriority` return at once | `suspend` functions |
| blur and placeholder are CSS filters | blur is a `RenderEffect` or a black placeholder (see Moderation) |
| `playbackBlocked`, `resumePlayback`, `trackRestarted`, `trackEnded`, `devicesChanged`, `autoPrioritizeVisible` | not applicable (no autoplay policy; capture pauses and resumes with the app) |
| — | `switchCamera()`, `room.audio`, `RoomForegroundService` |

## Cross-platform API map

The SDKs use the same names for the same things; where the platforms force a difference it is
listed here. Web names are the reference.

| | Web (`@purpleume/rtc`) | Android (`com.purpleume:rtc`) |
| --- | --- | --- |
| Connect | `Room.connect(token, options)` | `Room.connect(context, token, options)` (suspend) |
| Events | `room.on('trackSubscribed', fn)` | `room.events.collect { }`, sealed `RoomEvent.TrackSubscribed` (same names, capitalised) |
| Publish camera | `localParticipant.publishCamera(options)` | `localParticipant.publishCamera(CameraOptions)` |
| Publish microphone | `localParticipant.publishMicrophone(options)` | `localParticipant.publishMicrophone(MicrophoneOptions)` |
| Publish screen | `localParticipant.publishScreen(options)` (browser picker) | `localParticipant.publishScreen(consentIntent, ScreenOptions)` |
| Unpublish, mute | `unpublish(pub \| source)`, `setMuted(pub \| source, muted)` | the same |
| Subscribe | `publication.subscribe()` / `unsubscribe()`; option `autoSubscribe`; events `trackSubscribed` / `trackUnsubscribed` | the same; `RoomEvent.TrackSubscribed` / `TrackUnsubscribed` |
| setQuality | `publication.setQuality('low' \| 'medium' \| 'high' \| 'auto')`, `publication.quality` | `publication.setQuality(VideoQuality.LOW)` (suspend), `publication.quality` |
| setPriority | `publication.setPriority(n)`, `publication.priority` | `publication.setPriority(n)` (suspend), `publication.priority` |
| Paused | `publication.paused`; events `trackPaused` / `trackResumed` `{participant, publication, reason}` | `publication.paused`; `RoomEvent.TrackPaused` / `TrackResumed(participant, publication, reason)` |
| Layers | `publication.layers`: `TrackLayer[] \| undefined` (`{rid, width?, height?}`), local and remote | `publication.layers`: `List<TrackLayer>?`, local and remote |
| Moderation events | `moderation`, `moderationStatus`, `trackModerationStatus` | `RoomEvent.Moderation`, `ModerationStatus`, `TrackModerationStatus` |
| Moderation state | `room.moderationStatus` (`available`, `failMode`, `processedIn`), `localParticipant.videoModerated`, `localParticipant.unmoderatedReason`, `publication.moderation`; option `moderation.autoBlur` (the blur only: the placeholder for withheld video is always applied) | the same names; `ModerationOptions(autoBlur)`, the same rule |
| Errors | `PurpleumeError`: `code`, `retryable`, `retryAfterMs`, `reason`, `limit` | `PurpleumeException`: `code`, `retryable`, `retryAfterMs`, `reason`, `limit` |
| Limits | event `limitExceeded` `{limit, message}`; `PurpleumeError.limit` on the refused call (`publish_tracks`, `subscribe_tracks`, `room_participants`, `project_participants`, `region_capacity`, or a value the SDK does not know) | `RoomEvent.LimitExceeded(limit, message)`; `PurpleumeException.limit` |
| Rendering | `track.attach()` / `attach(element)` / `detach()`, `track.attachedElements` | `track.attach(SurfaceViewRenderer \| TextureViewRenderer)` / `detach()`, `track.attachedRenderers` |
| Playback and lifecycle helpers | `room.resumePlayback()`, `room.playbackBlockedElements`, events `playbackBlocked`, `trackRestarted`, `trackEnded`, `devicesChanged`; `room.autoPrioritizeVisible()` | `room.audio` (`AudioRouter`), `RoomForegroundService`, `localParticipant.switchCamera()`; camera capture pauses in the background by itself |
| Reconnection | events `reconnecting`, `reconnected`, `disconnected`; option `reconnect` (`false` to disable) | `RoomEvent.Reconnecting`, `Reconnected`, `Disconnected`; `reconnect` (`null` to disable) |
| Own tracks after a resume | no new API: `trackMuted` and `trackModerationStatus` fire for your own publications, `publication.muted` / `publication.moderation` and the preview's blur or blackout follow | the same: `RoomEvent.TrackMuted`, `TrackModerationStatus` |
| Stats | `room.getStats()`; event `connectionQuality` | `room.getStats()`; `RoomEvent.ConnectionQualityChanged` |
| measureRtt | `measureRtt(region \| { pingUrl })`, `listRegions()` | `measureRtt(region \| RegionInfo)`, `listRegions()` |

The [iOS SDK](https://github.com/purple-computer/purpleume-ios-sdk) follows the same names in Swift
spelling (`RoomEvent.limitExceeded(limit:message:)`, `PurpleumeError.limit`, ...); its README lists them.

The behaviour behind these names is fixed by the [protocol](https://purpleume.com/docs/protocol/) and is the same on
every platform: the number of simulcast layers by capture size (one below 270 px on the shorter
side, two (`h`, `f`) below 540 px, three (`q`, `h`, `f`) from there), the bitrate split
(1 : 3 : 11, or 1 : 3), the announced layer sizes, when `subscriptionQuality` may be sent, the
reconnect backoff (300 ms, factor 2, 5 s cap, full jitter, 10 attempts), what is shown while
a track is flagged or not analysed, how the state of your own tracks is taken from a resumed
`joined`, and which limit identifiers are reported.

## Building from source

```
gradlew :rtc:testDebugUnitTest      # JVM unit tests, no device
gradlew :rtc:assembleRelease        # rtc/build/outputs/aar/rtc-release.aar
gradlew :rtc:lintRelease
gradlew :sample:assembleDebug
```

Needs a JDK 17+ in `JAVA_HOME` and `sdk.dir` in `local.properties` (git-ignored).

## License

Apache License 2.0 (`Apache-2.0`). Copyright 2026 Purple Computer, Inc. See [`LICENSE`](LICENSE) and [`NOTICE`](NOTICE).
The AAR (in `classes.jar`) and the sources jar carry both files as `META-INF/com.purpleume.rtc/LICENSE` and
`META-INF/com.purpleume.rtc/NOTICE`; the POM names the licence and Purple Computer, Inc.
Copyright 2026 Purple Computer, Inc.
