package com.example

import android.view.KeyEvent
import com.example.service.TermuxCastImeService
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** Blender key pad mapping: viewer key names -> Android key codes. */
class BlenderInputTest {

  @Test
  fun blenderShortcutLettersMap() {
    assertEquals(KeyEvent.KEYCODE_G, TermuxCastImeService.keyCodeFor("g"))
    assertEquals(KeyEvent.KEYCODE_R, TermuxCastImeService.keyCodeFor("R"))
    assertEquals(KeyEvent.KEYCODE_S, TermuxCastImeService.keyCodeFor("s"))
    assertEquals(KeyEvent.KEYCODE_X, TermuxCastImeService.keyCodeFor("x"))
    assertEquals(KeyEvent.KEYCODE_Y, TermuxCastImeService.keyCodeFor("y"))
    assertEquals(KeyEvent.KEYCODE_Z, TermuxCastImeService.keyCodeFor("z"))
    assertEquals(KeyEvent.KEYCODE_E, TermuxCastImeService.keyCodeFor("e"))
  }

  @Test
  fun numericAndNamedKeysMap() {
    assertEquals(KeyEvent.KEYCODE_1, TermuxCastImeService.keyCodeFor("1"))
    assertEquals(KeyEvent.KEYCODE_0, TermuxCastImeService.keyCodeFor("0"))
    assertEquals(KeyEvent.KEYCODE_PERIOD, TermuxCastImeService.keyCodeFor("dot"))
    assertEquals(KeyEvent.KEYCODE_MINUS, TermuxCastImeService.keyCodeFor("minus"))
    assertEquals(KeyEvent.KEYCODE_TAB, TermuxCastImeService.keyCodeFor("tab"))
    assertEquals(KeyEvent.KEYCODE_ESCAPE, TermuxCastImeService.keyCodeFor("esc"))
    assertEquals(KeyEvent.KEYCODE_ENTER, TermuxCastImeService.keyCodeFor("enter"))
    assertEquals(KeyEvent.KEYCODE_DEL, TermuxCastImeService.keyCodeFor("backspace"))
  }

  @Test
  fun unknownKeyIsNull() {
    assertNull(TermuxCastImeService.keyCodeFor("f13"))
    assertNull(TermuxCastImeService.keyCodeFor(""))
  }
}
