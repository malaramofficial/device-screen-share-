package com.example

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.example.data.TermuxBundleRepository
import com.example.service.InternetRelayClient
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class ExampleRobolectricTest {

  @Test
  fun `read string from context`() {
    val context = ApplicationProvider.getApplicationContext<Context>()
    val appName = context.getString(R.string.app_name)
    assertEquals("TermuxCast", appName)
  }

  @Test
  fun `bundled termux and relay assets load cleanly`() {
    val context = ApplicationProvider.getApplicationContext<Context>()
    val repo = TermuxBundleRepository(context)
    val files = repo.loadBundledFiles()
    assertEquals(6, files.size)
    assertTrue(files.any { it.path == "app.py" && it.content.contains("flask_socketio") })
    assertTrue(files.any { it.path == "templates/index.html" && it.content.contains("screenCanvas") })
    assertTrue(files.any { it.path == "requirements.txt" && it.content.contains("Flask-SocketIO") })
    assertTrue(files.any { it.path == "relay_server.py" && it.content.contains("/ws/host/") })
    assertTrue(files.any { it.path == "requirements_relay.txt" && it.content.contains("flask-sock") })
  }

  @Test
  fun `internet relay url normalization handles ws wss and bare hosts`() {
    assertEquals("https://demo.onrender.com", InternetRelayClient.normalizeHttpBase("wss://demo.onrender.com/"))
    assertEquals("http://192.168.1.5:10000", InternetRelayClient.normalizeHttpBase("ws://192.168.1.5:10000"))
    assertEquals("https://relay.example.com", InternetRelayClient.normalizeHttpBase("relay.example.com"))
  }

  @Test
  fun `default relay url points to render relay and is enabled`() {
    val context = ApplicationProvider.getApplicationContext<Context>()
    val repo = TermuxBundleRepository(context)
    assertEquals("https://termuxcast-internet-relay.onrender.com", repo.getRelayUrl())
    assertTrue(repo.isRelayEnabled())
  }

  @Test
  fun `manifest declares lock-screen wake and wifi permissions`() {
    val context = ApplicationProvider.getApplicationContext<Context>()
    val info =
      context.packageManager.getPackageInfo(
        context.packageName,
        android.content.pm.PackageManager.GET_PERMISSIONS,
      )
    val perms = info.requestedPermissions?.toSet().orEmpty()
    assertTrue(perms.contains(android.Manifest.permission.WAKE_LOCK))
    assertTrue(perms.contains(android.Manifest.permission.ACCESS_WIFI_STATE))
    assertTrue(perms.contains(android.Manifest.permission.REQUEST_IGNORE_BATTERY_OPTIMIZATIONS))
  }

  @Test
  fun `power wake helper works cleanly on robolectric context`() {
    val context = ApplicationProvider.getApplicationContext<Context>()
    // Must not throw and should return boolean states cleanly.
    com.example.service.PowerWakeHelper.isScreenInteractive(context)
    com.example.service.PowerWakeHelper.isDeviceLocked(context)
    com.example.service.PowerWakeHelper.isIgnoringBatteryOptimizations(context)
    assertTrue(com.example.service.PowerWakeHelper.wakeScreen(context, 1000L))
  }

  @Test
  fun `bundled relay server supports device_state and wake control`() {
    val context = ApplicationProvider.getApplicationContext<Context>()
    val repo = TermuxBundleRepository(context)
    val relay = repo.loadBundledFiles().first { it.id == "relay_py" }.content
    assertTrue(relay.contains("latest_device_state"))
    assertTrue(relay.contains("device_state"))
    assertTrue(relay.contains("tcWake"))
    assertTrue(relay.contains("if (!hostOnline || !hostScreenOn) return;"))
  }

  @Test
  fun `readSafeDisplayMetrics returns positive dimensions from application context`() {
    val context = ApplicationProvider.getApplicationContext<Context>()
    val (w, h, dpi) = com.example.service.PowerWakeHelper.readSafeDisplayMetrics(context)
    assertTrue(w > 0)
    assertTrue(h > 0)
    assertTrue(dpi > 0)
  }

  @Test
  fun `main activity launches without crashing`() {
    val controller = org.robolectric.Robolectric.buildActivity(MainActivity::class.java).setup()
    assertTrue(controller.get() != null)
    controller.destroy()
  }

  @Test
  fun `screen cast service handles null and invalid start intents gracefully`() {
    val controller =
      org.robolectric.Robolectric.buildService(com.example.service.ScreenCastService::class.java)
    val svc = controller.create().get()
    assertEquals(android.app.Service.START_NOT_STICKY, svc.onStartCommand(null, 0, 1))
    val badStart =
      android.content.Intent(svc, com.example.service.ScreenCastService::class.java).apply {
        action = com.example.service.ScreenCastService.ACTION_START
      }
    assertEquals(android.app.Service.START_NOT_STICKY, svc.onStartCommand(badStart, 0, 2))
    controller.destroy()
  }
}
