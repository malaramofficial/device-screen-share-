package com.example.service

import android.inputmethodservice.InputMethodService
import android.view.KeyEvent
import android.view.View
import android.widget.TextView

/**
 * TermuxCast keyboard (IME).
 *
 * Why: Accessibility can tap/drag but CANNOT inject hardware keys, and
 * Blender shortcuts (G/R/S/X/Y/Z, Tab, Esc, numbers) are keys. An input
 * method is the only no-root route that can send real KeyEvents into
 * the focused app. Mala enables "TermuxCast Keyboard" once in Android
 * Settings and selects it when driving Blender; the viewer key pad
 * then sends ime_key / ime_text commands here.
 *
 * Honest limit: keys go to the focused window's InputConnection.
 * Whether Blender's SDL view accepts shortcut keys this way can only
 * be proven on the phone; text commit (numbers/letters into a focused
 * numeric field) is the standard IME path and should work wherever
 * the soft keyboard works.
 */
class TermuxCastImeService : InputMethodService() {

  override fun onCreateInputView(): View {
    val tv = TextView(this)
    tv.text = "TermuxCast Keyboard — viewer se keys aayengi (Blender mode)"
    tv.textSize = 16f
    tv.setPadding(32, 32, 32, 32)
    return tv
  }

  override fun onWindowShown() {
    super.onWindowShown()
    instance = this
  }

  override fun onWindowHidden() {
    if (instance === this) instance = null
    super.onWindowHidden()
  }

  override fun onDestroy() {
    if (instance === this) instance = null
    super.onDestroy()
  }

  /** Commit whole text (numbers, letters) into the focused field. */
  fun commitText(text: String): Boolean {
    val ic = currentInputConnection ?: return false
    return ic.commitText(text, 1)
  }

  /**
   * Send one real key event. [key] is a single letter/digit or a named
   * key (tab, esc, enter, space, backspace, delete, arrows, dot,
   * minus, plus, slash, comma). Modifiers: ctrl/shift/alt booleans in
   * [mods] (e.g. "ctrl,shift").
   */
  fun sendNamedKey(key: String, mods: String = ""): Boolean {
    val ic = currentInputConnection ?: return false
    val code = keyCodeFor(key) ?: return false
    var meta = 0
    val m = mods.lowercase()
    if ("ctrl" in m) meta = meta or KeyEvent.META_CTRL_ON or KeyEvent.META_CTRL_LEFT_ON
    if ("shift" in m) meta = meta or KeyEvent.META_SHIFT_ON or KeyEvent.META_SHIFT_LEFT_ON
    if ("alt" in m) meta = meta or KeyEvent.META_ALT_ON or KeyEvent.META_ALT_LEFT_ON
    val now = android.os.SystemClock.uptimeMillis()
    val down = KeyEvent(now, now, KeyEvent.ACTION_DOWN, code, 0, meta)
    val up = KeyEvent(now, now, KeyEvent.ACTION_UP, code, 0, meta)
    val okDown = ic.sendKeyEvent(down)
    val okUp = ic.sendKeyEvent(up)
    return okDown && okUp
  }

  companion object {
    @Volatile
    var instance: TermuxCastImeService? = null
      private set

    fun keyCodeFor(key: String): Int? {
      val k = key.trim().lowercase()
      if (k.length == 1) {
        val c = k[0]
        return when (c) {
          in 'a'..'z' -> KeyEvent.KEYCODE_A + (c - 'a')
          in '0'..'9' -> KeyEvent.KEYCODE_0 + (c - '0')
          '.' -> KeyEvent.KEYCODE_PERIOD
          '-' -> KeyEvent.KEYCODE_MINUS
          '+' -> KeyEvent.KEYCODE_PLUS
          '/' -> KeyEvent.KEYCODE_SLASH
          ',' -> KeyEvent.KEYCODE_COMMA
          ' ' -> KeyEvent.KEYCODE_SPACE
          else -> null
        }
      }
      return when (k) {
        "tab" -> KeyEvent.KEYCODE_TAB
        "esc", "escape" -> KeyEvent.KEYCODE_ESCAPE
        "enter", "return" -> KeyEvent.KEYCODE_ENTER
        "space" -> KeyEvent.KEYCODE_SPACE
        "backspace" -> KeyEvent.KEYCODE_DEL
        "delete" -> KeyEvent.KEYCODE_FORWARD_DEL
        "left" -> KeyEvent.KEYCODE_DPAD_LEFT
        "right" -> KeyEvent.KEYCODE_DPAD_RIGHT
        "up" -> KeyEvent.KEYCODE_DPAD_UP
        "down" -> KeyEvent.KEYCODE_DPAD_DOWN
        "dot", "period" -> KeyEvent.KEYCODE_PERIOD
        "minus" -> KeyEvent.KEYCODE_MINUS
        "plus" -> KeyEvent.KEYCODE_PLUS
        "slash" -> KeyEvent.KEYCODE_SLASH
        "comma" -> KeyEvent.KEYCODE_COMMA
        "ctrl" -> KeyEvent.KEYCODE_CTRL_LEFT
        "shift" -> KeyEvent.KEYCODE_SHIFT_LEFT
        "alt" -> KeyEvent.KEYCODE_ALT_LEFT
        else -> null
      }
    }
  }
}
