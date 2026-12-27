package com.example.service

import android.app.KeyguardManager
import android.content.Context
import android.hardware.display.DisplayManager
import android.os.Build
import android.os.PowerManager
import android.util.DisplayMetrics
import android.view.Display
import android.view.WindowManager

/**
 * Helpers for keeping TermuxCast responsive when the phone is locked or its
 * display is turned off, and for waking the screen remotely on demand.
 */
object PowerWakeHelper {

  private const val WAKE_TAG = "TermuxCast::RemoteWake"

  /**
   * Safe display-size reader that works from ANY context (Application, Service,
   * or Activity) on Android 7–16 without throwing on non-visual WindowManager
   * contexts.
   */
  fun readSafeDisplayMetrics(context: Context): Triple<Int, Int, Int> {
    val resDm = context.resources.displayMetrics
    val fallbackW = resDm.widthPixels.takeIf { it > 0 } ?: 1080
    val fallbackH = resDm.heightPixels.takeIf { it > 0 } ?: 2400
    val fallbackDpi = resDm.densityDpi.takeIf { it > 0 } ?: 420
    return runCatching {
      val dm = context.getSystemService(Context.DISPLAY_SERVICE) as? DisplayManager
      val display = dm?.getDisplay(Display.DEFAULT_DISPLAY) ?: return@runCatching Triple(
        fallbackW,
        fallbackH,
        fallbackDpi,
      )
      if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
        val displayCtx = context.createDisplayContext(display)
        val wm = displayCtx.getSystemService(WindowManager::class.java)
        val bounds = wm?.maximumWindowMetrics?.bounds
        val dpi = displayCtx.resources.displayMetrics.densityDpi.takeIf { it > 0 } ?: fallbackDpi
        if (bounds != null && bounds.width() > 0 && bounds.height() > 0) {
          return@runCatching Triple(bounds.width(), bounds.height(), dpi)
        }
      }
      val out = DisplayMetrics()
      @Suppress("DEPRECATION")
      display.getRealMetrics(out)
      if (out.widthPixels > 0 && out.heightPixels > 0) {
        Triple(out.widthPixels, out.heightPixels, out.densityDpi.takeIf { it > 0 } ?: fallbackDpi)
      } else {
        Triple(fallbackW, fallbackH, fallbackDpi)
      }
    }.getOrDefault(Triple(fallbackW, fallbackH, fallbackDpi))
  }

  fun isScreenInteractive(context: Context): Boolean {
    return runCatching {
      val pm = context.getSystemService(Context.POWER_SERVICE) as? PowerManager
      pm?.isInteractive ?: true
    }.getOrDefault(true)
  }

  fun isDeviceLocked(context: Context): Boolean {
    return runCatching {
      val km = context.getSystemService(Context.KEYGUARD_SERVICE) as? KeyguardManager
      km?.isKeyguardLocked ?: false
    }.getOrDefault(false)
  }

  fun isIgnoringBatteryOptimizations(context: Context): Boolean {
    return runCatching {
      val pm = context.getSystemService(Context.POWER_SERVICE) as? PowerManager
      pm?.isIgnoringBatteryOptimizations(context.packageName) ?: true
    }.getOrDefault(true)
  }

  /**
   * Turn the display on from a background/foreground service when the device
   * is asleep so the lock screen becomes visible and accepts remote gestures.
   * Uses a timed wake lock so it can never leak or keep the screen on forever.
   */
  @Suppress("DEPRECATION")
  fun wakeScreen(context: Context, holdMs: Long = 3_000L): Boolean {
    return runCatching {
      val pm = context.getSystemService(Context.POWER_SERVICE) as? PowerManager ?: return false
      if (pm.isInteractive) return true
      val wl =
        pm.newWakeLock(
          PowerManager.SCREEN_BRIGHT_WAKE_LOCK or
            PowerManager.ACQUIRE_CAUSES_WAKEUP or
            PowerManager.ON_AFTER_RELEASE,
          WAKE_TAG,
        )
      wl.setReferenceCounted(false)
      wl.acquire(holdMs.coerceIn(500L, 10_000L))
      true
    }.getOrDefault(false)
  }
}
