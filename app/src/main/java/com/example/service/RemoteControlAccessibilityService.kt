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

  fun performTap(x: Float, y: Float): Boolean {
    val safeX = x.coerceAtLeast(0f)
    val safeY = y.coerceAtLeast(0f)
    val path = Path().apply { moveTo(safeX, safeY) }
    val stroke = GestureDescription.StrokeDescription(path, 0L, 45L)
    val gesture = GestureDescription.Builder().addStroke(stroke).build()
    mainHandler.post {
      dispatchGesture(gesture, null, null)
    }
    return true
  }

  fun performSwipe(
    x1: Float,
    y1: Float,
    x2: Float,
    y2: Float,
    durationMs: Long,
  ): Boolean {
    val path =
      Path().apply {
        moveTo(x1.coerceAtLeast(0f), y1.coerceAtLeast(0f))
        lineTo(x2.coerceAtLeast(0f), y2.coerceAtLeast(0f))
      }
    val safeDuration = durationMs.coerceIn(80L, 1800L)
    val stroke = GestureDescription.StrokeDescription(path, 0L, safeDuration)
    val gesture = GestureDescription.Builder().addStroke(stroke).build()
    mainHandler.post {
      dispatchGesture(gesture, null, null)
    }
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
    val root = rootInActiveWindow ?: return false
    var node: AccessibilityNodeInfo? = null
    try {
      node = root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)
      if (node == null || !node.isEditable) {
        node?.recycle()
        node = findFocusedEditable(root)
      }
      if (node == null) return false

      val existing = node.text?.toString() ?: ""
      val newText =
        when (mode) {
          "replace" -> text
          "append" -> existing + text
          else -> {
            // insert: replace current selection (or cursor point) with text
            var start = node.textSelectionStart
            var end = node.textSelectionEnd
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
          else -> {
            val s = node.textSelectionStart
            if (s in 0..existing.length) s + text.length else newText.length
          }
        }
      val supportsSetText =
        node.actionList.any { it.id == AccessibilityNodeInfo.ACTION_SET_TEXT }
      if (supportsSetText) {
        val args = Bundle().apply {
          putCharSequence(
            AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, newText)
        }
        if (node.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)) {
          // Put cursor right after the inserted text.
          val cursor = cursorAfter.coerceAtMost(newText.length)
          val selArgs = Bundle().apply {
            putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_START_INT, cursor)
            putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_END_INT, cursor)
          }
          node.performAction(AccessibilityNodeInfo.ACTION_SET_SELECTION, selArgs)
          return true
        }
      }

      // Fallback: clipboard paste (inserts at cursor). For replace, first
      // select all so paste overwrites. Restore old clipboard afterwards.
      val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
        ?: return false
      val oldClip = clipboard.primaryClip
      if (mode == "replace") {
        val selArgs = Bundle().apply {
          putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_START_INT, 0)
          putInt(
            AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_END_INT, existing.length)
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
      return pasted
    } finally {
      node?.recycle()
      root.recycle()
    }
  }

  private fun findFocusedEditable(
    root: AccessibilityNodeInfo,
  ): AccessibilityNodeInfo? {
    val queue = ArrayDeque<AccessibilityNodeInfo>()
    queue.add(AccessibilityNodeInfo.obtain(root))
    var visited = 0
    while (queue.isNotEmpty() && visited < 400) {
      val n = queue.removeFirst()
      visited++
      if (n.isEditable && n.isFocused) return n
      for (i in 0 until n.childCount) {
        n.getChild(i)?.let { queue.add(it) }
      }
      n.recycle()
    }
    queue.forEach { it.recycle() }
    return null
  }

  fun performNavAction(action: String): Boolean {
    val globalAction =
      when (action.lowercase()) {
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
    @Volatile
    var instance: RemoteControlAccessibilityService? = null
      private set

    private val _isConnected = MutableStateFlow(false)
    val isConnected: StateFlow<Boolean> = _isConnected.asStateFlow()
  }
}
