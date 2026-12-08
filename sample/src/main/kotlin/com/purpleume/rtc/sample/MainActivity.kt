package com.purpleume.rtc.sample

import android.Manifest
import android.app.Activity
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.os.Build
import android.os.Bundle
import android.text.InputType
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import com.purpleume.rtc.AudioRoute
import com.purpleume.rtc.CameraFacing
import com.purpleume.rtc.ConnectOptions
import com.purpleume.rtc.LogLevel
import com.purpleume.rtc.ModerationState
import com.purpleume.rtc.PurpleumeException
import com.purpleume.rtc.PurpleumeRtc
import com.purpleume.rtc.RemoteTrackPublication
import com.purpleume.rtc.Room
import com.purpleume.rtc.RoomEvent
import com.purpleume.rtc.ScreenShare
import com.purpleume.rtc.TextureViewRenderer
import com.purpleume.rtc.TrackKind
import com.purpleume.rtc.TrackModerationState
import com.purpleume.rtc.TrackSource
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import org.webrtc.SurfaceViewRenderer

private const val REQUEST_PERMISSIONS = 1
private const val REQUEST_SCREEN = 2

/**
 * A minimal call screen: join with a token (or a token-server URL), local preview, remote
 * grid, camera switch, mute, screen share, moderation indicator and a stats line.
 * Plain framework views and no architecture on purpose: the SDK calls are the point.
 */
class MainActivity : Activity() {
    private val ui = MainScope()
    private var room: Room? = null

    private lateinit var tokenField: EditText
    private lateinit var urlField: EditText
    private lateinit var joinButton: Button
    private lateinit var status: TextView
    private lateinit var stats: TextView
    private lateinit var localView: SurfaceViewRenderer
    private lateinit var grid: LinearLayout

    /** One tile per remote video publication, keyed by track sid. */
    private val tiles = HashMap<String, Tile>()

    private class Tile(val container: FrameLayout, val renderer: TextureViewRenderer, val label: TextView)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(24, 24, 24, 24)
        }
        tokenField = EditText(this).apply {
            hint = "Connection token, or http(s) URL of your token server"
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
            maxLines = 2
        }
        urlField = EditText(this).apply {
            hint = "Server URL override (optional), e.g. ws://10.0.2.2:7880"
            inputType = InputType.TYPE_TEXT_VARIATION_URI
            maxLines = 1
        }
        joinButton = button("Join") { if (room == null) join() else leave() }
        val controls = LinearLayout(this).apply {
            addView(joinButton)
            addView(button("Flip") { act { val facing = it.localParticipant.switchCamera(); localView.setMirror(facing == CameraFacing.FRONT) } })
            addView(button("Mic") { act { r -> r.localParticipant.getPublication(TrackSource.MICROPHONE)?.let { r.localParticipant.setMuted(it, !it.muted) } } })
            addView(button("Cam") { act { r -> r.localParticipant.getPublication(TrackSource.CAMERA)?.let { r.localParticipant.setMuted(it, !it.muted) } } })
            addView(button("Share") { toggleScreenShare() })
            addView(button("Route") { cycleAudioRoute() })
        }
        status = TextView(this).apply { text = "Not connected" }
        stats = TextView(this).apply { text = "" }
        localView = SurfaceViewRenderer(this)
        grid = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }

        root.addView(tokenField)
        root.addView(urlField)
        root.addView(HorizontalScrollView(this).apply { addView(controls) })
        root.addView(status)
        root.addView(stats)
        root.addView(localView, LinearLayout.LayoutParams(360, 480))
        root.addView(HorizontalScrollView(this).apply { addView(grid) })
        // fitsSystemWindows: Android 15+ draws edge to edge, and the fields must not sit under the status bar.
        setContentView(ScrollView(this).apply { fitsSystemWindows = true; addView(root) })
        // For tests: adb shell am start -n com.purpleume.rtc.sample/.MainActivity --es token ... --es url ... --ez debug true
        // The extras only fill in the fields: nothing joins until the user taps Join, and plain
        // ws:// / http:// reach only a local server (res/xml/network_security_config.xml).
        intent.getStringExtra("token")?.let { tokenField.setText(it) }
        intent.getStringExtra("url")?.let { urlField.setText(it) }

        PurpleumeRtc.initRenderer(localView)
        localView.setMirror(true)
        requestMediaPermissions()
    }

    private fun button(label: String, onClick: () -> Unit) = Button(this).apply {
        text = label
        setOnClickListener { onClick() }
    }

    /** The SDK never asks for permissions: it fails with DEVICE_PERMISSION_DENIED. Asking is the app's job. */
    private fun requestMediaPermissions() {
        val wanted = mutableListOf(Manifest.permission.CAMERA, Manifest.permission.RECORD_AUDIO)
        if (Build.VERSION.SDK_INT >= 33) wanted.add(Manifest.permission.POST_NOTIFICATIONS)
        val missing = wanted.filter { checkSelfPermission(it) != PackageManager.PERMISSION_GRANTED }
        if (missing.isNotEmpty()) requestPermissions(missing.toTypedArray(), REQUEST_PERMISSIONS)
    }

    /** Run an SDK call on the current room and show its error code if it fails. */
    private fun act(block: suspend (Room) -> Unit) {
        val r = room ?: return
        ui.launch {
            try {
                block(r)
            } catch (e: PurpleumeException) {
                status.text = "Error: ${e.code.value}"
            }
        }
    }

    private suspend fun resolveToken(input: String): String {
        if (!input.startsWith("http://") && !input.startsWith("https://")) return input
        // A token server returns either the bare token or {"token": "..."}.
        return withContext(Dispatchers.IO) {
            OkHttpClient().newCall(Request.Builder().url(input).build()).execute().use { res ->
                val body = res.body?.string()?.trim().orEmpty()
                if (body.startsWith("{")) JSONObject(body).getString("token") else body
            }
        }
    }

    private fun join() {
        val input = tokenField.text.toString().trim()
        if (input.isEmpty()) return
        joinButton.isEnabled = false
        status.text = "Connecting..."
        ui.launch {
            try {
                val token = resolveToken(input)
                val options = ConnectOptions(
                    rtcUrl = urlField.text.toString().trim().ifEmpty { null },
                    logLevel = if (intent.getBooleanExtra("debug", false)) LogLevel.DEBUG else LogLevel.INFO,
                    getToken = if (input.startsWith("http")) ({ resolveToken(input) }) else null,
                )
                val r = Room.connect(this@MainActivity, token, options)
                room = r
                joinButton.text = "Leave"
                status.text = "Connected to ${r.name} (${r.region}) as ${r.localParticipant.identity}" +
                    // The project wanted this video moderated and it is not: the user must be told.
                    (r.localParticipant.unmoderatedReason?.let { " - video NOT moderated ($it)" } ?: "")
                ui.launch { r.events.collect { onEvent(r, it) } }
                ui.launch { showStats(r) }
                // Tracks that were already subscribed before the collector started.
                for (p in r.remoteParticipants.values) for (pub in p.publications.values) showRemote(pub)
                publishDefaults(r)
            } catch (e: PurpleumeException) {
                status.text = "Could not connect: ${e.code.value}" + (e.reason?.let { " ($it)" } ?: "")
            } catch (e: Exception) {
                status.text = "Could not get a token: ${e.javaClass.simpleName}"
            } finally {
                joinButton.isEnabled = true
            }
        }
    }

    private suspend fun publishDefaults(r: Room) {
        try {
            r.localParticipant.publishMicrophone()
            val camera = r.localParticipant.publishCamera()
            camera.track.attach(localView)
        } catch (e: PurpleumeException) {
            status.text = "Joined, but publishing failed: ${e.code.value}"
        }
    }

    private fun leave() {
        val r = room ?: return
        room = null
        ui.launch { r.disconnect() }
    }

    private fun onEvent(r: Room, event: RoomEvent) {
        when (event) {
            is RoomEvent.TrackSubscribed -> showRemote(event.publication)
            is RoomEvent.TrackUnsubscribed -> removeTile(event.publication.sid)
            is RoomEvent.TrackUnpublished -> removeTile(event.publication.sid)
            is RoomEvent.TrackMuted, is RoomEvent.TrackPaused, is RoomEvent.TrackResumed -> refreshLabels()
            is RoomEvent.Moderation -> {
                refreshLabels()
                if (event.participant.isLocal && event.state == ModerationState.FLAGGED) {
                    status.text = "Your video was flagged (${event.category?.value}, ${event.action?.value})"
                }
            }
            is RoomEvent.ModerationStatus -> {
                refreshLabels()
                status.text = if (event.available) {
                    "Moderation available" + (event.processedIn?.let { " (analysed in $it)" } ?: "")
                } else {
                    "Moderation unavailable (${event.failMode.value})"
                }
            }
            is RoomEvent.TrackModerationStatus -> {
                refreshLabels()
                if (event.participant.isLocal && event.moderation == TrackModerationState.UNAVAILABLE) {
                    status.text = "Your video is not being moderated (${event.reason ?: "unknown reason"}, fail mode ${event.failMode.value})"
                }
            }
            is RoomEvent.Reconnecting -> status.text = "Reconnecting (attempt ${event.attempt})..."
            is RoomEvent.Reconnected -> status.text = if (event.resumed) "Reconnected" else "Rejoined"
            is RoomEvent.Disconnected -> {
                status.text = "Disconnected: ${event.reason.value}" + (event.error?.let { " (${it.code.value})" } ?: "")
                if (room === r) room = null
                joinButton.text = "Join"
                stats.text = ""
                grid.removeAllViews()
                tiles.values.forEach { it.renderer.release() }
                tiles.clear()
                localView.clearImage()
            }
            else -> Unit
        }
    }

    private fun showRemote(pub: RemoteTrackPublication) {
        val track = pub.track ?: return
        if (track.kind != TrackKind.VIDEO || tiles.containsKey(pub.sid)) return
        // TextureViewRenderer: the renderer on which autoBlur shows a real blur (Android 12+).
        val renderer = TextureViewRenderer(this)
        val label = TextView(this).apply {
            setTextColor(Color.WHITE)
            setBackgroundColor(0x80000000.toInt())
        }
        val container = FrameLayout(this).apply {
            setBackgroundColor(Color.DKGRAY)
            addView(renderer, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
            addView(label, FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.BOTTOM))
        }
        grid.addView(container, LinearLayout.LayoutParams(480, 360).apply { marginEnd = 8 })
        tiles[pub.sid] = Tile(container, renderer, label)
        track.attach(renderer)
        refreshLabels()
    }

    private fun removeTile(sid: String) {
        val tile = tiles.remove(sid) ?: return
        grid.removeView(tile.container)
        tile.renderer.release()
    }

    /** The moderation indicator: shows what the SDK is doing to each tile and why. */
    private fun refreshLabels() {
        val r = room ?: return
        for (p in r.remoteParticipants.values) {
            for (pub in p.publications.values) {
                val tile = tiles[pub.sid] ?: continue
                val notes = ArrayList<String>()
                notes.add(p.identity + " / " + pub.source.value)
                if (pub.muted) notes.add("muted")
                if (pub.paused) notes.add("paused (poor connection)")
                if (pub.moderation == TrackModerationState.FLAGGED) notes.add("FLAGGED")
                if (pub.moderation == TrackModerationState.UNAVAILABLE) notes.add("not moderated")
                if (pub.moderation == TrackModerationState.PAUSED) notes.add("moderation paused")
                tile.label.text = notes.joinToString(" - ")
                tile.label.visibility = View.VISIBLE
            }
        }
    }

    private suspend fun showStats(r: Room) {
        while (ui.isActive && room === r) {
            try {
                val s = r.getStats()
                stats.text = "rtt ${s.rttMs ?: "-"} ms  loss ${s.packetLoss?.let { "%.1f%%".format(it * 100) } ?: "-"}  " +
                    "up ${s.bitrateUp / 1000} kbps  down ${s.bitrateDown / 1000} kbps  ${s.connectionType?.value ?: "-"}  " +
                    "audio ${r.audio?.route?.value ?: "-"}"
            } catch (_: PurpleumeException) {
                // Not connected right now (reconnecting).
            }
            delay(2000)
        }
    }

    private fun cycleAudioRoute() {
        val audio = room?.audio ?: return
        val routes = audio.availableRoutes.value.toList()
        val next = routes[(routes.indexOf(audio.route.value) + 1) % routes.size]
        audio.setRoute(next)
        status.text = "Audio route: $next" + if (next == AudioRoute.EARPIECE) " (hold the phone to your ear)" else ""
    }

    private fun toggleScreenShare() {
        val r = room ?: return
        if (r.localParticipant.getPublication(TrackSource.SCREEN) != null) {
            act { it.localParticipant.unpublish(TrackSource.SCREEN) }
        } else {
            // The consent dialog; its result goes to publishScreen in onActivityResult.
            @Suppress("DEPRECATION")
            startActivityForResult(ScreenShare.createPermissionIntent(this), REQUEST_SCREEN)
        }
    }

    @Deprecated("The sample avoids androidx; apps should use registerForActivityResult")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        @Suppress("DEPRECATION")
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == REQUEST_SCREEN && resultCode == RESULT_OK && data != null) {
            act { it.localParticipant.publishScreen(data) }
        }
    }

    @OptIn(kotlinx.coroutines.DelicateCoroutinesApi::class)
    override fun onDestroy() {
        val r = room
        room = null
        // disconnect() never throws and is quick; let it finish on its own scope.
        if (r != null) kotlinx.coroutines.GlobalScope.launch { r.disconnect() }
        ui.cancel()
        tiles.values.forEach { it.renderer.release() }
        localView.release()
        PurpleumeRtc.forgetRenderer(localView)
        super.onDestroy()
    }
}
