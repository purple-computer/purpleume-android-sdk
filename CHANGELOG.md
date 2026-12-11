# Changelog

The website's changelog (https://purpleume.com/docs/changelog/) lists the changes that need action.

## 0.1.0-beta.5 (2026-12-11)

- A publish or a subscribe that times out says in the error where it stood: whether an offer
  carried the track, and how long the exchange with the server has been at which step. The code
  stays `timeout`.

## 0.1.0-beta.4 (2026-12-11)

- When the signaling connection never opens, the error names the host and says that a proxy, a
  firewall or a VPN may be blocking WebSocket connections, with the address of the network test
  (https://purpleume.com/network-test/). The code stays `connection_failed`.
- Messages: a message sent while the message connection is still being opened waits until it is
  ready.

## 0.1.0-beta.3 (2026-12-08)

- Paused moderation: while the account's moderation is paused (the Free plan's monthly limit, or a
  sign-up under review), the moderation event has the state `paused`, with a `reason` and, for the
  monthly limit, when it resumes; `resumed` when video is analysed again. A track's moderation is
  `paused` meanwhile. Earlier versions ignore these states.
- A track that the project's moderation settings stop moderating gets the moderation state `off`,
  and its blur or placeholder goes.
- Your own mute and the server's are kept apart, with `mutedByServer` and `mutedByPublisher` on
  your publications. While the server mutes a track, unmuting it fails at once with `forbidden`;
  when the server lifts its mute, a track you muted yourself stays muted.
- After the server removes you, a connection that breaks no longer leads to a rejoin; the room ends
  with the reason the server gave. A room closed because the account reached its spending limit
  ends with the reason `spending_limit`.
- A region list fetched over HTTPS leads only to `wss://` nodes.
- When one location has several edge nodes, every participant of a room joins the same one of
  them, chosen from the room name. The region list gives each edge's location in `pop`.
- A second `publishCamera`, `publishMicrophone` or `publishScreen` for the same source while the
  first is still running fails with `invalid_request`, as in the iOS SDK.
- Events between the connect and the first collector of `room.events` are no longer lost.

## 0.1.0-beta.2 (2026-12-07)

- Messages: small text messages between the participants of a room, with
  `ConnectOptions(messages = true)`, `room.sendMessage()`, `room.messages` and
  `room.messagesState`. Sending needs the token grant `message`.
- Adaptive stream, as in the Web SDK: `room.autoPrioritizeVisible(AdaptiveStreamOptions())`, or
  `ConnectOptions(adaptiveStream = AdaptiveStreamOptions())`.
- A screen larger than the room allows (its `maxResolution`) is scaled down before it is sent,
  keeping its aspect ratio, instead of not being forwarded.
- When the server removes you, `RoomEvent.Disconnected.error` carries the reason (`kicked`,
  `banned`, `moderation`, `account_suspended`, `free_allowance_exhausted`) and the server's
  message.
- Why another participant left (`RoomEvent.ParticipantLeft.reason`), the id of a moderation
  incident (`RoomEvent.Moderation.incidentId`) and the limits of the session (`room.limits`) are
  available.
- In an audio-only room, publishing video is refused at once with `forbidden`, before the camera
  is opened.
- An error code that this SDK version does not know is kept as `PurpleumeException.serverCode`.
- The default reconnection keeps trying, as in the Web SDK, until the resume window
  (`resumeWindowMs`) plus 60 seconds has passed, instead of ending with `reconnect_failed` after
  10 attempts.
- The option and event types are regular classes, so that later versions can add fields without
  breaking your build. Options keep their constructors with default values; `newBuilder()`
  replaces `copy()`. Values compare as before.

## 0.1.0-beta.1 (2026-12-04)

- A participant who gives up while connecting or reconnecting no longer stays visible to the
  others for up to 60 seconds.

## 0.1.0-beta.0 (2026-12-04)

- First public release.
- Join a purpleUMe room from an Android app (Kotlin, minSdk 24): publish the camera, the
  microphone and the screen, and subscribe to everyone else. The API mirrors the Web SDK.
