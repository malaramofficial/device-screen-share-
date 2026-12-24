# TermuxCast (device-screen-share-)

Remote Android screen viewing + control from a browser. Two ways to run it:

1. **Android app + internet relay (current):** the app in `app/` casts the
   phone screen to the Python relay in `relay_server.py` (Flask + flask-sock),
   deployed on Render as the `netsetu-relay` service. A viewer page on the
   relay shows the screen and sends tap / swipe / key / text back.
   (`relay-node/` is the old Node relay — it is **not** what runs live.)
2. **Termux local server (older):** `app.py` (Flask + Flask-SocketIO) runs in
   Termux on the phone, captures over local ADB (`adb exec-out screencap`),
   and streams to `templates/index.html` on the same network.

## Update the Android app on the phone (exact taps)

Every push to `main` builds a new APK and publishes it at this fixed link —
it never changes, so it can be bookmarked / tapped from chat:

**https://github.com/malaramofficial/device-screen-share-/releases/download/latest-apk/termuxcast.apk**

> ⚠️ Each CI build creates a fresh debug signing key, so the new APK has a
> different signature from the installed app and Android will refuse to
> install it over the top ("App not installed" / signature conflict).
> Uninstalling the old app first is mandatory, every update. Uninstalling
> also wipes the app's saved settings and permissions, so they must be
> granted again after installing.

1. Tap the link above on the phone and let `termuxcast.apk` download fully.
   Do not tap Install yet if the old app is still installed.
2. Uninstall the old app: long-press the **TermuxCast** icon → **Uninstall**
   → confirm. (Or Settings → Apps → TermuxCast → Uninstall.)
3. Open the downloaded file: swipe down → tap the download notification,
   or open **Files/Downloads** → tap `termuxcast.apk`.
4. If Android asks to allow installs from this browser/Files app, tap
   **Settings** → turn on **Allow from this source** → go back.
5. Tap **Install** → wait → tap **Open**.
6. Re-grant **Accessibility**: in the app follow its prompt, or go to
   Settings → Accessibility → Installed apps → **TermuxCast** → turn it
   **On** → **Allow**. Without this, remote taps/swipes will not work.
7. Re-enter the **relay URL and room** in the app if the fields are empty
   (uninstall wiped them).
8. Start the cast and approve the **screen-capture** prompt
   (**Start now** / **Allow**). This prompt appears every time casting
   starts; that is Android's rule, not a bug.
9. Open the viewer link. If the first connect seems stuck for up to about
   a minute, that is the free Render service waking from sleep — wait,
   then retry once.

## Takeover / Handback (who is driving?)

The viewer has **Takeover** and **Handback** buttons:

- **Takeover** = Mala drives the phone himself. The relay then blocks
  Muse's clicks/taps/swipes/keys/text, so the two never fight over the
  screen. The screen cast keeps running — Muse can still watch.
- **Handback** = Muse resumes control.
- The viewer title/banner shows who currently has control, and Muse can
  check at any time via `GET /control/<room_id>` on the relay before
  sending any input.

## Honest performance

- Android app + relay: roughly **20–30 FPS** and **~150–300 ms** delay on a
  good network. On a weak network it adapts down (lower resolution/FPS)
  instead of freezing. Latency is never literally zero — anyone promising
  0 ms over the internet is lying.
- The relay is on Render's **free plan**: it sleeps when idle and takes
  roughly a minute to wake on the first request.
- The older Termux/`screencap` path is much slower (about 5–15 FPS); the
  numbers above are for the Android app path.

## Relay deploy (Render) — dashboard checks still needed

`render.yaml` describes the relay as a Python service, but the existing
`netsetu-relay` service was created manually in the Render dashboard, so
editing `render.yaml` alone does not change it. Either sync it from the
Blueprint (Render dashboard → Blueprints), or check these by hand in the
service's **Settings**:

- Runtime: **Python** (not Node)
- Root Directory: **blank / repo root** (not `relay-node`)
- Build Command: `pip install -r requirements_relay.txt`
- Start Command: `gunicorn --worker-class gthread --workers 1 --threads 32 --timeout 0 --bind 0.0.0.0:$PORT relay_server:app`
- Health Check Path: `/health`
- Auto-Deploy: **On** (deploy on push to `main`). If it is off, pushes do
  nothing until someone taps **Manual Deploy → Deploy latest commit**.
- After deploying, check **Logs** for a clean gunicorn start, and open
  `https://<relay-host>/health` — it should answer OK (first hit may take
  ~1 minute while the free service wakes).

Run the relay locally:

```sh
pip install -r requirements_relay.txt
gunicorn --worker-class gthread --workers 1 --threads 32 --timeout 0 --bind 0.0.0.0:10000 relay_server:app
```

One worker only: rooms and frames live in process memory, so extra workers
would split a room across processes; the 32 gthreads hold the WebSockets.

## Run TermuxCast locally on the phone (older Termux path)

```sh
pkg update && pkg install python android-tools git
pip install flask flask-socketio pillow
# Pair/connect wireless ADB once (Developer options > Wireless debugging),
# or connect to the phone itself:
adb connect 127.0.0.1:5555
adb devices   # must show a device in "device" state
termux-wake-lock
python app.py
```

Then open `http://<phone-ip>:5000` in a browser on the same network. Startup must print `Pillow JPEG compression: ENABLED` — without Pillow it sends raw PNG and FPS collapses.

Presets: **Fast** (0.40 scale, q45), **Balanced** (0.50, q55, default), **Sharp** (0.75, q75). Capture+encode is the bottleneck, so lower presets are much faster; expect roughly 5–15 FPS with screencap-per-frame, not 30.

### Keep it online (important)

Android will kill Termux/ADB in the background unless you do all of these:

1. **Wake-lock:** run `termux-wake-lock` before starting (release with `termux-wake-unlock`).
2. **Battery optimization exclusion:** Settings > Apps > Termux > Battery > **Unrestricted** (wording varies by OEM). Do the same for any Termux:API/Boot helpers you use.
3. Keep the phone on charge / screen timeout long while streaming; keep Wi-Fi on during sleep.
4. If ADB drops, the server now auto-reconnects to the last target with backoff; you can also use the viewer's ADB Connect box (`127.0.0.1:5555`).

### Update the Termux server on the phone

```sh
cd ~/device-screen-share-   # your clone folder
# stop the running server first: Ctrl+C in its Termux session
git pull
termux-wake-lock
python app.py
```

Hard-refresh the viewer page (Ctrl+Shift+R) after updating so it loads the new `index.html`.

## Troubleshooting

- **"App not installed" when updating:** the old app was not uninstalled
  first (signing key changes every CI build). Uninstall TermuxCast, then
  install the downloaded `termuxcast.apk` again.
- **Viewer connects but taps do nothing:** Accessibility for TermuxCast is
  off (re-grant it after every reinstall), or the viewer is in Takeover
  mode — tap **Handback**.
- **First connect hangs ~1 minute:** free Render service waking from sleep.
  Wait and retry once before changing anything.
- **Offline / no frames (Termux path):** check `adb devices`, re-run `adb connect 127.0.0.1:5555`, confirm wake-lock + battery exclusion above, then hard-refresh the viewer. The viewer auto-reconnects and re-requests the stream after 5s without frames.
- **Low FPS (Termux path):** use Fast/Balanced, confirm Pillow is enabled, stay on the same Wi-Fi, avoid Sharp on large screens.
- **Status check (Termux path):** open `/api/status` on the server for ADB state, preset, client count and frames sent.

## Command tap / text (no per-key typing, no visual clicking)

Viewer exposes a command API (device-pixel coordinates). Muse should use
these instead of clicking the cast image or tapping keyboard keys:

```js
tcTap(x, y)                    // exact-coordinate INSTANT tap
tcSwipe(x1, y1, x2, y2, ms)    // one-command swipe
tcText("पूरा text", "insert")  // whole string at cursor (Accessibility setText/paste)
tcText("new query", "replace") // replace field content (address/search box)
tcKey("back")                  // back/home/recents/notifications
```

Wire format: `{"type":"tap","x":360,"y":800,"instant":true}`,
`{"type":"text","text":"...","mode":"insert|replace|append"}`.
Text goes into the currently focused editable field in one operation
(full Hindi/Unicode); tap the field first if it is not focused.
Takeover mode blocks tap/swipe/key/text alike. The viewer also has a
text box (⌨ भेजो / बदलो) and an X/Y Command Tap row for manual use.

Batch (fastest): `tcBatch([{type:"tap",x,y},{type:"text",text,mode:"replace"},{type:"wait",ms:300},{type:"key",action:"back"}])`
or shortcut `tcTapText(x, y, "पूरा text")` — one command, phone executes
the sequence back-to-back with minimal internal delays.

## Speed: light frames, ack, expiry, direct text

- Frames are light by default (400px stream, lower JPEG quality/scale) for
  fast control feedback. **🔍 Sharp** button / `tcSharp()` raises quality
  for ~6 seconds to read small text.
- Every tap/swipe/key/text/batch carries `id` + `expires_at`. Relay acks
  immediately (`queued`), phone acks `executed`/`failed`; viewer badge
  shows ✓ हो गया. Do not re-tap while waiting.
- Commands older than 3s (batch steps: 3s after their scheduled time) are
  dropped as `expired` at relay, host queue, and phone — delayed taps
  never land on a changed screen. Takeover cancels all queued commands.
- `⌨ भेजो` insert is direct (setText, focus recovery, verified landing);
  paste/long-press is only a last-resort fallback.
