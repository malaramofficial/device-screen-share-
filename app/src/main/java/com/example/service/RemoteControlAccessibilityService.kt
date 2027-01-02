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
    timeoutMs: Long = 1500L,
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
      mainHandler.postDelayed({ finish(false) }, timeoutMs)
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

  // ---- Blender-grade input (v1.2) -------------------------------------
  // Tap alone cannot drive Blender: Add Cube, grab/move, scale handles
  // and viewport orbit all need a finger that goes down, STAYS down,
  // moves slowly and lifts at the end. The old swipe was a capped
  // 180-700 ms ease-out fling, so a 3 s drag arrived as a flick and
  // Blender ignored it. The methods below are the real thing:
  //   performDrag      - recorded path replayed at real duration
  //   touchDown/Move/Up- live streamed finger (continueStroke chain)
  //   performLongPress / performDoubleTap / performPinch (2 fingers)

  private fun dispatchGestureTimed(
    gesture: GestureDescription,
    timeoutMs: Long,
    onDone: ((Boolean) -> Unit)?,
  ) {
    val wasOff = !PowerWakeHelper.isScreenInteractive(this)
    if (wasOff) {
      PowerWakeHelper.wakeScreen(this)
      mainHandler.postDelayed(
        { dispatchWithTimeout(gesture, onDone, timeoutMs) },
        WAKE_GESTURE_DELAY_MS)
    } else {
      dispatchWithTimeout(gesture, onDone, timeoutMs)
    }
  }

  /** Press and hold without moving (Blender: pie menus, drag start). */
  fun performLongPress(
    x: Float, y: Float, durationMs: Long,
    onDone: ((Boolean) -> Unit)? = null,
  ): Boolean {
    val dur = durationMs.coerceIn(300L, 10_000L)
    val path = Path().apply {
      moveTo(x.coerceAtLeast(0f), y.coerceAtLeast(0f))
    }
    val stroke = GestureDescription.StrokeDescription(path, 0L, dur)
    val gesture = GestureDescription.Builder().addStroke(stroke).build()
    dispatchGestureTimed(gesture, dur + 3_000L, onDone)
    return true
  }

  fun performDoubleTap(
    x: Float, y: Float,
    onDone: ((Boolean) -> Unit)? = null,
  ): Boolean {
    val sx = x.coerceAtLeast(0f); val sy = y.coerceAtLeast(0f)
    fun tapOnce(next: (Boolean) -> Unit) {
      val path = Path().apply { moveTo(sx, sy) }
      val stroke = GestureDescription.StrokeDescription(path, 0L, 45L)
      val gesture = GestureDescription.Builder().addStroke(stroke).build()
      dispatchGestureTimed(gesture, 1_500L) { ok -> next(ok) }
    }
    tapOnce { first ->
      mainHandler.postDelayed({
        tapOnce { second -> onDone?.invoke(first && second) }
      }, 90L)
    }
    return true
  }

  /**
   * Recorded drag: [points] is the full finger path (device px) and
   * [durationMs] the REAL time the finger was down (up to 10 s), so a
   * slow Blender drag stays slow. [holdStartMs] keeps the finger still
   * at the start point first (Add Cube wants press, then move), and
   * [holdEndMs] keeps it still before lifting (confirm placement).
   * Linear path timing: no ease-out fling.
   * The willContinue StrokeDescription constructor is API 26+; the
   * chain branch below only runs on SDK >= O, older devices take the
   * single-stroke fallback.
   */
  @android.annotation.SuppressLint("NewApi")
  fun performDrag(
    points: List<Pair<Float, Float>>,
    durationMs: Long,
    holdStartMs: Long = 0L,
    holdEndMs: Long = 0L,
    onDone: ((Boolean) -> Unit)? = null,
  ): Boolean {
    if (points.isEmpty()) { onDone?.invoke(false); return false }
    val moveDur = durationMs.coerceIn(80L, 10_000L)
    val holdStart = holdStartMs.coerceIn(0L, 5_000L)
    val holdEnd = holdEndMs.coerceIn(0L, 5_000L)
    val path = Path().apply {
      moveTo(points[0].first.coerceAtLeast(0f),
        points[0].second.coerceAtLeast(0f))
      for (i in 1 until points.size) {
        lineTo(points[i].first.coerceAtLeast(0f),
          points[i].second.coerceAtLeast(0f))
      }
      if (points.size == 1) {
        // Pure hold: nudge 1px so the path has length.
        lineTo(points[0].first.coerceAtLeast(0f) + 1f,
          points[0].second.coerceAtLeast(0f))
      }
    }
    val total = holdStart + moveDur + holdEnd
    if ((holdStart > 0L || holdEnd > 0L) &&
      Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
      // Chain: hold segment (willContinue) -> move -> hold-end, so the
      // finger never lifts between press, drag and release.
      val first = points[0]
      val last = points[points.size - 1]
      val holdPath = Path().apply {
        moveTo(first.first.coerceAtLeast(0f), first.second.coerceAtLeast(0f))
        lineTo(first.first.coerceAtLeast(0f) + 1f,
          first.second.coerceAtLeast(0f))
      }
      var stroke = GestureDescription.StrokeDescription(
        holdPath, 0L, maxOf(holdStart, 60L), true)
      val segments = mutableListOf<ChainSegment>()
      segments.add(ChainSegment(stroke, holdPath, maxOf(holdStart, 60L), true))
      stroke = stroke.continueStroke(path, 0L, moveDur, holdEnd > 0L)
      segments.add(ChainSegment(stroke, path, moveDur, holdEnd > 0L))
      if (holdEnd > 0L) {
        val endPath = Path().apply {
          moveTo(last.first.coerceAtLeast(0f), last.second.coerceAtLeast(0f))
          lineTo(last.first.coerceAtLeast(0f) + 1f,
            last.second.coerceAtLeast(0f))
        }
        stroke = stroke.continueStroke(endPath, 0L, holdEnd, false)
        segments.add(ChainSegment(stroke, endPath, holdEnd, false))
      }
      dispatchStrokeChain(segments, 0, onDone)
      return true
    }
    val stroke = GestureDescription.StrokeDescription(path, 0L, total)
    val gesture = GestureDescription.Builder().addStroke(stroke).build()
    dispatchGestureTimed(gesture, total + 3_000L, onDone)
    return true
  }

  private data class ChainSegment(
    val stroke: GestureDescription.StrokeDescription,
    val path: Path,
    val durationMs: Long,
    val willContinue: Boolean,
  )

  /**
   * Dispatch one chain segment with NO ack-timeout and no extra main
   * -thread hop when already on main. The old dispatchWithTimeout
   * reported failure after dur+3s even if the gesture was still
   * running; the chain then dispatched the next segment on top of a
   * live gesture, Android cancelled one of them, and every later
   * continueStroke failed too — drag died mid-way with a false
   * "nahi hua" while taps (single short gesture) kept working.
   * Chain segments must report only the real system callback.
   */
  private fun dispatchChainGesture(
    gesture: GestureDescription,
    onDone: (Boolean) -> Unit,
  ) {
    val run = Runnable {
      val done = java.util.concurrent.atomic.AtomicBoolean(false)
      fun finish(ok: Boolean) { if (done.compareAndSet(false, true)) onDone(ok) }
      val cb = object : GestureResultCallback() {
        override fun onCompleted(g: GestureDescription?) { finish(true) }
        override fun onCancelled(g: GestureDescription?) { finish(false) }
      }
      if (!dispatchGesture(gesture, cb, mainHandler)) finish(false)
    }
    if (Looper.myLooper() == Looper.getMainLooper()) run.run()
    else mainHandler.post(run)
  }

  /** Dispatch continued-stroke segments one after another; each next
   * segment goes out the moment the previous completes so Android
   * keeps the same finger down across the chain. A cancelled segment
   * is retried ONCE as a fresh stroke (new finger at the same path)
   * instead of poisoning the rest of the chain.
   * Only called from performDrag's SDK >= O chain branch. */
  @android.annotation.SuppressLint("NewApi")
  private fun dispatchStrokeChain(
    segments: List<ChainSegment>,
    index: Int,
    onDone: ((Boolean) -> Unit)?,
    retried: Boolean = false,
  ) {
    if (index >= segments.size) { onDone?.invoke(true); return }
    val seg = segments[index]
    val stroke =
      if (retried) GestureDescription.StrokeDescription(
        seg.path, 0L, seg.durationMs, seg.willContinue)
      else seg.stroke
    val gesture = GestureDescription.Builder().addStroke(stroke).build()
    dispatchChainGesture(gesture) { ok ->
      when {
        ok -> dispatchStrokeChain(segments, index + 1, onDone)
        !retried -> mainHandler.postDelayed(
          { dispatchStrokeChain(segments, index, onDone, retried = true) },
          120L)
        else -> onDone?.invoke(false)
      }
    }
  }

  /**
   * Two-finger pinch / pan / rotate in one gesture: two simultaneous
   * strokes around ([cx],[cy]). Distance goes [startDist] -> [endDist]
   * (zoom), centre moves by ([panDx],[panDy]) and the finger axis
   * rotates by [rotateDeg]. Blender viewport: pinch = zoom,
   * two-finger drag = pan, twist = rotate.
   */
  fun performPinch(
    cx: Float, cy: Float,
    startDist: Float, endDist: Float,
    panDx: Float = 0f, panDy: Float = 0f,
    rotateDeg: Float = 0f,
    durationMs: Long = 600L,
    onDone: ((Boolean) -> Unit)? = null,
  ): Boolean {
    val dur = durationMs.coerceIn(150L, 5_000L)
    val steps = 16
    val pathA = Path(); val pathB = Path()
    for (i in 0..steps) {
      val t = i.toFloat() / steps
      val dist = (startDist + (endDist - startDist) * t) / 2f
      val ang = Math.toRadians((rotateDeg * t).toDouble())
      val ox = (kotlin.math.cos(ang) * dist).toFloat()
      val oy = (kotlin.math.sin(ang) * dist).toFloat()
      val ccx = cx + panDx * t; val ccy = cy + panDy * t
      val ax = (ccx - ox).coerceAtLeast(0f); val ay = (ccy - oy).coerceAtLeast(0f)
      val bx = (ccx + ox).coerceAtLeast(0f); val by = (ccy + oy).coerceAtLeast(0f)
      if (i == 0) { pathA.moveTo(ax, ay); pathB.moveTo(bx, by) }
      else { pathA.lineTo(ax, ay); pathB.lineTo(bx, by) }
    }
    val gesture = GestureDescription.Builder()
      .addStroke(GestureDescription.StrokeDescription(pathA, 0L, dur))
      .addStroke(GestureDescription.StrokeDescription(pathB, 0L, dur))
      .build()
    dispatchGestureTimed(gesture, dur + 3_000L, onDone)
    return true
  }

  // ---- Live streamed finger (v1.3 chain-hardened) ---------------------
  // Viewer sends touch down/move/up as the mouse moves; segments are
  // chained with continueStroke so Blender sees ONE held finger.
  // v1.2 failure: pausing mid-drag fired a keepalive segment whose
  // path had ZERO length (moveTo + lineTo the same point); Android
  // cancelled it, the session was marked failed forever, and every
  // later continueStroke from the cancelled stroke failed too — the
  // drag died and the up-ack said "nahi hua" even though the first
  // part of the drag had worked. Fixes: hold segments wiggle 1px,
  // a cancelled segment recovers with a fresh finger at the current
  // point instead of poisoning the session, segments are coalesced
  // to >=90ms (fewer chain links to break), down acks when the finger
  // lands (not at session end), and the final ack is honest: it
  // fails only if NO segment ever completed.

  private class TouchSession(
    var lastStroke: GestureDescription.StrokeDescription?,
    var lastX: Float, var lastY: Float,
  ) {
    val pending = ArrayDeque<Pair<Float, Float>>()
    var inFlight = false
    var ended = false
    var anySegmentOk = false
    var recoveries = 0
    var downDone: ((Boolean) -> Unit)? = null
    var upDone: ((Boolean) -> Unit)? = null
    var lastFlushAt = 0L
    var lastActivityAt = 0L
    var flushScheduled = false
  }

  private var touchSession: TouchSession? = null

  /** Hold-still path with real length: 1px out and back. A zero-length
   * path segment gets cancelled by Android and breaks the chain. */
  private fun holdPath(x: Float, y: Float): Path = Path().apply {
    moveTo(x, y); lineTo(x + 1f, y); lineTo(x, y)
  }

  // willContinue StrokeDescription is API 26+; refused below that.
  @android.annotation.SuppressLint("NewApi")
  fun touchDown(x: Float, y: Float, onDone: ((Boolean) -> Unit)? = null): Boolean {
    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) {
      onDone?.invoke(false); return false
    }
    // A stale session (viewer crashed mid-drag) must not wedge input.
    touchSession?.let { endTouchSession(it) }
    val sx = x.coerceAtLeast(0f); val sy = y.coerceAtLeast(0f)
    val session = TouchSession(null, sx, sy)
    session.downDone = onDone
    val now = android.os.SystemClock.elapsedRealtime()
    session.lastFlushAt = now
    session.lastActivityAt = now
    touchSession = session
    val stroke = GestureDescription.StrokeDescription(
      holdPath(sx, sy), 0L, 160L, true)
    session.lastStroke = stroke
    session.inFlight = true
    val gesture = GestureDescription.Builder().addStroke(stroke).build()
    dispatchChainGesture(gesture) { ok ->
      session.inFlight = false
      if (ok) session.anySegmentOk = true
      // Ack the DOWN now that the finger has landed; v1.2 held this
      // ack until session end, so a long drag looked unanswered.
      session.downDone?.invoke(ok || session.anySegmentOk)
      session.downDone = null
      if (!ok && !session.ended) recoverTouch(session)
      else flushTouch(session)
      scheduleTouchKeepalive(session)
    }
    return true
  }

  fun touchMove(x: Float, y: Float): Boolean {
    val session = touchSession ?: return false
    if (session.ended) return false
    session.lastActivityAt = android.os.SystemClock.elapsedRealtime()
    session.pending.addLast(
      x.coerceAtLeast(0f) to y.coerceAtLeast(0f))
    // Cap backlog: if the network bursts, keep the newest points only;
    // the finger path stays smooth enough for Blender.
    while (session.pending.size > 60) session.pending.removeFirst()
    flushTouch(session)
    return true
  }

  fun touchUp(x: Float, y: Float, onDone: ((Boolean) -> Unit)? = null): Boolean {
    val session = touchSession ?: run { onDone?.invoke(false); return false }
    session.lastActivityAt = android.os.SystemClock.elapsedRealtime()
    session.pending.addLast(
      x.coerceAtLeast(0f) to y.coerceAtLeast(0f))
    session.ended = true
    if (onDone != null) session.upDone = onDone
    flushTouch(session)
    return true
  }

  /** Cancel any live finger (takeover / disconnect): lift it now. */
  fun cancelTouch() {
    touchSession?.let { endTouchSession(it) }
  }

  private fun endTouchSession(session: TouchSession) {
    session.ended = true
    session.pending.clear()
    flushTouch(session)
  }

  private fun finishTouchSession(session: TouchSession, ok: Boolean) {
    if (touchSession === session) touchSession = null
    session.downDone?.invoke(ok); session.downDone = null
    session.upDone?.invoke(ok); session.upDone = null
  }

  /** A segment was cancelled (system took the gesture, another gesture
   * overlapped, main thread stalled past the continue window...).
   * Put a FRESH finger down at the current point and keep going;
   * Blender sees a brief lift, not a dead drag. */
  @android.annotation.SuppressLint("NewApi")
  private fun recoverTouch(session: TouchSession) {
    if (session.ended) { flushTouch(session); return }
    if (session.recoveries >= 30) {
      finishTouchSession(session, session.anySegmentOk)
      return
    }
    session.recoveries++
    mainHandler.postDelayed({
      if (touchSession !== session || session.ended || session.inFlight) {
        flushTouch(session); return@postDelayed
      }
      val stroke = GestureDescription.StrokeDescription(
        holdPath(session.lastX, session.lastY), 0L, 140L, true)
      session.lastStroke = stroke
      session.inFlight = true
      session.lastFlushAt = android.os.SystemClock.elapsedRealtime()
      val gesture = GestureDescription.Builder().addStroke(stroke).build()
      dispatchChainGesture(gesture) { ok ->
        session.inFlight = false
        if (ok) {
          session.anySegmentOk = true
          flushTouch(session)
        } else {
          recoverTouch(session)
        }
      }
    }, 120L)
  }

  private fun scheduleTouchKeepalive(session: TouchSession) {
    mainHandler.postDelayed({
      if (touchSession !== session || session.ended) return@postDelayed
      val now = android.os.SystemClock.elapsedRealtime()
      // Stuck-finger guard: no move/up for 20s (viewer died, up expired
      // in a queue) — lift instead of holding Blender hostage.
      if (now - session.lastActivityAt > 20_000L) {
        endTouchSession(session)
        return@postDelayed
      }
      val idle = now - session.lastFlushAt
      if (!session.inFlight && session.pending.isEmpty() && idle >= 100L) {
        // Hold still: wiggle segment keeps the finger down while the
        // viewer mouse is not moving (Blender drag pause / long press).
        session.pending.addLast(session.lastX to session.lastY)
        flushTouch(session)
      }
      scheduleTouchKeepalive(session)
    }, 120L)
  }

  // continueStroke is API 26+; touchDown() already refuses below that.
  @android.annotation.SuppressLint("NewApi")
  private fun flushTouch(session: TouchSession) {
    if (session.inFlight) return
    val prevStroke = session.lastStroke ?: return
    if (session.pending.isEmpty()) {
      if (session.ended) {
        // Final lift segment at the resting point.
        val stroke = prevStroke.continueStroke(
          holdPath(session.lastX, session.lastY), 0L, 60L, false)
        session.lastStroke = stroke
        session.inFlight = true
        val gesture = GestureDescription.Builder().addStroke(stroke).build()
        dispatchChainGesture(gesture) { ok ->
          session.inFlight = false
          // The drag effect already happened if any segment landed;
          // a cancelled final lift still lifts the finger.
          finishTouchSession(session, ok || session.anySegmentOk)
        }
      }
      return
    }
    // Coalesce: segments shorter than ~90ms mean many chain links per
    // second, each a chance to break. Wait a beat and send one segment
    // with all points gathered meanwhile (up flushes immediately).
    val now0 = android.os.SystemClock.elapsedRealtime()
    val sinceFlush = now0 - session.lastFlushAt
    if (!session.ended && sinceFlush < 90L) {
      if (!session.flushScheduled) {
        session.flushScheduled = true
        mainHandler.postDelayed({
          session.flushScheduled = false
          flushTouch(session)
        }, 90L - sinceFlush)
      }
      return
    }
    val points = mutableListOf<Pair<Float, Float>>()
    while (session.pending.isNotEmpty()) points.add(session.pending.removeFirst())
    val allSame = points.all {
      it.first == session.lastX && it.second == session.lastY
    }
    val path =
      if (allSame) holdPath(session.lastX, session.lastY)
      else Path().apply {
        moveTo(session.lastX, session.lastY)
        for (p in points) lineTo(p.first, p.second)
      }
    val now = android.os.SystemClock.elapsedRealtime()
    val elapsed =
      if (allSame) 180L else (now - session.lastFlushAt).coerceIn(90L, 500L)
    session.lastFlushAt = now
    val last = points[points.size - 1]
    session.lastX = last.first; session.lastY = last.second
    val willContinue = !session.ended
    val stroke = prevStroke.continueStroke(path, 0L, elapsed, willContinue)
    session.lastStroke = stroke
    session.inFlight = true
    val gesture = GestureDescription.Builder().addStroke(stroke).build()
    dispatchChainGesture(gesture) { ok ->
      session.inFlight = false
      if (ok) {
        session.anySegmentOk = true
        if (session.ended && session.pending.isEmpty()) {
          finishTouchSession(session, true)
        } else {
          flushTouch(session)
        }
      } else if (session.ended) {
        // Cancelled final segment: finger is up either way.
        finishTouchSession(session, session.anySegmentOk)
      } else {
        recoverTouch(session)
      }
    }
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
