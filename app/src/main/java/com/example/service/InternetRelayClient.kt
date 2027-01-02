package com.example.service

import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.max
import kotlin.math.min
import kotlin.random.Random
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString.Companion.toByteString
import org.json.JSONObject

enum class RelayConnectionStatus {
  DISCONNECTED,
  CONNECTING,
  CONNECTED,
  ERROR,
}

data class InternetRelayState(
  val enabled: Boolean = false,
  val status: RelayConnectionStatus = RelayConnectionStatus.DISCONNECTED,
  val relayBaseUrl: String = "",
  val roomId: String = "",
  val publicViewUrl: String = "",
  val viewerCount: Int = 0,
  val errorMessage: String? = null,
  // Who currently owns remote control: "muse" (viewer commands allowed) or
  // "mala" (takeover: Mala is driving the phone himself, viewer commands
  // must be ignored). Relay is authoritative and broadcasts control_state;
  // this mirrors the last value it sent. Added with a default so existing
  // constructors/usages elsewhere keep compiling unchanged.
  val controlOwner: String = "muse", // == OWNER_MUSE below
) {
  companion object {
    const val OWNER_MUSE = "muse"
    const val OWNER_MALA = "mala"
  }
}

/**
 * Encoding profile the capture side should use right now, derived from the
 * measured relay RTT and the OkHttp send-queue depth. See
 * [InternetRelayClient.adaptiveProfile] for the tiers.
 */
data class AdaptiveEncodeProfile(
  val frameIntervalMs: Long,
  val jpegQuality: Int,
  val encodeScale: Float,
)

class InternetRelayClient(
  private val onStateChanged: (InternetRelayState) -> Unit,
  private val onRemoteInputLog: (String) -> Unit,
  private val onFrameRequested: () -> Unit,
) {
  private val client =
    OkHttpClient.Builder()
      .connectTimeout(25, TimeUnit.SECONDS)
      .readTimeout(0, TimeUnit.SECONDS)
      // Protocol-level keepalive; the app-level ping/pong below (every 2 s)
      // is what measures RTT for the adaptive profile.
      .pingInterval(10, TimeUnit.SECONDS)
      .build()

  private val mainHandler = Handler(Looper.getMainLooper())
  private val active = AtomicBoolean(false)

  @Volatile private var currentSocket: WebSocket? = null
  // Separate priority command channel: tap/text/ack/ping never queue
  // behind video frames on the main socket.
  @Volatile private var controlSocket: WebSocket? = null
  @Volatile private var onKeyframeRequested: (() -> Unit)? = null
  fun setKeyframeRequestHandler(h: () -> Unit) { onKeyframeRequested = h }
  @Volatile private var onDeviceStateProvider: (() -> Pair<Boolean, Boolean>)? = null
  fun setDeviceStateProvider(p: () -> Pair<Boolean, Boolean>) { onDeviceStateProvider = p }
  @Volatile private var onWakeRequested: (() -> Boolean)? = null
  fun setWakeRequestHandler(h: () -> Boolean) { onWakeRequested = h }
  @Volatile private var currentBaseUrl: String = ""
  @Volatile private var currentRoomId: String = ""
  @Volatile private var deviceWidth: Int = 1080
  @Volatile private var deviceHeight: Int = 2400
  @Volatile private var currentState = InternetRelayState()

  // Guards socket replacement so a callback from a replaced/closed socket
  // can never change state or schedule a reconnect. Every openSocket() /
  // disconnect() / terminal callback bumps the generation; listeners capture
  // the generation they were created with and ignore themselves once stale.
  private val socketLock = Any()
  private val socketGeneration = AtomicInteger(0)

  // Exponential-backoff reconnect state (1 s doubling to a 15 s cap, plus
  // 0-500 ms jitter). Reset on successful open and on manual configure /
  // disconnect, so a fresh user action never inherits a long delay.
  private val reconnectAttempt = AtomicInteger(0)
  private val reconnectGeneration = AtomicInteger(0)

  // RTT to the relay in ms (EMA of ping/pong samples), -1 = not measured yet.
  @Volatile private var rttMs: Long = -1L
  private val pingLoopGeneration = AtomicInteger(0)

  // Takeover state. Deliberately NOT reset on reconnect: the relay re-sends
  // control_state after a host reconnect, and until it does, keeping the
  // last known owner is the safe side (if Mala had taken over, we must not
  // briefly accept viewer commands again). It is reset to "muse" only on an
  // explicit user-driven disconnect()/disable via configure().
  @Volatile private var controlOwner: String = InternetRelayState.OWNER_MUSE
  @Volatile private var lastBlockedCommandLogMs: Long = 0L

  // Pending delayed taps (see handleServerMessage "tap"). Guarded by tapLock;
  // runnables execute on the main handler.
  private val tapLock = Any()
  private val pendingTaps = ArrayDeque<Runnable>()
  // All scheduled command runnables (batch steps, delayed text) so takeover
  // or disconnect cancels everything queued, not just taps.
  private val scheduledCommands =
    java.util.Collections.synchronizedSet(mutableSetOf<Runnable>())
  // Sharp-on-demand window: light frames by default, one sharp burst when
  // the viewer asks (frame_quality) to read small text.
  @Volatile private var sharpUntilMs: Long = 0L

  /** Last measured relay RTT in ms (EMA-smoothed), or -1 if unknown yet. */
  val currentRttMs: Long
    get() = rttMs

  /** "muse" or "mala" — mirrors the relay's last control_state broadcast. */
  val currentControlOwner: String
    get() = controlOwner

  /**
   * Adaptive encode profile from RTT + send-queue depth.
   *
   * Tiers (frame interval / JPEG quality / downscale before encode):
   *  - RTT < 150 ms: 33 ms (~30 FPS) / q65 / 1.0  — good link, sharp + smooth
   *  - RTT < 300 ms: 50 ms (~20 FPS) / q58 / 1.0
   *  - RTT < 600 ms: 80 ms (~12 FPS) / q50 / 0.85 — shrink frames to cut lag
   *  - otherwise:   125 ms (~8 FPS)  / q42 / 0.7  — bad link, stay responsive
   *
   * No RTT measured yet (just connected) defaults to the second tier.
   * A backed-up send queue downgrades further (+1 tier over ~48 KB queued,
   * +2 over ~96 KB): queue depth is the earliest sign the uplink cannot
   * drain frames as fast as we produce them, even before RTT reacts.
   * (Latest-frame dropping in sendFrame caps the queue, so these thresholds
   * are intentionally small.)
   */
  fun adaptiveProfile(): AdaptiveEncodeProfile {
    if (SystemClock.elapsedRealtime() < sharpUntilMs) return SHARP_PROFILE
    val rtt = rttMs
    var tier =
      when {
        rtt < 0L -> 1 // unknown yet: middle tier
        rtt < 150L -> 0
        rtt < 300L -> 1
        rtt < 600L -> 2
        else -> 3
      }
    val queued = currentSocket?.queueSize() ?: 0L
    tier +=
      when {
        queued > 96_000L -> 2
        queued > 48_000L -> 1
        else -> 0
      }
    return PROFILE_TIERS[min(tier, PROFILE_TIERS.lastIndex)]
  }

  fun configure(enabled: Boolean, baseUrl: String, roomId: String, width: Int, height: Int) {
    deviceWidth = width
    deviceHeight = height
    val cleanBase = normalizeHttpBase(baseUrl)
    val cleanRoom = roomId.trim()

    if (!enabled || cleanBase.isBlank() || cleanRoom.isBlank()) {
      disconnect(
        relayBaseUrl = cleanBase,
        roomId = cleanRoom,
        error =
          if (enabled && cleanBase.isBlank()) "Enter your Relay Server URL to enable Internet mode"
          else null,
      )
      return
    }

    if (
      active.get() &&
        cleanBase == currentBaseUrl &&
        cleanRoom == currentRoomId &&
        (currentState.status == RelayConnectionStatus.CONNECTED ||
          currentState.status == RelayConnectionStatus.CONNECTING)
    ) {
      // Already connected (or on the way) to this room: don't churn the
      // socket. A stuck CONNECTING still resolves via connect timeout ->
      // failure -> backoff reconnect.
      if (currentState.status == RelayConnectionStatus.CONNECTED) onFrameRequested()
      return
    }

    currentBaseUrl = cleanBase
    currentRoomId = cleanRoom
    active.set(true)
    // Manual (re)configure: fresh backoff and RTT. controlOwner is kept
    // until the relay syncs it (see field comment) — never assume "muse".
    reconnectAttempt.set(0)
    rttMs = -1L
    openSocket()
  }

  private fun openSocket() {
    if (!active.get()) return
    // A pending backoff reconnect must not fire later and replace the
    // socket we are about to open (e.g. manual configure during backoff).
    reconnectGeneration.incrementAndGet()
    reconnectRunnable?.let { mainHandler.removeCallbacks(it) }

    val wsBase =
      when {
        currentBaseUrl.startsWith("https://") -> "wss://" + currentBaseUrl.removePrefix("https://")
        currentBaseUrl.startsWith("http://") -> "ws://" + currentBaseUrl.removePrefix("http://")
        else -> "wss://$currentBaseUrl"
      }
    val wsUrl = "$wsBase/ws/host/$currentRoomId"
    val publicUrl = "$currentBaseUrl/view/$currentRoomId"

    stopPingLoop()
    cancelPendingTaps()

    // Invalidate + close the previous socket BEFORE creating the new one, and
    // hold socketLock across creation/assignment so a fast onOpen on an
    // OkHttp thread cannot observe a half-swapped currentSocket.
    var generation = -1
    synchronized(socketLock) {
      if (!active.get()) return
      generation = socketGeneration.incrementAndGet()
      val old = currentSocket
      currentSocket = null
      runCatching { old?.close(1000, "Reconnecting") }
      // cancel() as well: close() alone waits for the peer's close reply and
      // a dead peer could keep the old socket (and its queue) alive.
      runCatching { old?.cancel() }

      updateState(
        InternetRelayState(
          enabled = true,
          status = RelayConnectionStatus.CONNECTING,
          relayBaseUrl = currentBaseUrl,
          roomId = currentRoomId,
          publicViewUrl = publicUrl,
          viewerCount = 0,
          errorMessage = null,
          // Carry last known owner across reconnects until relay re-syncs.
          controlOwner = controlOwner,
        )
      )

      val request = Request.Builder().url(wsUrl).build()
      currentSocket =
        client.newWebSocket(
          request,
          object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
              synchronized(socketLock) {
                if (!isCurrentSocket(webSocket, generation)) {
                  runCatching { webSocket.close(1000, "Stale") }
                  return
                }
                if (!active.get()) {
                  runCatching { webSocket.close(1000, "Stopped") }
                  return
                }
                reconnectAttempt.set(0)
                webSocket.send(
                  JSONObject().put("width", deviceWidth).put("height", deviceHeight).toString()
                )
                mutateState {
                  it.copy(
                    enabled = true,
                    status = RelayConnectionStatus.CONNECTED,
                    publicViewUrl = publicUrl,
                    errorMessage = null,
                    controlOwner = controlOwner,
                  )
                }
              }
              startPingLoop(generation)
              openControlSocket(generation)
              onDeviceStateProvider?.invoke()?.let { (screenOn, locked) ->
                sendDeviceState(screenOn, locked)
              }
              onFrameRequested()
            }

            override fun onMessage(webSocket: WebSocket, text: String) {
              if (!isCurrentSocket(webSocket, generation)) return
              handleServerMessage(text)
            }

            override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
              if (!isCurrentSocket(webSocket, generation)) return
              // Complete the close handshake so onClosed fires and the
              // reconnect path runs instead of hanging half-open.
              runCatching { webSocket.close(1000, null) }
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
              if (!claimTerminalCallback(webSocket, generation)) return
              mutateState {
                it.copy(
                  status = RelayConnectionStatus.ERROR,
                  errorMessage = t.localizedMessage ?: "Relay connection failed",
                  viewerCount = 0,
                )
              }
              scheduleReconnect()
            }

            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
              if (!claimTerminalCallback(webSocket, generation)) return
              mutateState {
                it.copy(
                  status = RelayConnectionStatus.DISCONNECTED,
                  viewerCount = 0,
                )
              }
              scheduleReconnect()
            }
          },
        )
    }
  }

  /**
   * True only while [webSocket] is still the live socket for [generation].
   * currentSocket may briefly be null while openSocket() is mid-swap; the
   * generation check is the authoritative staleness test.
   */
  private fun isCurrentSocket(webSocket: WebSocket, generation: Int): Boolean {
    if (generation != socketGeneration.get()) return false
    val current = currentSocket
    return current == null || current === webSocket
  }

  /**
   * Atomically claim a terminal callback (failure/closed): returns false for
   * stale sockets and for the second of an onFailure+onClosed pair, so state
   * changes and reconnect scheduling happen exactly once per socket.
   */
  private fun claimTerminalCallback(webSocket: WebSocket, generation: Int): Boolean {
    synchronized(socketLock) {
      if (!isCurrentSocket(webSocket, generation)) return false
      socketGeneration.incrementAndGet() // invalidate any further callbacks
      if (currentSocket === webSocket) currentSocket = null
    }
    stopPingLoop()
    runCatching { controlSocket?.cancel() }; controlSocket = null
    cancelPendingTaps()
    cancelScheduledCommands()
    rttMs = -1L // stale RTT must not drive the profile after reconnect
    return active.get()
  }

  private fun scheduleReconnect() {
    if (!active.get()) return
    val attempt = reconnectAttempt.getAndIncrement()
    // 1 s, 2 s, 4 s, 8 s, then capped at 15 s, + 0-500 ms jitter so many
    // hosts don't reconnect in lockstep after a relay restart.
    val backoffMs = min(1000L shl min(attempt, 4), 15_000L)
    val delayMs = backoffMs + Random.nextLong(0L, 501L)
    val generation = reconnectGeneration.incrementAndGet()
    reconnectRunnable?.let { mainHandler.removeCallbacks(it) }
    val runnable = Runnable {
      if (active.get() && generation == reconnectGeneration.get()) openSocket()
    }
    reconnectRunnable = runnable
    mainHandler.postDelayed(runnable, delayMs)
  }

  // ---- RTT ping/pong -------------------------------------------------------

  private fun startPingLoop(socketGen: Int) {
    // If this socket already failed/closed before we got here, don't start
    // a loop for it (claimTerminalCallback bumped the socket generation).
    if (socketGen != socketGeneration.get()) return
    val generation = pingLoopGeneration.incrementAndGet()
    pingRunnable?.let { mainHandler.removeCallbacks(it) }
    schedulePing(generation, initialDelayMs = 0L)
  }

  private fun stopPingLoop() {
    pingLoopGeneration.incrementAndGet()
    pingRunnable?.let { mainHandler.removeCallbacks(it) }
  }

  private fun schedulePing(generation: Int, initialDelayMs: Long) {
    val runnable = Runnable {
        // Generation guard: a ping runnable that was already executing when
        // stopPingLoop() removed callbacks must not resurrect the loop.
        if (generation != pingLoopGeneration.get() || !active.get()) return@Runnable
        val ws = currentSocket
        if (ws != null && currentState.status == RelayConnectionStatus.CONNECTED) {
          // t is echoed back verbatim by the relay in the pong; monotonic
          // clock so wall-clock changes can't corrupt the sample.
          val t = SystemClock.elapsedRealtime()
          runCatching {
            ws.send(JSONObject().put("type", "ping").put("t", t).toString())
          }
        }
        schedulePing(generation, initialDelayMs = PING_INTERVAL_MS)
    }
    pingRunnable = runnable
    mainHandler.postDelayed(runnable, initialDelayMs)
  }

  private fun handlePong(json: JSONObject) {
    val t = json.optLong("t", -1L)
    if (t <= 0L) return
    val sample = SystemClock.elapsedRealtime() - t
    if (sample < 0L || sample > 10_000L) return // implausible; ignore
    val previous = rttMs
    // EMA (alpha 0.3): reacts within a few pings but ignores single spikes.
    rttMs = if (previous < 0L) sample else (previous * 7 + sample * 3) / 10
  }

  // ---- Sending -------------------------------------------------------------

  /**
   * Latest-frame-only: if more than roughly one frame is already queued in
   * OkHttp, drop this frame instead of letting stale frames accumulate —
   * the next capture (33-125 ms later) is fresher anyway. Returns true if
   * the frame was handed to OkHttp.
   */
  private fun openControlSocket(generation: Int) {
    runCatching { controlSocket?.cancel() }
    val wsBase = when {
      currentBaseUrl.startsWith("https://") -> "wss://" + currentBaseUrl.removePrefix("https://")
      currentBaseUrl.startsWith("http://") -> "ws://" + currentBaseUrl.removePrefix("http://")
      else -> "wss://$currentBaseUrl"
    }
    val req = Request.Builder().url("$wsBase/ws/host-control/$currentRoomId").build()
    controlSocket = client.newWebSocket(req, object : WebSocketListener() {
      override fun onOpen(webSocket: WebSocket, response: Response) {
        if (generation != socketGeneration.get()) { runCatching { webSocket.cancel() }; return }
        webSocket.send(JSONObject().put("type","control_hello").put("width",deviceWidth).put("height",deviceHeight).toString())
      }
      override fun onMessage(webSocket: WebSocket, text: String) {
        if (generation != socketGeneration.get()) return
        handleServerMessage(text)
      }
      override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
        // Control channel is best-effort: commands fall back to main socket.
        if (controlSocket === webSocket) controlSocket = null
      }
      override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
        if (controlSocket === webSocket) controlSocket = null
      }
    })
  }

  /** H.264 packet (TCH1...). Drop delta frames when queue backs up; key/config always try. */
  fun sendVideoPacket(packet: ByteArray): Boolean {
    val ws = currentSocket ?: return false
    if (!active.get() || currentState.status != RelayConnectionStatus.CONNECTED) return false
    val kind = if (packet.size > 4) packet[4].toInt() else 0
    if (kind == 0 && ws.queueSize() > 256_000L) return false
    if (ws.queueSize() > 2_000_000L) return false
    return ws.send(packet.toByteString(0, packet.size))
  }

  fun sendFrame(jpegBytes: ByteArray, width: Int, height: Int): Boolean {
    deviceWidth = width
    deviceHeight = height
    val ws = currentSocket ?: return false
    if (!active.get() || currentState.status != RelayConnectionStatus.CONNECTED) return false
    val queueLimit = max(48_000L, jpegBytes.size.toLong())
    if (ws.queueSize() > queueLimit) return false
    return ws.send(jpegBytes.toByteString(0, jpegBytes.size))
  }

  fun sendAudioPacket(packet: ByteArray): Boolean {
    val ws = currentSocket ?: return false
    if (!active.get() || currentState.status != RelayConnectionStatus.CONNECTED) return false
    // Keep audio latency bounded; drop packets rather than building a stale
    // queue (tightened from 256 KB: at ~32-64 kbps that was many seconds).
    if (ws.queueSize() > 64_000L) return false
    return ws.send(packet.toByteString(0, packet.size))
  }

  fun sendDeviceState(screenOn: Boolean, locked: Boolean): Boolean {
    val ws = currentSocket ?: return false
    if (!active.get() || currentState.status != RelayConnectionStatus.CONNECTED) return false
    return runCatching {
      ws.send(
        JSONObject()
          .put("type", "device_state")
          .put("screen_on", screenOn)
          .put("locked", locked)
          .toString()
      )
    }.getOrDefault(false)
  }

  // ---- Receiving -----------------------------------------------------------

  private fun handleServerMessage(raw: String, onTerminal: ((String) -> Unit)? = null) {
    try {
      val json = JSONObject(raw)
      val type = json.optString("type")
      fun ack(status: String) { sendAck(json, status); onTerminal?.invoke(status) }
      when (type) {
        "pong" -> {
          handlePong(json)
          return
        }
        "control_state" -> {
          handleControlState(json)
          return
        }
        "viewer_count" -> {
          val count = json.optInt("count", 0)
          mutateState { it.copy(viewerCount = count) }
          if (count > 0) {
            onDeviceStateProvider?.invoke()?.let { (screenOn, locked) ->
              sendDeviceState(screenOn, locked)
            }
            onFrameRequested()
          }
          return
        }
        "request_frame" -> {
          onDeviceStateProvider?.invoke()?.let { (screenOn, locked) ->
            sendDeviceState(screenOn, locked)
          }
          onFrameRequested()
          onKeyframeRequested?.invoke()
          return
        }
        "request_keyframe" -> {
          onKeyframeRequested?.invoke()
          return
        }
        "frame_quality" -> {
          if (json.optString("mode") == "sharp") {
            sharpUntilMs = SystemClock.elapsedRealtime() + 6_000L
            onFrameRequested()
          }
          return
        }
        "tap", "swipe", "key", "text", "batch", "drag", "longpress",
          "doubletap", "pinch", "touch", "ime_key", "ime_text" -> {
          // Defense in depth: the relay already drops viewer commands while
          // Mala has taken over, but never execute one that somehow arrives.
          if (controlOwner == InternetRelayState.OWNER_MALA) {
            logBlockedCommandThrottled()
            ack( "blocked")
            return
          }
          // Stale expiry on the phone too (relay already checks): a command
          // older than its deadline must not land on a changed screen.
          // Monotonic deadline from relay-stamped remaining TTL: wall
          // clock skew between viewer/relay/phone cannot revive stale
          // commands. Old clients without ttl_ms fall back to expires_at.
          val ttlMs = json.optLong("ttl_ms", 0L)
          if (ttlMs > 0L) {
            if (!json.has("_deadline_elapsed")) {
              json.put("_deadline_elapsed",
                SystemClock.elapsedRealtime() + ttlMs)
            }
          } else {
            val expiresAt = json.optLong("expires_at", 0L)
            if (expiresAt > 0L && System.currentTimeMillis() > expiresAt) {
              ack( "expired")
              return
            }
          }
          if (isExpired(json)) { ack( "expired"); return }
        }
        else -> return // unknown message type; ignore
      }

      // Allow waking the display even if Accessibility touch control is off.
      if (type == "key" && json.optString("action", "").equals("wake", ignoreCase = true)) {
        val ok = onWakeRequested?.invoke()
          ?: RemoteControlAccessibilityService.instance?.performNavAction("wake")
          ?: false
        if (ok) onRemoteInputLog("Internet Button -> WAKE")
        ack(if (ok) "executed" else "failed")
        return
      }

      val service = RemoteControlAccessibilityService.instance
      if (service == null) {
        onRemoteInputLog("Internet input ignored (Accessibility Off)")
        ack( "failed")
        return
      }

      when (type) {
        "batch" -> {
          // One websocket round-trip for a whole sequence, executed on
          // the phone back-to-back — like driving Muse's own browser.
          // {"type":"batch","actions":[
          //   {"type":"tap","x":360,"y":800},
          //   {"type":"text","text":"पूरा text","mode":"replace"},
          //   {"type":"wait","ms":300},
          //   {"type":"key","action":"back"}]}
          // Taps default to instant inside a batch; text defaults to a
          // short 90 ms focus delay (tap gesture is ~45 ms). Each action
          // re-checks takeover when it fires.
          val actions = json.optJSONArray("actions")
          if (actions == null || actions.length() == 0) { ack("failed"); return }
          // Batch ack only after EVERY step truly finishes; any failure
          // makes the batch failed. (Was: immediate false "executed".)
          val total = (0 until actions.length().coerceAtMost(50)).count {
            actions.optJSONObject(it)?.optString("type") in
              listOf("tap", "swipe", "key", "text", "drag", "longpress",
              "doubletap", "pinch", "ime_key", "ime_text")
          }
          if (total == 0) { ack("failed"); return }
          val remaining = java.util.concurrent.atomic.AtomicInteger(total)
          val anyFailed = java.util.concurrent.atomic.AtomicBoolean(false)
          fun stepDone(status: String) {
            if (status != "executed") anyFailed.set(true)
            if (remaining.decrementAndGet() == 0) {
              ack(if (anyFailed.get()) "failed" else "executed")
            }
          }
          var offsetMs = 0L
          for (i in 0 until actions.length().coerceAtMost(50)) {
            val action = actions.optJSONObject(i) ?: continue
            when (action.optString("type")) {
              "wait" -> offsetMs += action.optLong("ms", 0L).coerceIn(0L, 10_000L)
              "tap", "swipe", "key", "text", "drag", "longpress",
                "doubletap", "pinch", "ime_key", "ime_text" -> {
                if (action.optString("type") == "tap" && !action.has("instant")) {
                  action.put("instant", true)
                }
                if (action.optString("type") == "text" && !action.has("delay_ms")) {
                  action.put("delay_ms", 90L)
                }
                if (!action.has("id")) {
                  action.put("id", "${json.optString("id", "batch")}:$i")
                }
                action.put("_batch_parent", true)
                val at = offsetMs
                // Each step expires 1.5 s after its own scheduled time,
                // bounded by the batch's own monotonic deadline.
                action.put("ttl_ms", at + 1_500L)
                val batchDeadline = json.optLong("_deadline_elapsed", 0L)
                if (batchDeadline > 0L) {
                  action.put("_deadline_elapsed",
                    minOf(batchDeadline,
                      SystemClock.elapsedRealtime() + at + 1_500L))
                }
                val raw = action.toString()
                if (at <= 0L) {
                  handleServerMessage(raw) { stepDone(it) }
                } else {
                  scheduleCommand(at) { handleServerMessage(raw) { stepDone(it) } }
                }
                // Keep sequence order: next action starts after this one
                // has had time to land (text focus delay / swipe time).
                offsetMs += when (action.optString("type")) {
                  "text" -> action.optLong("delay_ms", 90L) + 60L
                  "swipe", "drag", "pinch", "longpress" ->
                    action.optLong("duration", 220L) + 40L
                  "tap" -> 70L
                  else -> 40L
                }
              }
            }
          }
          onRemoteInputLog("Internet Batch -> ${actions.length()} actions")
          ack( "executed")
        }
        "tap" -> {
          val x =
            json
              .optDouble("x", 0.0)
              .toFloat()
              .coerceIn(0f, (deviceWidth - 1).coerceAtLeast(1).toFloat())
          val y =
            json
              .optDouble("y", 0.0)
              .toFloat()
              .coerceIn(0f, (deviceHeight - 1).coerceAtLeast(1).toFloat())
          if (json.optBoolean("instant", false)) {
            // Command tap: exact coordinates, fire NOW — no 90 ms
            // swipe-cancel window (that only exists for canvas pointer
            // taps, where a drag may follow). This is the fast, accurate
            // path Muse should use: {"type":"tap","x":..,"y":..,"instant":true}
            service.performTap(x, y) { ok -> ack( if (ok) "executed" else "failed") }
            onRemoteInputLog("Internet Command Tap -> (${x.toInt()}, ${y.toInt()})")
          } else {
            scheduleDelayedTap(x, y, json, onTerminal)
          }
        }
        "swipe" -> {
          // A swipe means the pointerdown "tap" was really the start of a
          // drag/scroll: cancel pending taps so scrolling never clicks.
          // Choice: cancel ALL pending taps in the window (not just the most
          // recent) — a drag beginning within 90 ms of any queued tap makes
          // every one of them suspect, and a genuine rapid double-tap is
          // not followed by a swipe that fast.
          cancelPendingTaps()
          val maxW = (deviceWidth - 1).coerceAtLeast(1).toFloat()
          val maxH = (deviceHeight - 1).coerceAtLeast(1).toFloat()
          val x1 = json.optDouble("x1", 0.0).toFloat().coerceIn(0f, maxW)
          val y1 = json.optDouble("y1", 0.0).toFloat().coerceIn(0f, maxH)
          val x2 = json.optDouble("x2", 0.0).toFloat().coerceIn(0f, maxW)
          val y2 = json.optDouble("y2", 0.0).toFloat().coerceIn(0f, maxH)
          val duration = json.optLong("duration", 220L)
          service.performSwipe(x1, y1, x2, y2, duration) { ok ->
            ack( if (ok) "executed" else "failed")
          }
          onRemoteInputLog(
            "Internet Swipe -> (${x1.toInt()},${y1.toInt()}) to (${x2.toInt()},${y2.toInt()})"
          )
        }
        "drag", "longpress", "doubletap", "pinch", "touch",
        "ime_key", "ime_text" -> {
          // Blender-grade input (v1.2): real held-finger drag (recorded
          // or live-streamed), long press, double tap, two-finger
          // pinch/pan/rotate, and IME keys for shortcuts/numbers.
          val maxW = (deviceWidth - 1).coerceAtLeast(1).toFloat()
          val maxH = (deviceHeight - 1).coerceAtLeast(1).toFloat()
          fun cx(v: Double) = v.toFloat().coerceIn(0f, maxW)
          fun cy(v: Double) = v.toFloat().coerceIn(0f, maxH)
          when (type) {
            "drag" -> {
              cancelPendingTaps()
              val arr = json.optJSONArray("points")
              val pts = mutableListOf<Pair<Float, Float>>()
              if (arr != null) {
                for (i in 0 until minOf(arr.length(), 500)) {
                  val p = arr.optJSONArray(i) ?: continue
                  if (p.length() >= 2) {
                    pts.add(cx(p.optDouble(0)) to cy(p.optDouble(1)))
                  }
                }
              }
              if (pts.isEmpty()) { ack("failed") } else {
                service.performDrag(
                  pts,
                  json.optLong("duration", 800L),
                  json.optLong("hold_start_ms", 0L),
                  json.optLong("hold_end_ms", 0L),
                ) { ok -> ack(if (ok) "executed" else "failed") }
                onRemoteInputLog(
                  "Internet Drag -> ${pts.size} points, " +
                    "${json.optLong("duration", 800L)}ms")
              }
            }
            "longpress" -> {
              cancelPendingTaps()
              service.performLongPress(
                cx(json.optDouble("x")), cy(json.optDouble("y")),
                json.optLong("duration", 900L),
              ) { ok -> ack(if (ok) "executed" else "failed") }
              onRemoteInputLog("Internet LongPress")
            }
            "doubletap" -> {
              cancelPendingTaps()
              service.performDoubleTap(
                cx(json.optDouble("x")), cy(json.optDouble("y")),
              ) { ok -> ack(if (ok) "executed" else "failed") }
              onRemoteInputLog("Internet DoubleTap")
            }
            "pinch" -> {
              cancelPendingTaps()
              service.performPinch(
                cx(json.optDouble("cx", deviceWidth / 2.0)),
                cy(json.optDouble("cy", deviceHeight / 2.0)),
                json.optDouble("start_dist", 220.0).toFloat(),
                json.optDouble("end_dist", 440.0).toFloat(),
                json.optDouble("pan_dx", 0.0).toFloat(),
                json.optDouble("pan_dy", 0.0).toFloat(),
                json.optDouble("rotate_deg", 0.0).toFloat(),
                json.optLong("duration", 650L),
              ) { ok -> ack(if (ok) "executed" else "failed") }
              onRemoteInputLog("Internet Pinch")
            }
            "touch" -> {
              // Live finger stream. Down acks when the finger lands,
              // up acks at lift; move acks immediately (queued into
              // the chain) and the viewer keeps them silent so they
              // never overwrite the down/up badge.
              when (json.optString("phase")) {
                "down" -> {
                  cancelPendingTaps()
                  service.touchDown(
                    cx(json.optDouble("x")), cy(json.optDouble("y")),
                  ) { ok -> ack(if (ok) "executed" else "failed") }
                }
                "move" -> {
                  val ok = service.touchMove(
                    cx(json.optDouble("x")), cy(json.optDouble("y")))
                  ack(if (ok) "executed" else "failed")
                }
                "up" -> {
                  service.touchUp(
                    cx(json.optDouble("x")), cy(json.optDouble("y")),
                  ) { ok -> ack(if (ok) "executed" else "failed") }
                }
                else -> ack("failed")
              }
            }
            "ime_key" -> {
              val ime = TermuxCastImeService.instance
              if (ime == null) {
                onRemoteInputLog(
                  "Internet Key FAILED — TermuxCast Keyboard chalu/select nahi hai")
                ack("failed")
              } else {
                val ok = ime.sendNamedKey(
                  json.optString("key"), json.optString("mods"))
                onRemoteInputLog(
                  "Internet Key -> ${json.optString("key")} " +
                    if (ok) "ok" else "FAILED")
                ack(if (ok) "executed" else "failed")
              }
            }
            "ime_text" -> {
              val text = json.optString("text", "").take(1000)
              val ime = TermuxCastImeService.instance
              val ok = when {
                text.isEmpty() -> false
                ime != null -> ime.commitText(text)
                else -> service.performTextInput(text, "insert")
              }
              onRemoteInputLog(
                "Internet IME text -> ${text.length} chars " +
                  if (ok) "ok" else "FAILED")
              ack(if (ok) "executed" else "failed")
            }
          }
        }
        "key" -> {
          // Nav keys execute immediately (no tap-style delay).
          val action = json.optString("action", "")
          val ok = service.performNavAction(action)
          if (ok) onRemoteInputLog("Internet Button -> ${action.uppercase()}")
          ack( if (ok) "executed" else "failed")
        }
        "text" -> {
          // Command-based typing: whole string in one go (setText/paste),
          // never per-key taps. Delay slightly so a just-sent tap that
          // focuses the field fires first (tap delay is 90 ms).
          val text = json.optString("text", "").take(10_000)
          val mode = json.optString("mode", "insert")
          if (text.isEmpty()) {
            ack( "failed")
          } else {
            scheduleCommand(
              json.optLong("delay_ms", TEXT_AFTER_TAP_DELAY_MS)
                .coerceIn(0L, 5_000L)) {
              if (controlOwner == InternetRelayState.OWNER_MALA) {
                logBlockedCommandThrottled()
                ack( "blocked")
                return@scheduleCommand
              }
              if (isExpired(json)) {
                ack( "expired")
                return@scheduleCommand
              }
              val svc = RemoteControlAccessibilityService.instance
              if (svc == null) {
                onRemoteInputLog("Internet text ignored (Accessibility Off)")
                ack( "failed")
                return@scheduleCommand
              }
              val ok = svc.performTextInput(text, mode)
              // Log length only — never the content itself.
              onRemoteInputLog(
                if (ok) "Internet Text -> ${text.length} chars ($mode)"
                else "Internet Text FAILED (${text.length} chars) — field focused hai?"
              )
              ack( if (ok) "executed" else "failed")
            }
          }
        }
      }
    } catch (_: Exception) {
      // Ignore malformed payloads
    }
  }

  private fun handleControlState(json: JSONObject) {
    val owner = json.optString("owner", "")
    if (owner != InternetRelayState.OWNER_MUSE && owner != InternetRelayState.OWNER_MALA) return
    val previous = controlOwner
    controlOwner = owner
    // Always sync state (relay re-sends this on reconnect), log only on an
    // actual change so reconnects don't spam the host log / lastInputEvent.
    mutateState { it.copy(controlOwner = owner) }
    if (owner == previous) return
    if (owner == InternetRelayState.OWNER_MALA) {
      // Anything queued just before takeover must not fire under Mala's hands.
      cancelPendingTaps()
      cancelScheduledCommands()
      RemoteControlAccessibilityService.instance?.cancelTouch()
      onRemoteInputLog("Takeover: Mala खुद चला रहे हैं — Muse रुका है")
    } else {
      onRemoteInputLog("Handback: control वापस Muse के पास")
    }
  }

  private fun logBlockedCommandThrottled() {
    val now = SystemClock.elapsedRealtime()
    if (now - lastBlockedCommandLogMs < 5_000L) return
    lastBlockedCommandLogMs = now
    onRemoteInputLog("Takeover active — viewer command ignored")
  }

  /**
   * Viewer sends tap on pointerdown and swipe on pointerup if the user
   * dragged, so hold each tap for [TAP_DELAY_MS]: if a swipe arrives in that
   * window the tap is cancelled (scrolling must not click). Each tap gets
   * its own runnable, so rapid double-taps both fire when no swipe follows.
   */
  private fun isExpired(cmd: JSONObject): Boolean {
    val deadline = cmd.optLong("_deadline_elapsed", 0L)
    return deadline > 0L && SystemClock.elapsedRealtime() > deadline
  }

  private fun sendAck(cmd: JSONObject, status: String) {
    // Batch sub-actions report through the batch ack only, so the badge
    // never shows "हो गया" for step 1 while later steps still run/fail.
    if (cmd.has("_batch_parent")) return
    val id = cmd.optString("id", "")
    if (id.isEmpty()) return
    runCatching {
      (controlSocket ?: currentSocket)?.send(
        JSONObject()
          .put("type", "cmd_ack")
          .put("id", id)
          .put("cmd", cmd.optString("type"))
          .put("status", status)
          .toString())
    }
  }

  private fun scheduleCommand(delayMs: Long, block: () -> Unit) {
    lateinit var runnable: Runnable
    runnable = Runnable {
      scheduledCommands.remove(runnable)
      block()
    }
    scheduledCommands.add(runnable)
    mainHandler.postDelayed(runnable, delayMs)
  }

  private fun cancelScheduledCommands() {
    val copy = synchronized(scheduledCommands) { scheduledCommands.toList() }
    scheduledCommands.clear()
    copy.forEach { mainHandler.removeCallbacks(it) }
  }

  private fun scheduleDelayedTap(
    x: Float, y: Float, cmd: JSONObject,
    onTerminal: ((String) -> Unit)? = null,
  ) {
    val runnable =
      object : Runnable {
        override fun run() {
          synchronized(tapLock) { pendingTaps.remove(this) }
          // Re-check at fire time: takeover/reconnect may have raced the cancel.
          if (controlOwner == InternetRelayState.OWNER_MALA) {
            logBlockedCommandThrottled()
            sendAck(cmd, "blocked"); onTerminal?.invoke("blocked")
            return
          }
          if (isExpired(cmd)) {
            sendAck(cmd, "expired"); onTerminal?.invoke("expired")
            return
          }
          val service = RemoteControlAccessibilityService.instance
          if (service == null) {
            onRemoteInputLog("Internet input ignored (Accessibility Off)")
            sendAck(cmd, "failed"); onTerminal?.invoke("failed")
            return
          }
          service.performTap(x, y) { ok ->
            val st = if (ok) "executed" else "failed"
            sendAck(cmd, st); onTerminal?.invoke(st)
          }
          onRemoteInputLog("Internet Tap -> (${x.toInt()}, ${y.toInt()})")
        }
      }
    synchronized(tapLock) { pendingTaps.addLast(runnable) }
    mainHandler.postDelayed(runnable, TAP_DELAY_MS)
  }

  private fun cancelPendingTaps() {
    val toCancel: List<Runnable>
    synchronized(tapLock) {
      if (pendingTaps.isEmpty()) return
      toCancel = pendingTaps.toList()
      pendingTaps.clear()
    }
    toCancel.forEach { mainHandler.removeCallbacks(it) }
  }

  fun disconnect(
    relayBaseUrl: String = currentBaseUrl,
    roomId: String = currentRoomId,
    error: String? = null,
  ) {
    active.set(false)
    runCatching { controlSocket?.cancel() }; controlSocket = null
    reconnectGeneration.incrementAndGet()
    reconnectRunnable?.let { mainHandler.removeCallbacks(it) }
    stopPingLoop()
    cancelPendingTaps()
    cancelScheduledCommands()
    synchronized(socketLock) {
      socketGeneration.incrementAndGet() // stale callbacks become no-ops
      val old = currentSocket
      currentSocket = null
      runCatching { old?.close(1000, "Closed") }
      runCatching { old?.cancel() }
    }
    reconnectAttempt.set(0)
    rttMs = -1L
    // Explicit user-driven stop/disable: reset takeover state. (Reconnects
    // keep the last known owner until the relay re-syncs — see field doc.)
    controlOwner = InternetRelayState.OWNER_MUSE
    updateState(
      InternetRelayState(
        enabled = false,
        status = if (error != null) RelayConnectionStatus.ERROR else RelayConnectionStatus.DISCONNECTED,
        relayBaseUrl = relayBaseUrl,
        roomId = roomId,
        publicViewUrl =
          if (relayBaseUrl.isNotBlank() && roomId.isNotBlank()) "$relayBaseUrl/view/$roomId" else "",
        viewerCount = 0,
        errorMessage = error,
        controlOwner = InternetRelayState.OWNER_MUSE,
      )
    )
  }

  @Volatile private var reconnectRunnable: Runnable? = null
  @Volatile private var pingRunnable: Runnable? = null
  private val stateLock = Any()

  private fun updateState(newState: InternetRelayState) {
    synchronized(stateLock) { currentState = newState }
    onStateChanged(newState)
  }

  /** Read-modify-write state atomically; callbacks fire outside the lock. */
  private fun mutateState(transform: (InternetRelayState) -> InternetRelayState) {
    val newState: InternetRelayState
    synchronized(stateLock) {
      newState = transform(currentState)
      currentState = newState
    }
    onStateChanged(newState)
  }

  companion object {
    private const val PING_INTERVAL_MS = 2_000L
    private const val TAP_DELAY_MS = 90L
    private const val TEXT_AFTER_TAP_DELAY_MS = 60L

    // Light by default (speed first): smaller + lower-quality frames drain
    // fast and keep tap/text feedback quick. Sharp only on demand below.
    private val PROFILE_TIERS =
      listOf(
        AdaptiveEncodeProfile(frameIntervalMs = 50L, jpegQuality = 52, encodeScale = 0.8f),
        AdaptiveEncodeProfile(frameIntervalMs = 66L, jpegQuality = 46, encodeScale = 0.72f),
        AdaptiveEncodeProfile(frameIntervalMs = 100L, jpegQuality = 40, encodeScale = 0.62f),
        AdaptiveEncodeProfile(frameIntervalMs = 140L, jpegQuality = 34, encodeScale = 0.52f),
      )
    private val SHARP_PROFILE =
      AdaptiveEncodeProfile(frameIntervalMs = 40L, jpegQuality = 74, encodeScale = 1.0f)

    fun normalizeHttpBase(raw: String): String {
      val trimmed = raw.trim().trimEnd('/')
      if (trimmed.isBlank()) return ""

      val withScheme = when {
        trimmed.startsWith("wss://") -> "https://" + trimmed.removePrefix("wss://")
        trimmed.startsWith("ws://") -> "http://" + trimmed.removePrefix("ws://")
        trimmed.startsWith("https://") || trimmed.startsWith("http://") -> trimmed
        else -> "https://$trimmed"
      }

      // Users sometimes paste the share/viewer URL instead of the relay server
      // base URL. Strip the viewer path so WebSocket URLs are built from the
      // origin, e.g. /view/abc/ws/host/xyz -> /ws/host/xyz.
      return runCatching {
        val uri = java.net.URI(withScheme)
        val authority = uri.rawAuthority ?: return@runCatching withScheme
        val cleanPath = (uri.rawPath ?: "")
          .replace(Regex("/view/[^/]+/?$"), "")
          .trimEnd('/')
        "${uri.scheme}://${authority}${cleanPath}".trimEnd('/')
      }.getOrDefault(withScheme)
    }
  }
}
