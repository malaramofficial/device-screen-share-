package com.example.service

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.graphics.Path
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.os.Bundle
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

class RemoteControlAccessibilityService : AccessibilityService() {

  private val mainHandler = Handler(Looper.getMainLooper())

  override fun onServiceConnected() {
    super.onServiceConnected()
    instance = this
    _isConnected.value = true
  }

  override fun onAccessibilityEvent(event: AccessibilityEvent?) {
    // No event processing required; service is used purely for global gesture & action dispatch.
  }

  override fun onInterrupt() {
    // No ongoing feedback to interrupt.
  }

  override fun onDestroy() {
    super.onDestroy()
    if (instance === this) {
      instance = null
    }
    _isConnected.value = false
  }

  fun performTap(x: Float, y: Float, onDone: ((Boolean) -> Unit)? = null): Boolean {
    val safeX = x.coerceAtLeast(0f)
    val safeY = y.coerceAtLeast(0f)
    val path = Path().apply { moveTo(safeX, safeY) }
    val stroke = GestureDescription.StrokeDescription(path, 0L, 45L)
    val gesture = GestureDescription.Builder().addStroke(stroke).build()
    dispatchWithWake(gesture, onDone)
    return true
  }

  /** If the display is off, wake it first and give the compositor a brief
   * moment to light up; otherwise Android silently drops gestures. */
  private fun dispatchWithWake(
    gesture: GestureDescription,
    onDone: ((Boolean) -> Unit)?,
  ) {
    val wasOff = !PowerWakeHelper.isScreenInteractive(this)
    if (wasOff) {
      PowerWakeHelper.wakeScreen(this)
      mainHandler.postDelayed({ dispatchWithTimeout(gesture, onDone) }, WAKE_GESTURE_DELAY_MS)
    } else {
      dispatchWithTimeout(gesture, onDone)
    }
  }

  /** Ack exactly once, and only on real completion/cancellation. If the
   * system never calls back, report failure after 1.5s instead of leaving
   * the viewer guessing (or falsely showing success). */
  private fun dispatchWithTimeout(
    gesture: GestureDescription,
    onDone: ((Boolean) -> Unit)?,
  ) {
    mainHandler.post {
      if (onDone == null) {
        dispatchGesture(gesture, null, mainHandler)
        return@post
      }
      val done = java.util.concurrent.atomic.AtomicBoolean(false)
      fun finish(ok: Boolean) { if (done.compareAndSet(false, true)) onDone(ok) }
      val cb = object : GestureResultCallback() {
        override fun onCompleted(g: GestureDescription?) { finish(true) }
        override fun onCancelled(g: GestureDescription?) { finish(false) }
      }
      mainHandler.postDelayed({ finish(false) }, 1500L)
      if (!dispatchGesture(gesture, cb, mainHandler)) finish(false)
    }
  }

  fun performSwipe(
    x1: Float,
    y1: Float,
    x2: Float,
    y2: Float,
    durationMs: Long,
    onDone: ((Boolean) -> Unit)? = null,
  ): Boolean {
    val sx = x1.coerceAtLeast(0f); val sy = y1.coerceAtLeast(0f)
    val ex = x2.coerceAtLeast(0f); val ey = y2.coerceAtLeast(0f)
    // Multi-point path with ease-out: launchers treat a single slow
    // segment as a drag, not a fling, so the app drawer never opened.
    val path = Path().apply {
      moveTo(sx, sy)
      val steps = 12
      for (i in 1..steps) {
        val t = i.toFloat() / steps
        val e = 1f - (1f - t) * (1f - t) // ease-out, fast start
        lineTo(sx + (ex - sx) * e, sy + (ey - sy) * e)
      }
    }
    val dist = kotlin.math.hypot(ex - sx, ey - sy)
    // Long swipe = fling: cap duration so velocity opens drawer/scrolls.
    val cap = if (dist > 300f) 450L else 700L
    val safeDuration = durationMs.coerceIn(180L, cap)
    val stroke = GestureDescription.StrokeDescription(path, 0L, safeDuration)
    val gesture = GestureDescription.Builder().addStroke(stroke).build()
    dispatchWithWake(gesture, onDone)
    return true
  }

  /**
   * Command-based text input: insert the WHOLE string into the focused
   * editable field in one operation — never per-key taps (those mistype).
   *
   * mode:
   *  - "insert" (default): splice at cursor/selection, like browser typing.
   *  - "replace": set the field to exactly [text] (address/search boxes).
   *  - "append": add at the end regardless of cursor.
   *
   * Primary path is ACTION_SET_TEXT with the spliced result (works for
   * native EditText and most WebView inputs, full Unicode/Hindi). Fallback
   * is clipboard + ACTION_PASTE. Returns false when no editable field is
   * focused — caller should tap the field first, then resend.
   */
  fun performTextInput(text: String, mode: String = "insert"): Boolean {
    if (text.isEmpty()) return false
    var done = false
    // Accessibility node work must run on the main thread.
    val latch = java.util.concurrent.CountDownLatch(1)
    mainHandler.post {
      try {
        done = insertTextInternal(text, mode.lowercase())
      } catch (_: Exception) {
        done = false
      } finally {
        latch.countDown()
      }
    }
    latch.await(2, java.util.concurrent.TimeUnit.SECONDS)
    return done
  }

  private fun insertTextInternal(text: String, mode: String): Boolean {
    // Direct insert ('भेजो'): no paste bubble / long-press needed. If the
    // field lost focus (YouTube search did this), re-focus the editable
    // node ourselves and retry once before giving up.
    repeat(2) { attempt ->
      val root = rootInActiveWindow ?: return false
      var node: AccessibilityNodeInfo? = null
      try {
        node = root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)
        if (node == null || !node.isEditable) {
          node?.recycle()
          node = findFocusedEditable(root) ?: findAnyEditable(root)
        }
        if (node == null) return false
        if (!node.isFocused) {
          // Ask the field to take focus directly; click only as last resort
          // on retry, since a click can move the cursor / open suggestions.
          val focused = node.performAction(AccessibilityNodeInfo.ACTION_FOCUS)
          if (!focused && attempt == 1) {
            node.performAction(AccessibilityNodeInfo.ACTION_CLICK)
          }
          if (attempt == 0) {
            Thread.sleep(120L)
            return@repeat
          }
        }
        val rawExisting = node.text?.toString() ?: ""
        // Chrome/YouTube expose the hint as text when empty; splicing into
        // the hint corrupts the value, so treat hint-only as empty.
        val hint = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
          node.hintText?.toString() ?: ""
        } else ""
        val existing = if (rawExisting == hint) "" else rawExisting
        val selStart = node.textSelectionStart
        val selEnd = node.textSelectionEnd
        val newText =
          when (mode) {
            "replace" -> text
            "append" -> existing + text
            else -> {
              var start = selStart
              var end = selEnd
              if (start < 0 || end < start || end > existing.length) {
                start = existing.length
                end = existing.length
              }
              existing.substring(0, start) + text + existing.substring(end)
            }
          }
        val cursorAfter =
          when (mode) {
            "replace" -> text.length
            "append" -> newText.length
            else -> if (selStart in 0..existing.length) selStart + text.length
                    else newText.length
          }
        // Try SET_TEXT even if not advertised: some WebView/Chrome inputs
        // support it without listing it. Verify the value actually landed;
        // a true return with unchanged text is a failure, not success.
        val args = Bundle().apply {
          putCharSequence(
            AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, newText)
        }
        if (node.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)) {
          node.refresh()
          val landed = node.text?.toString() ?: ""
          if (landed == newText || landed.contains(text)) {
            val cursor = cursorAfter.coerceAtMost(newText.length)
            val selArgs = Bundle().apply {
              putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_START_INT, cursor)
              putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_END_INT, cursor)
            }
            node.performAction(AccessibilityNodeInfo.ACTION_SET_SELECTION, selArgs)
            return true
          }
        }
        if (attempt == 0) {
          node.performAction(AccessibilityNodeInfo.ACTION_FOCUS)
          Thread.sleep(120L)
          return@repeat
        }
        // Last-resort fallback: clipboard paste. Restore old clipboard.
        val clipboard = getSystemService(Context.CLIPBOARD_SERVICE)
          as? ClipboardManager ?: return false
        val oldClip = clipboard.primaryClip
        if (mode == "replace") {
          val selArgs = Bundle().apply {
            putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_START_INT, 0)
            putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_END_INT,
              existing.length)
          }
          node.performAction(AccessibilityNodeInfo.ACTION_SET_SELECTION, selArgs)
        }
        clipboard.setPrimaryClip(ClipData.newPlainText("termuxcast", text))
        val pasted = node.performAction(AccessibilityNodeInfo.ACTION_PASTE)
        mainHandler.postDelayed({
          try {
            if (oldClip != null) clipboard.setPrimaryClip(oldClip)
          } catch (_: Exception) {}
        }, 600L)
        if (pasted) {
          Thread.sleep(80L)
          node.refresh()
          val landed = node.text?.toString() ?: ""
          return landed.contains(text)
        }
        return false
      } finally {
        node?.recycle()
        root.recycle()
      }
    }
    return false
  }

  private fun findFocusedEditable(
    root: AccessibilityNodeInfo,
  ): AccessibilityNodeInfo? = findEditable(root, focusedOnly = true)

  private fun findAnyEditable(
    root: AccessibilityNodeInfo,
  ): AccessibilityNodeInfo? = findEditable(root, focusedOnly = false)

  private fun findEditable(
    root: AccessibilityNodeInfo,
    focusedOnly: Boolean,
  ): AccessibilityNodeInfo? {
    val queue = ArrayDeque<AccessibilityNodeInfo>()
    queue.add(AccessibilityNodeInfo.obtain(root))
    var visited = 0
    var fallback: AccessibilityNodeInfo? = null
    while (queue.isNotEmpty() && visited < 600) {
      val n = queue.removeFirst()
      visited++
      if (n.isEditable && n.isEnabled && n.isVisibleToUser) {
        if (n.isFocused) {
          fallback?.recycle()
          queue.forEach { it.recycle() }
          return n
        }
        if (!focusedOnly && fallback == null && n.isFocusable) {
          fallback = AccessibilityNodeInfo.obtain(n)
        }
      }
      for (i in 0 until n.childCount) {
        n.getChild(i)?.let { queue.add(it) }
      }
      n.recycle()
    }
    queue.forEach { it.recycle() }
    return fallback
  }

  fun performNavAction(action: String): Boolean {
    val normalized = action.lowercase()
    if (normalized == "wake") {
      return PowerWakeHelper.wakeScreen(this)
    }
    if (normalized == "power" && !PowerWakeHelper.isScreenInteractive(this)) {
      return PowerWakeHelper.wakeScreen(this)
    }
    val globalAction =
      when (normalized) {
        "back" -> GLOBAL_ACTION_BACK
        "home" -> GLOBAL_ACTION_HOME
        "recents" -> GLOBAL_ACTION_RECENTS
        "notifications" -> GLOBAL_ACTION_NOTIFICATIONS
        "power" ->
          if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            GLOBAL_ACTION_LOCK_SCREEN
          } else {
            GLOBAL_ACTION_POWER_DIALOG
          }
        else -> return false
      }
    mainHandler.post {
      performGlobalAction(globalAction)
    }
    return true
  }

  companion object {
    private const val WAKE_GESTURE_DELAY_MS = 260L

    @Volatile
    var instance: RemoteControlAccessibilityService? = null
      private set

    private val _isConnected = MutableStateFlow(false)
    val isConnected: StateFlow<Boolean> = _isConnected.asStateFlow()
  }
}
