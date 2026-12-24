package com.example.service

import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.view.Surface
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Hardware H.264 encoder fed directly by a VirtualDisplay surface.
 *
 * Wire format per packet (binary WebSocket, relay forwards untouched):
 *   "TCH1" magic (4) | kind (1: 0=delta,1=key,2=config) |
 *   ptsUs int64 LE | width uint16 LE | height uint16 LE | Annex-B NAL bytes
 * Config packets carry SPS+PPS. Key packets also prepend SPS+PPS so a
 * viewer can start decoding from any keyframe.
 */
class H264ScreenEncoder(
  val width: Int,
  val height: Int,
  private val onPacket: (ByteArray) -> Boolean,
  private val onError: (String) -> Unit,
) {
  private var codec: MediaCodec? = null
  private var thread: HandlerThread? = null
  @Volatile private var running = false
  @Volatile private var configBytes: ByteArray? = null
  @Volatile private var keyframeRequested = true

  fun requestKeyframe() {
    keyframeRequested = true
    runCatching {
      codec?.setParameters(
        android.os.Bundle().apply {
          putInt(MediaCodec.PARAMETER_KEY_REQUEST_SYNC_FRAME, 0)
        })
    }
  }

  /** Creates encoder + input surface; caller mirrors VirtualDisplay onto it. */
  fun start(): Surface? {
    return try {
      val format =
        MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, width, height).apply {
          setInteger(
            MediaFormat.KEY_COLOR_FORMAT,
            MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
          setInteger(MediaFormat.KEY_BIT_RATE, BITRATE)
          setInteger(MediaFormat.KEY_FRAME_RATE, FPS)
          setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 2)
          if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            setInteger(MediaFormat.KEY_PROFILE, MediaCodecInfo.CodecProfileLevel.AVCProfileBaseline)
            setInteger(MediaFormat.KEY_LEVEL, MediaCodecInfo.CodecProfileLevel.AVCLevel31)
          }
          if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            // Realtime priority + low latency where the encoder supports it.
            setInteger(MediaFormat.KEY_PRIORITY, 0)
            setFloat(MediaFormat.KEY_OPERATING_RATE, FPS.toFloat())
          }
          if (Build.VERSION.SDK_INT >= 30) {
            runCatching { setInteger(MediaFormat.KEY_LOW_LATENCY, 1) }
          }
          // No B-frames: they add reorder delay.
          if (Build.VERSION.SDK_INT >= 29) {
            runCatching { setInteger(MediaFormat.KEY_MAX_B_FRAMES, 0) }
          }
        }
      val c = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
      c.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
      val surface = c.createInputSurface()
      val t = HandlerThread("TermuxCastH264").apply { start() }
      thread = t
      c.setCallback(
        object : MediaCodec.Callback() {
          override fun onInputBufferAvailable(codec: MediaCodec, index: Int) {}
          override fun onOutputBufferAvailable(
            codec: MediaCodec,
            index: Int,
            info: MediaCodec.BufferInfo,
          ) {
            try {
              if (!running || info.size <= 0) return
              val buf = codec.getOutputBuffer(index) ?: return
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
                  packet(if (isKey) KIND_KEY else KIND_DELTA, info.presentationTimeUs, payload))
              }
            } catch (e: Exception) {
              onError(e.localizedMessage ?: "H264 output error")
            } finally {
              runCatching { codec.releaseOutputBuffer(index, false) }
            }
          }
          override fun onError(codec: MediaCodec, e: MediaCodec.CodecException) {
            onError(e.localizedMessage ?: "H264 codec error")
          }
          override fun onOutputFormatChanged(codec: MediaCodec, format: MediaFormat) {
            // csd-0/csd-1 hold SPS/PPS on some encoders.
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
        },
        Handler(t.looper),
      )
      codec = c
      running = true
      c.start()
      requestKeyframe()
      surface
    } catch (e: Exception) {
      onError(e.localizedMessage ?: "H264 encoder unavailable")
      stop()
      null
    }
  }

  private fun containsSps(data: ByteArray): Boolean {
    // Annex-B start code followed by NAL type 7.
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

  fun stop() {
    running = false
    runCatching { codec?.stop() }
    runCatching { codec?.release() }
    codec = null
    runCatching { thread?.quitSafely() }
    thread = null
  }

  companion object {
    val MAGIC = byteArrayOf('T'.code.toByte(), 'C'.code.toByte(), 'H'.code.toByte(), '1'.code.toByte())
    const val HEADER_SIZE = 4 + 1 + 8 + 2 + 2
    const val KIND_DELTA = 0
    const val KIND_KEY = 1
    const val KIND_CONFIG = 2
    private const val BITRATE = 1_400_000
    private const val FPS = 30
  }
}
