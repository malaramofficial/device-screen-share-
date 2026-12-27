package com.example.service

import android.app.Activity
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ServiceInfo
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.RectF
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.Image
import android.media.ImageReader
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.net.wifi.WifiManager
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import android.os.PowerManager
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import com.example.MainActivity
import com.example.R
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

data class NativeHostState(
  val isHosting: Boolean = false,
  val port: Int = 8080,
  val screenWidth: Int = 1080,
  val screenHeight: Int = 2400,
  val fps: Float = 0f,
  val activeViewers: Int = 0,
  val lastInputEvent: String? = null,
  val errorMessage: String? = null,
  val internetRelay: InternetRelayState = InternetRelayState(),
  val isScreenOn: Boolean = true,
  val isDeviceLocked: Boolean = false,
  val wakeLockActive: Boolean = false,
)

class ScreenCastService : Service() {

  private var mediaProjection: MediaProjection? = null
  private var virtualDisplay: VirtualDisplay? = null
  private var h264Encoder: H264ScreenEncoder? = null
  @Volatile private var h264Active = false
  @Volatile private var h264WasStarted = false
  @Volatile private var h264RecoveryAttempts = 0
  private var imageReader: ImageReader? = null
  private var captureThread: HandlerThread? = null
  private var captureHandler: Handler? = null
  private var httpServer: NativeScreenHttpServer? = null
  private var relayClient: InternetRelayClient? = null
  private var audioStreamer: AudioPlaybackStreamer? = null
  private var cpuWakeLock: PowerManager.WakeLock? = null
  private var wifiLock: WifiManager.WifiLock? = null
  private var screenReceiverRegistered = false

  private var physicalWidth: Int = 1080
  private var physicalHeight: Int = 2400
  private var streamWidth: Int = 480
  private var streamHeight: Int = 1066
  private var lastEncodedMs: Long = 0L
  @Volatile private var lastJpegBytes: ByteArray? = null
  @Volatile private var lastRelaySentMs: Long = 0L

  private var packedPixelBuffer: ByteBuffer? = null
  private var rowScratch: ByteArray? = null
  private var h264RgbaScratch: ByteArray? = null

  // Reusable encode bitmaps (capture thread only — encodeImageToJpeg is
  // called solely from the ImageReader listener on captureHandler), so we
  // don't allocate a full Bitmap + output stream for every frame. Recreated
  // only when the required size changes; references are dropped (not
  // recycled) in stopResourcesOnly because that runs on another thread and
  // must not recycle a bitmap a queued capture callback might still touch.
  private var captureBitmap: Bitmap? = null
  private var scaledBitmap: Bitmap? = null
  private val scaleCanvas = Canvas()
  private val scalePaint = Paint(Paint.FILTER_BITMAP_FLAG)
  private val scaleDstRect = RectF()
  private val jpegOut = ByteArrayOutputStream()

  @Volatile private var lastWakeRenewMs: Long = 0L

  private val keepaliveRunnable =
    object : Runnable {
      override fun run() {
        val bytes = lastJpegBytes
        val relay = relayClient
        val now = System.currentTimeMillis()
        if (now - lastWakeRenewMs >= CPU_WAKE_RENEW_INTERVAL_MS) {
          ensureWakeLocks()
        }
        if (
          bytes != null &&
            relay != null &&
            _hostState.value.internetRelay.viewerCount > 0 &&
            now - lastRelaySentMs >= 1500L
        ) {
          // Only stamp on actual send: if the frame was dropped because the
          // relay queue was backed up, the next keepalive should retry.
          if (relay.sendFrame(bytes, physicalWidth, physicalHeight)) {
            lastRelaySentMs = now
          }
        }
        captureHandler?.postDelayed(this, 1500L)
      }
    }

  private val screenStateReceiver =
    object : BroadcastReceiver() {
      override fun onReceive(context: Context?, intent: Intent?) {
        when (intent?.action) {
          Intent.ACTION_SCREEN_OFF -> {
            ensureWakeLocks()
            updateAndBroadcastDeviceState(screenOn = false)
          }
          Intent.ACTION_SCREEN_ON, Intent.ACTION_USER_PRESENT -> {
            val screenOn = PowerWakeHelper.isScreenInteractive(this@ScreenCastService)
            updateAndBroadcastDeviceState(screenOn = screenOn)
            // Immediately request a fresh keyframe and resend latest JPEG so
            // viewers recover right away when the device wakes or unlocks.
            val handler = captureHandler
            if (h264WasStarted && !h264Active && h264RecoveryAttempts < MAX_H264_RECOVERY_ATTEMPTS && mediaProjection != null) {
              h264RecoveryAttempts++
              startH264Encoder()
            } else {
              h264Encoder?.requestKeyframe()
              handler?.postDelayed({ h264Encoder?.requestKeyframe() }, 600L)
            }
            val bytes = lastJpegBytes
            if (bytes != null && relayClient?.sendFrame(bytes, physicalWidth, physicalHeight) == true) {
              lastRelaySentMs = System.currentTimeMillis()
            }
          }
        }
      }
    }

  private val projectionCallback =
    object : MediaProjection.Callback() {
      override fun onStop() {
        stopHosting()
      }
    }

  override fun onBind(intent: Intent?): IBinder? = null

  override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
    if (intent == null) {
      if (mediaProjection == null) {
        stopSelf()
      }
      return START_NOT_STICKY
    }
    when (intent.action) {
      ACTION_STOP -> {
        stopHosting()
        return START_NOT_STICKY
      }
      ACTION_WAKE -> {
        PowerWakeHelper.wakeScreen(this)
        updateAndBroadcastDeviceState()
        return START_NOT_STICKY
      }
      ACTION_CONFIGURE_RELAY -> {
        val enabled = intent.getBooleanExtra(EXTRA_RELAY_ENABLED, false)
        val url = intent.getStringExtra(EXTRA_RELAY_URL).orEmpty()
        val roomId = intent.getStringExtra(EXTRA_RELAY_ROOM_ID).orEmpty()
        relayClient?.configure(enabled, url, roomId, physicalWidth, physicalHeight)
        return START_NOT_STICKY
      }
      ACTION_START -> {
        val resultCode = intent.getIntExtra(EXTRA_RESULT_CODE, Activity.RESULT_CANCELED)
        @Suppress("DEPRECATION")
        val resultData: Intent? =
          if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            intent.getParcelableExtra(EXTRA_RESULT_DATA, Intent::class.java)
          } else {
            intent.getParcelableExtra(EXTRA_RESULT_DATA)
          }

        if (resultCode != Activity.RESULT_OK || resultData == null) {
          _hostState.update {
            it.copy(isHosting = false, errorMessage = "Screen capture permission denied.")
          }
          stopSelf()
          return START_NOT_STICKY
        }

        val relayEnabled = intent.getBooleanExtra(EXTRA_RELAY_ENABLED, false)
        val relayUrl = intent.getStringExtra(EXTRA_RELAY_URL).orEmpty()
        val relayRoomId = intent.getStringExtra(EXTRA_RELAY_ROOM_ID).orEmpty()

        val fgError = startForegroundNotification()
        if (fgError != null) {
          _hostState.update {
            it.copy(isHosting = false, errorMessage = "Cannot start screen sharing service: $fgError")
          }
          stopSelf()
          return START_NOT_STICKY
        }
        try {
          startCaptureAndServer(resultCode, resultData, relayEnabled, relayUrl, relayRoomId)
        } catch (e: Exception) {
          _hostState.update {
            it.copy(
              isHosting = false,
              errorMessage = "Screen capture failed: ${e.localizedMessage ?: e.javaClass.simpleName}",
            )
          }
          stopHosting()
        }
      }
    }
    return START_NOT_STICKY
  }

  private fun startForegroundNotification(): String? {
    return try {
      val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
      if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
        val channel =
          NotificationChannel(
            CHANNEL_ID,
            getString(R.string.cast_notification_channel),
            NotificationManager.IMPORTANCE_LOW,
          ).apply {
            lockscreenVisibility = Notification.VISIBILITY_PUBLIC
          }
        nm.createNotificationChannel(channel)
      }

      val openIntent =
        PendingIntent.getActivity(
          this,
          0,
          Intent(this, MainActivity::class.java),
          PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )

      val stopIntent =
        PendingIntent.getService(
          this,
          1,
          Intent(this, ScreenCastService::class.java).setAction(ACTION_STOP),
          PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )

      val notification: Notification =
        NotificationCompat.Builder(this, CHANNEL_ID)
          .setContentTitle(getString(R.string.cast_notification_title))
          .setContentText("Active in background & lock screen (Wi-Fi / Internet Relay)")
          .setSmallIcon(R.drawable.ic_cast_notification)
          .setContentIntent(openIntent)
          .addAction(0, "Stop Host", stopIntent)
          .setOngoing(true)
          .setCategory(NotificationCompat.CATEGORY_SERVICE)
          .setPriority(NotificationCompat.PRIORITY_LOW)
          .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
          .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
          .build()

      if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
        startForeground(
          NOTIFICATION_ID,
          notification,
          ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION,
        )
      } else {
        startForeground(NOTIFICATION_ID, notification)
      }
      null
    } catch (e: Exception) {
      e.localizedMessage ?: e.javaClass.simpleName
    }
  }

  private fun startCaptureAndServer(
    resultCode: Int,
    resultData: Intent,
    relayEnabled: Boolean,
    relayUrl: String,
    relayRoomId: String,
  ) {
    stopResourcesOnly()

    val (w, h, densityDpi) = PowerWakeHelper.readSafeDisplayMetrics(this)
    physicalWidth = w
    physicalHeight = h
    h264RecoveryAttempts = 0

    ensureWakeLocks()
    registerScreenStateReceiver()

    // Light by default: stream width <= 400px so frames stay small and
    // control feedback is fast; viewer Sharp button raises quality briefly.
    val scale = (400f / physicalWidth.coerceAtLeast(1)).coerceAtMost(0.42f)
    streamWidth = ((physicalWidth * scale).toInt().coerceAtLeast(240) / 2) * 2
    streamHeight = ((physicalHeight * scale).toInt().coerceAtLeast(320) / 2) * 2

    packedPixelBuffer = ByteBuffer.allocateDirect(streamWidth * streamHeight * 4)
    rowScratch = ByteArray(streamWidth * 4)

    val server =
      NativeScreenHttpServer(
        onRemoteInputLog = { msg ->
          _hostState.update { it.copy(lastInputEvent = msg) }
        },
        onStatsChanged = { clients, fps ->
          _hostState.update { it.copy(activeViewers = clients, fps = fps) }
        },
        onWakeRequested = {
          val ok = PowerWakeHelper.wakeScreen(this)
          updateAndBroadcastDeviceState()
          ok
        },
        deviceStateProvider = {
          PowerWakeHelper.isScreenInteractive(this) to PowerWakeHelper.isDeviceLocked(this)
        },
      )
    val port = server.start(8080)
    httpServer = server

    val relay =
      InternetRelayClient(
        onStateChanged = { relayState ->
          _hostState.update { it.copy(internetRelay = relayState) }
        },
        onRemoteInputLog = { msg ->
          _hostState.update { it.copy(lastInputEvent = msg) }
        },
        onFrameRequested = {
          val bytes = lastJpegBytes
          if (bytes != null &&
            relayClient?.sendFrame(bytes, physicalWidth, physicalHeight) == true
          ) {
            lastRelaySentMs = System.currentTimeMillis()
          }
        },
      )
    relay.setDeviceStateProvider {
      PowerWakeHelper.isScreenInteractive(this) to PowerWakeHelper.isDeviceLocked(this)
    }
    relay.setWakeRequestHandler {
      val ok = PowerWakeHelper.wakeScreen(this)
      updateAndBroadcastDeviceState()
      ok
    }
    relayClient = relay
    relay.configure(relayEnabled, relayUrl, relayRoomId, physicalWidth, physicalHeight)

    val thread = HandlerThread("TermuxCastCapture").apply { start() }
    captureThread = thread
    val handler = Handler(thread.looper)
    captureHandler = handler
    handler.postDelayed(keepaliveRunnable, 1500L)

    val mgr = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
    val projection = mgr.getMediaProjection(resultCode, resultData)
    if (projection == null) {
      _hostState.update {
        it.copy(isHosting = false, errorMessage = "Unable to obtain MediaProjection.")
      }
      stopHosting()
      return
    }
    mediaProjection = projection
    projection.registerCallback(projectionCallback, handler)

    // Capture media/game playback audio separately from the screen frames.
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q &&
      checkSelfPermission(android.Manifest.permission.RECORD_AUDIO) == android.content.pm.PackageManager.PERMISSION_GRANTED
    ) {
      audioStreamer = AudioPlaybackStreamer(
        projection = projection,
        onPacket = { packet -> relay.sendAudioPacket(packet) },
        onError = { message ->
          _hostState.update { it.copy(errorMessage = "Audio capture: $message") }
        },
      ).also { it.start() }
    } else {
      _hostState.update {
        it.copy(errorMessage = "Audio sharing is off. Allow the Microphone/Audio permission and restart screen sharing.")
      }
    }

    val reader = ImageReader.newInstance(streamWidth, streamHeight, PixelFormat.RGBA_8888, 2)
    imageReader = reader
    reader.setOnImageAvailableListener(
      { ir ->
        val now = System.currentTimeMillis()
        val image = ir.acquireLatestImage() ?: return@setOnImageAvailableListener
        try {
          val profile = currentEncodeProfile(relay)
          // H.264 carries live video; JPEG is only fallback/local, so
          // encode it at ~2 FPS to save CPU/bandwidth for commands.
          val interval = if (h264Active) maxOf(profile.frameIntervalMs, 500L) else profile.frameIntervalMs
          val needJpeg = (now - lastEncodedMs >= interval) || lastJpegBytes == null
          val h264 = h264Encoder?.takeIf { h264Active }
          if (!needJpeg && h264 == null) {
            return@setOnImageAvailableListener
          }

          val packed = packImageToRgba(image) ?: return@setOnImageAvailableListener
          if (h264 != null) {
            val needed = streamWidth * streamHeight * 4
            val rgbaCopy =
              h264RgbaScratch?.takeIf { it.size == needed }
                ?: ByteArray(needed).also { h264RgbaScratch = it }
            packed.rewind()
            packed.get(rgbaCopy, 0, needed)
            h264.submitRgbaFrame(rgbaCopy, streamWidth, streamHeight, image.timestamp)
          }

          if (needJpeg) {
            lastEncodedMs = now
            val jpegBytes = encodePackedToJpeg(packed, profile)
            lastJpegBytes = jpegBytes
            server.updateFrame(jpegBytes, physicalWidth, physicalHeight)
            if (relay.sendFrame(jpegBytes, physicalWidth, physicalHeight)) {
              lastRelaySentMs = now
            }
          }
        } catch (e: Exception) {
          _hostState.update {
            it.copy(errorMessage = "Frame capture error: ${e.localizedMessage ?: e.javaClass.simpleName}")
          }
        } finally {
          image.close()
        }
      },
      handler,
    )

    // Single VirtualDisplay per MediaProjection (Android 14+ forbids calling
    // createVirtualDisplay() more than once on the same projection token).
    virtualDisplay =
      projection.createVirtualDisplay(
        "TermuxCastDisplay",
        streamWidth,
        streamHeight,
        densityDpi,
        DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
        reader.surface,
        null,
        handler,
      )

    // H.264 encoder shares the same ImageReader frames via YUV420 byte buffers.
    startH264Encoder()

    val initialScreenOn = PowerWakeHelper.isScreenInteractive(this)
    val initialLocked = PowerWakeHelper.isDeviceLocked(this)
    _hostState.update {
      it.copy(
        isHosting = true,
        port = port,
        screenWidth = physicalWidth,
        screenHeight = physicalHeight,
        fps = 0f,
        activeViewers = 0,
        errorMessage = null,
        isScreenOn = initialScreenOn,
        isDeviceLocked = initialLocked,
        wakeLockActive = cpuWakeLock?.isHeld == true,
      )
    }
    relay.sendDeviceState(initialScreenOn, initialLocked)
  }

  private fun startH264Encoder() {
    val relay = relayClient ?: return
    runCatching { h264Encoder?.stop() }
    h264Encoder = null
    h264Active = false

    val enc = H264ScreenEncoder(
      streamWidth,
      streamHeight,
      onPacket = { pkt -> relay.sendVideoPacket(pkt) },
      onError = { msg ->
        h264Active = false
        _hostState.update { it.copy(errorMessage = "H264 off, JPEG fallback: $msg") }
      },
    )
    if (enc.start()) {
      h264Encoder = enc
      h264Active = true
      h264WasStarted = true
      relay.setKeyframeRequestHandler { enc.requestKeyframe() }
    }
  }

  private fun ensureWakeLocks() {
    runCatching {
      val pm = getSystemService(Context.POWER_SERVICE) as? PowerManager
      if (pm != null) {
        val wl =
          cpuWakeLock
            ?: pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, CPU_WAKE_TAG).apply {
              setReferenceCounted(false)
              cpuWakeLock = this
            }
        wl.acquire(CPU_WAKE_TIMEOUT_MS)
        lastWakeRenewMs = System.currentTimeMillis()
      }
    }
    runCatching {
      val wm = applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
      if (wm != null) {
        @Suppress("DEPRECATION")
        val mode =
          if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            WifiManager.WIFI_MODE_FULL_LOW_LATENCY
          } else {
            WifiManager.WIFI_MODE_FULL_HIGH_PERF
          }
        val lock =
          wifiLock
            ?: wm.createWifiLock(mode, WIFI_WAKE_TAG).apply {
              setReferenceCounted(false)
              wifiLock = this
            }
        if (!lock.isHeld) {
          lock.acquire()
        }
      }
    }
    _hostState.update { it.copy(wakeLockActive = cpuWakeLock?.isHeld == true) }
  }

  private fun releaseWakeLocks() {
    runCatching {
      cpuWakeLock?.let { if (it.isHeld) it.release() }
    }
    cpuWakeLock = null
    runCatching {
      wifiLock?.let { if (it.isHeld) it.release() }
    }
    wifiLock = null
  }

  private fun registerScreenStateReceiver() {
    if (screenReceiverRegistered) return
    val filter =
      IntentFilter().apply {
        addAction(Intent.ACTION_SCREEN_ON)
        addAction(Intent.ACTION_SCREEN_OFF)
        addAction(Intent.ACTION_USER_PRESENT)
      }
    runCatching {
      ContextCompat.registerReceiver(
        this,
        screenStateReceiver,
        filter,
        ContextCompat.RECEIVER_NOT_EXPORTED,
      )
      screenReceiverRegistered = true
    }
  }

  private fun unregisterScreenStateReceiver() {
    if (!screenReceiverRegistered) return
    runCatching { unregisterReceiver(screenStateReceiver) }
    screenReceiverRegistered = false
  }

  private fun updateAndBroadcastDeviceState(
    screenOn: Boolean = PowerWakeHelper.isScreenInteractive(this),
    locked: Boolean = PowerWakeHelper.isDeviceLocked(this),
  ) {
    _hostState.update {
      it.copy(
        isScreenOn = screenOn,
        isDeviceLocked = locked,
        wakeLockActive = cpuWakeLock?.isHeld == true,
      )
    }
    relayClient?.sendDeviceState(screenOn, locked)
  }

  /**
   * Encode profile for the next frame. One JPEG feeds both the local HTTP
   * server and the internet relay, so the relay's adaptive profile only
   * drives encoding while relay viewers are actually connected; with the
   * relay off/idle, local viewers keep the default 40 ms (~25 FPS) / q60 /
   * full stream size instead of being dragged down by relay RTT.
   * Takeover state surfaces to the host UI via lastInputEvent (the relay
   * client's control_state log) and InternetRelayState.controlOwner.
   */
  private fun currentEncodeProfile(relay: InternetRelayClient): AdaptiveEncodeProfile {
    val relayState = _hostState.value.internetRelay
    return if (
      relayState.enabled &&
        relayState.status == RelayConnectionStatus.CONNECTED &&
        relayState.viewerCount > 0
    ) {
      relay.adaptiveProfile()
    } else {
      LOCAL_DEFAULT_PROFILE
    }
  }

  private fun packImageToRgba(image: Image): ByteBuffer? {
    val plane = image.planes.firstOrNull() ?: return null
    val srcBuffer = plane.buffer
    val pixelStride = plane.pixelStride
    val rowStride = plane.rowStride
    val rowByteCount = streamWidth * pixelStride
    val totalBytes = streamWidth * streamHeight * 4

    val packed =
      packedPixelBuffer?.takeIf { it.capacity() >= totalBytes }
        ?: ByteBuffer.allocateDirect(totalBytes).also {
          packedPixelBuffer = it
        }
    packed.clear()

    if (rowStride == rowByteCount && srcBuffer.capacity() >= totalBytes) {
      val dup = srcBuffer.duplicate()
      dup.position(0)
      dup.limit(totalBytes)
      packed.put(dup)
    } else {
      val scratch =
        rowScratch?.takeIf { it.size >= rowByteCount }
          ?: ByteArray(rowByteCount).also { rowScratch = it }
      for (row in 0 until streamHeight) {
        val rowOffset = row * rowStride
        if (rowOffset >= srcBuffer.limit()) break
        srcBuffer.position(rowOffset)
        val toRead = minOf(rowByteCount, srcBuffer.remaining(), totalBytes - packed.position())
        if (toRead <= 0) break
        srcBuffer.get(scratch, 0, toRead)
        packed.put(scratch, 0, toRead)
      }
    }

    packed.rewind()
    return packed
  }

  private fun encodePackedToJpeg(packed: ByteBuffer, profile: AdaptiveEncodeProfile): ByteArray {
    packed.rewind()
    // Reuse the capture bitmap across frames (capture thread only).
    val bitmap =
      captureBitmap?.takeIf {
        !it.isRecycled && it.width == streamWidth && it.height == streamHeight
      }
        ?: Bitmap.createBitmap(streamWidth, streamHeight, Bitmap.Config.ARGB_8888).also {
          captureBitmap = it
        }
    bitmap.copyPixelsFromBuffer(packed)

    // Downscale before JPEG when the adaptive profile asks for it (bad
    // relay link): smaller frames drain faster and cut control lag.
    val toEncode =
      if (profile.encodeScale < 0.999f) {
        val targetWidth =
          ((streamWidth * profile.encodeScale).toInt().coerceAtLeast(2) / 2) * 2
        val targetHeight =
          ((streamHeight * profile.encodeScale).toInt().coerceAtLeast(2) / 2) * 2
        val scaled =
          scaledBitmap?.takeIf {
            !it.isRecycled && it.width == targetWidth && it.height == targetHeight
          }
            ?: Bitmap.createBitmap(targetWidth, targetHeight, Bitmap.Config.ARGB_8888).also {
              scaledBitmap = it
            }
        scaleCanvas.setBitmap(scaled)
        scaleDstRect.set(0f, 0f, targetWidth.toFloat(), targetHeight.toFloat())
        scaleCanvas.drawBitmap(bitmap, null, scaleDstRect, scalePaint)
        scaled
      } else {
        bitmap
      }

    jpegOut.reset()
    toEncode.compress(Bitmap.CompressFormat.JPEG, profile.jpegQuality, jpegOut)
    return jpegOut.toByteArray()
  }

  private fun stopResourcesOnly() {
    unregisterScreenStateReceiver()
    releaseWakeLocks()
    captureHandler?.removeCallbacks(keepaliveRunnable)
    runCatching { audioStreamer?.stop() }
    audioStreamer = null
    runCatching { h264Encoder?.stop() }
    h264Encoder = null
    h264Active = false
    h264WasStarted = false
    h264RecoveryAttempts = 0
    runCatching { virtualDisplay?.release() }
    virtualDisplay = null
    runCatching { imageReader?.close() }
    imageReader = null
    runCatching { mediaProjection?.unregisterCallback(projectionCallback) }
    runCatching { mediaProjection?.stop() }
    mediaProjection = null
    runCatching { captureThread?.quitSafely() }
    captureThread = null
    captureHandler = null
    runCatching { httpServer?.stop() }
    httpServer = null
    runCatching { relayClient?.disconnect() }
    relayClient = null
    lastJpegBytes = null
    packedPixelBuffer = null
    rowScratch = null
    h264RgbaScratch = null
    // Drop (don't recycle) reusable bitmaps: this runs off the capture
    // thread; see field comment. GC reclaims the pixel memory.
    captureBitmap = null
    scaledBitmap = null
    lastEncodedMs = 0L
    lastRelaySentMs = 0L
  }

  private fun stopHosting() {
    stopResourcesOnly()
    _hostState.update {
      it.copy(
        isHosting = false,
        fps = 0f,
        activeViewers = 0,
        internetRelay = InternetRelayState(),
        wakeLockActive = false,
      )
    }
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
      stopForeground(STOP_FOREGROUND_REMOVE)
    } else {
      @Suppress("DEPRECATION") stopForeground(true)
    }
    stopSelf()
  }

  override fun onDestroy() {
    stopResourcesOnly()
    _hostState.update {
      it.copy(
        isHosting = false,
        fps = 0f,
        activeViewers = 0,
        internetRelay = InternetRelayState(),
        wakeLockActive = false,
      )
    }
    super.onDestroy()
  }

  companion object {
    const val ACTION_START = "com.example.service.ACTION_START_CAST"
    const val ACTION_STOP = "com.example.service.ACTION_STOP_CAST"
    const val ACTION_WAKE = "com.example.service.ACTION_WAKE_DEVICE"
    const val ACTION_CONFIGURE_RELAY = "com.example.service.ACTION_CONFIGURE_RELAY"
    const val EXTRA_RESULT_CODE = "result_code"
    const val EXTRA_RESULT_DATA = "result_data"
    const val EXTRA_RELAY_ENABLED = "relay_enabled"
    const val EXTRA_RELAY_URL = "relay_url"
    const val EXTRA_RELAY_ROOM_ID = "relay_room_id"
    private const val CHANNEL_ID = "termuxcast_host_channel"
    private const val NOTIFICATION_ID = 4201
    private const val CPU_WAKE_TAG = "TermuxCast::CastCpuLock"
    private const val WIFI_WAKE_TAG = "TermuxCast::CastWifiLock"
    private const val CPU_WAKE_TIMEOUT_MS = 30L * 60L * 1000L
    private const val CPU_WAKE_RENEW_INTERVAL_MS = 10L * 60L * 1000L
    private const val MAX_H264_RECOVERY_ATTEMPTS = 3

    /** Local-only / relay-idle encode default: 40 ms (~25 FPS), q60, 1.0x. */
    private val LOCAL_DEFAULT_PROFILE =
      AdaptiveEncodeProfile(frameIntervalMs = 40L, jpegQuality = 60, encodeScale = 1.0f)

    private val _hostState = MutableStateFlow(NativeHostState())
    val hostState: StateFlow<NativeHostState> = _hostState.asStateFlow()
  }
}
