package com.example.service

import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.HandlerThread
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Hardware H.264 encoder fed from RGBA frames captured by a single
 * ImageReader VirtualDisplay.
 *
 * Why Buffer/YUV input instead of createInputSurface() with a second
 * VirtualDisplay: Android 14+ forbids calling MediaProjection.createVirtualDisplay()
 * more than once per consent token and throws SecurityException immediately.
 * Sharing one ImageReader VirtualDisplay feeds both JPEG (local server /
 * fallback) and H.264 (WebCodecs relay viewer) with zero SecurityException.
 *
 * Wire format per packet (binary WebSocket, relay forwards untouched):
 *   "TCH1" magic (4) | kind (1: 0=delta,1=key,2=config) |
 *   ptsUs int64 LE | width uint16 LE | height uint16 LE | Annex-B NAL bytes
 */
class H264ScreenEncoder(
  val width: Int,
  val height: Int,
  private val onPacket: (ByteArray) -> Boolean,
  private val onError: (String) -> Unit,
) {
  private var codec: MediaCodec? = null
  private var thread: HandlerThread? = null
  private var handler: Handler? = null
  private var colorFormat: Int = MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Flexible
  @Volatile private var running = false
  @Volatile private var configBytes: ByteArray? = null
  @Volatile private var startPtsUs: Long = -1L

  private val inputLock = Any()
  private var latestRgba: ByteArray? = null
  private var pendingRgba: ByteArray? = null
  private var latestPtsUs: Long = 0L
  private val drainScheduled = AtomicBoolean(false)

  private val encodeRunnable =
    object : Runnable {
      override fun run() {
        drainScheduled.set(false)
        if (!running) return
        val frame: ByteArray
        val ptsUs: Long
        synchronized(inputLock) {
          val src = pendingRgba ?: return
          frame = src
          ptsUs = latestPtsUs
          pendingRgba = null
        }
        try {
          encodeAndDrain(frame, ptsUs)
        } catch (e: Exception) {
          onError(e.localizedMessage ?: "H264 encode error")
          stopInternal()
        }
      }
    }

  /** Starts the H.264 encoder in byte-buffer YUV420 mode. Returns true on success. */
  fun start(): Boolean {
    return try {
      val safeW = (width.coerceAtLeast(2) / 2) * 2
      val safeH = (height.coerceAtLeast(2) / 2) * 2
      val c = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
      val chosenColorFormat = pickYuvColorFormat(c)
      colorFormat = chosenColorFormat

      val format =
        MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, safeW, safeH).apply {
          setInteger(MediaFormat.KEY_COLOR_FORMAT, chosenColorFormat)
          setInteger(MediaFormat.KEY_BIT_RATE, BITRATE)
          setInteger(MediaFormat.KEY_FRAME_RATE, FPS)
          setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 2)
          if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            setInteger(MediaFormat.KEY_PRIORITY, 0)
          }
          if (Build.VERSION.SDK_INT >= 30) {
            runCatching { setInteger(MediaFormat.KEY_LOW_LATENCY, 1) }
          }
          if (Build.VERSION.SDK_INT >= 29) {
            runCatching { setInteger(MediaFormat.KEY_MAX_B_FRAMES, 0) }
          }
        }

      c.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
      c.start()

      val t = HandlerThread("TermuxCastH264").apply { start() }
      codec = c
      thread = t
      handler = Handler(t.looper)
      running = true
      startPtsUs = -1L
      requestKeyframe()
      true
    } catch (e: Exception) {
      onError(e.localizedMessage ?: "H264 encoder unavailable")
      stop()
      false
    }
  }

  /** Non-blocking frame submission from the ImageReader capture thread. */
  fun submitRgbaFrame(rgba: ByteArray, srcWidth: Int, srcHeight: Int, timestampNs: Long) {
    if (!running) return
    val expected = width * height * 4
    if (srcWidth != width || srcHeight != height || rgba.size < expected) return
    val h = handler ?: return
    synchronized(inputLock) {
      val dst = latestRgba?.takeIf { it.size == expected } ?: ByteArray(expected).also { latestRgba = it }
      System.arraycopy(rgba, 0, dst, 0, expected)
      pendingRgba = dst
      latestPtsUs = timestampNs / 1_000L
    }
    if (drainScheduled.compareAndSet(false, true)) {
      h.post(encodeRunnable)
    }
  }

  fun requestKeyframe() {
    val c = codec ?: return
    if (!running) return
    runCatching {
      c.setParameters(
        Bundle().apply {
          putInt(MediaCodec.PARAMETER_KEY_REQUEST_SYNC_FRAME, 0)
        }
      )
    }
  }

  private fun pickYuvColorFormat(codec: MediaCodec): Int {
    return runCatching {
      val caps = codec.codecInfo.getCapabilitiesForType(MediaFormat.MIMETYPE_VIDEO_AVC)
      val formats = caps.colorFormats.toSet()
      when {
        MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Flexible in formats ->
          MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Flexible
        MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420SemiPlanar in formats ->
          MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420SemiPlanar
        MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Planar in formats ->
          MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Planar
        else -> MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Flexible
      }
    }.getOrDefault(MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Flexible)
  }

  private fun encodeAndDrain(rgba: ByteArray, rawPtsUs: Long) {
    val c = codec ?: return
    val inIndex = c.dequeueInputBuffer(0L)
    if (inIndex >= 0) {
      val inputImage = runCatching { c.getInputImage(inIndex) }.getOrNull()
      val yuvSize =
        if (inputImage != null) {
          try {
            rgbaToYuvImage(rgba, width, height, inputImage)
          } finally {
            runCatching { inputImage.close() }
          }
          0
        } else {
          val buf = c.getInputBuffer(inIndex)
          if (buf != null) {
            rgbaToYuvBuffer(rgba, width, height, buf, colorFormat)
          } else {
            0
          }
        }
      val pts =
        if (startPtsUs < 0L) {
          startPtsUs = rawPtsUs
          0L
        } else {
          (rawPtsUs - startPtsUs).coerceAtLeast(0L)
        }
      val sizeToQueue = if (inputImage != null) width * height * 3 / 2 else yuvSize
      c.queueInputBuffer(inIndex, 0, sizeToQueue, pts, 0)
    }

    val info = MediaCodec.BufferInfo()
    var loopGuard = 0
    while (running && loopGuard++ < 8) {
      val outIndex = c.dequeueOutputBuffer(info, 0L)
      when {
        outIndex == MediaCodec.INFO_TRY_AGAIN_LATER -> break
        outIndex == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> emitFormatConfig(c.outputFormat)
        outIndex >= 0 -> {
          try {
            if (info.size > 0) {
              val buf = c.getOutputBuffer(outIndex)
              if (buf != null) {
                buf.position(info.offset)
                buf.limit(info.offset + info.size)
                val data = ByteArray(info.size)
                buf.get(data)
                val isConfig = info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG != 0
                val isKey = info.flags and MediaCodec.BUFFER_FLAG_KEY_FRAME != 0
                if (isConfig) {
                  configBytes = data
                  onPacket(packet(KIND_CONFIG, info.presentationTimeUs, data))
                } else {
                  val payload =
                    if (isKey && configBytes != null && !containsSps(data)) {
                      configBytes!! + data
                    } else data
                  onPacket(
                    packet(if (isKey) KIND_KEY else KIND_DELTA, info.presentationTimeUs, payload)
                  )
                }
              }
            }
          } finally {
            runCatching { c.releaseOutputBuffer(outIndex, false) }
          }
        }
      }
    }
  }

  private fun emitFormatConfig(format: MediaFormat) {
    runCatching {
      val csd0 = format.getByteBuffer("csd-0")
      val csd1 = format.getByteBuffer("csd-1")
      if (csd0 != null) {
        val parts = mutableListOf<ByteArray>()
        for (b in listOfNotNull(csd0, csd1)) {
          val dup = b.duplicate()
          val arr = ByteArray(dup.remaining())
          dup.get(arr)
          parts.add(ensureAnnexB(arr))
        }
        val cfg = parts.reduce { a, b -> a + b }
        configBytes = cfg
        onPacket(packet(KIND_CONFIG, 0L, cfg))
      }
    }
  }

  /** Fill a MediaCodec YUV_420_888 input Image respecting arbitrary plane strides. */
  private fun rgbaToYuvImage(rgba: ByteArray, w: Int, h: Int, image: android.media.Image) {
    val planes = image.planes
    if (planes.size < 3) return
    val yBuf = planes[0].buffer
    val uBuf = planes[1].buffer
    val vBuf = planes[2].buffer
    val yRowStride = planes[0].rowStride
    val yPixelStride = planes[0].pixelStride
    val uRowStride = planes[1].rowStride
    val uPixelStride = planes[1].pixelStride
    val vRowStride = planes[2].rowStride
    val vPixelStride = planes[2].pixelStride

    var j = 0
    while (j < h) {
      val yRowOffset = j * yRowStride
      val uvRowOffsetU = (j shr 1) * uRowStride
      val uvRowOffsetV = (j shr 1) * vRowStride
      val evenRow = (j and 1) == 0
      var i = 0
      val rowRgbaBase = j * w * 4
      while (i < w) {
        val idx = rowRgbaBase + (i shl 2)
        val r = rgba[idx].toInt() and 0xFF
        val g = rgba[idx + 1].toInt() and 0xFF
        val b = rgba[idx + 2].toInt() and 0xFF

        val yVal = (((66 * r + 129 * g + 25 * b + 128) shr 8) + 16).coerceIn(0, 255)
        yBuf.put(yRowOffset + i * yPixelStride, yVal.toByte())

        if (evenRow && (i and 1) == 0) {
          val uvCol = i shr 1
          val uVal = (((-38 * r - 74 * g + 112 * b + 128) shr 8) + 128).coerceIn(0, 255)
          val vVal = (((112 * r - 94 * g - 18 * b + 128) shr 8) + 128).coerceIn(0, 255)
          val uPos = uvRowOffsetU + uvCol * uPixelStride
          val vPos = uvRowOffsetV + uvCol * vPixelStride
          if (uPos < uBuf.capacity()) uBuf.put(uPos, uVal.toByte())
          if (vPos < vBuf.capacity()) vBuf.put(vPos, vVal.toByte())
        }
        i++
      }
      j++
    }
  }

  /** Fallback when getInputImage() is null: writes NV12 (semi-planar) or I420 (planar). */
  private fun rgbaToYuvBuffer(
    rgba: ByteArray,
    w: Int,
    h: Int,
    buf: ByteBuffer,
    fmt: Int,
  ): Int {
    val frameSize = w * h
    val chromaSize = frameSize / 4
    val total = frameSize + chromaSize * 2
    if (buf.capacity() < total) return 0
    buf.clear()
    val semiPlanar = fmt == MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420SemiPlanar
    var yPos = 0
    var uPos = frameSize
    var vPos = frameSize + chromaSize
    var uvPos = frameSize
    var j = 0
    while (j < h) {
      val evenRow = (j and 1) == 0
      val rowRgbaBase = j * w * 4
      var i = 0
      while (i < w) {
        val idx = rowRgbaBase + (i shl 2)
        val r = rgba[idx].toInt() and 0xFF
        val g = rgba[idx + 1].toInt() and 0xFF
        val b = rgba[idx + 2].toInt() and 0xFF
        val yVal = (((66 * r + 129 * g + 25 * b + 128) shr 8) + 16).coerceIn(0, 255)
        buf.put(yPos++, yVal.toByte())
        if (evenRow && (i and 1) == 0) {
          val uVal = (((-38 * r - 74 * g + 112 * b + 128) shr 8) + 128).coerceIn(0, 255)
          val vVal = (((112 * r - 94 * g - 18 * b + 128) shr 8) + 128).coerceIn(0, 255)
          if (semiPlanar) {
            buf.put(uvPos++, uVal.toByte())
            buf.put(uvPos++, vVal.toByte())
          } else {
            buf.put(uPos++, uVal.toByte())
            buf.put(vPos++, vVal.toByte())
          }
        }
        i++
      }
      j++
    }
    return total
  }

  private fun containsSps(data: ByteArray): Boolean {
    for (i in 0 until minOf(data.size - 4, 64)) {
      if (data[i].toInt() == 0 && data[i + 1].toInt() == 0 &&
        ((data[i + 2].toInt() == 1 && (data[i + 3].toInt() and 0x1f) == 7) ||
          (data[i + 2].toInt() == 0 && data[i + 3].toInt() == 1 &&
            i + 4 < data.size && (data[i + 4].toInt() and 0x1f) == 7))) return true
    }
    return false
  }

  private fun ensureAnnexB(data: ByteArray): ByteArray =
    if (data.size >= 3 && data[0].toInt() == 0 && data[1].toInt() == 0) data
    else byteArrayOf(0, 0, 0, 1) + data

  private fun packet(kind: Int, ptsUs: Long, payload: ByteArray): ByteArray {
    val out = ByteBuffer.allocate(HEADER_SIZE + payload.size).order(ByteOrder.LITTLE_ENDIAN)
    out.put(MAGIC)
    out.put(kind.toByte())
    out.putLong(ptsUs)
    out.putShort(width.toShort())
    out.putShort(height.toShort())
    out.put(payload)
    return out.array()
  }

  private fun stopInternal() {
    running = false
    drainScheduled.set(false)
    synchronized(inputLock) { pendingRgba = null }
    runCatching { codec?.stop() }
    runCatching { codec?.release() }
    codec = null
    runCatching { thread?.quitSafely() }
    thread = null
    handler = null
  }

  fun stop() {
    val h = handler
    val t = thread
    running = false
    synchronized(inputLock) { pendingRgba = null }
    if (h != null && t != null && Thread.currentThread() !== t && t.isAlive) {
      val latch = java.util.concurrent.CountDownLatch(1)
      h.post {
        stopInternal()
        latch.countDown()
      }
      runCatching { latch.await(500L, java.util.concurrent.TimeUnit.MILLISECONDS) }
    } else {
      stopInternal()
    }
  }

  companion object {
    val MAGIC = byteArrayOf('T'.code.toByte(), 'C'.code.toByte(), 'H'.code.toByte(), '1'.code.toByte())
    const val HEADER_SIZE = 4 + 1 + 8 + 2 + 2
    const val KIND_DELTA = 0
    const val KIND_KEY = 1
    const val KIND_CONFIG = 2
    private const val BITRATE = 1_200_000
    private const val FPS = 24
  }
}
