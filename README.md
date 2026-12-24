# TermuxCast (device-screen-share-)

Remote Android screen viewing + control from a browser. The server (`app.py`, Flask + Flask-SocketIO) runs in **Termux on the phone**, captures the screen over local ADB (`adb exec-out screencap`), JPEG-encodes frames, and streams them over Socket.IO (websocket) to `templates/index.html`. Tap / swipe / key / text from the viewer are sent back and executed with `adb shell input`.

This repo also contains a separate NetSetu system: the Android app in `app/` and its WebSocket room relay in `relay-node/` (`node server.js`, host/friend pairing by room + PIN).

## Run TermuxCast on the phone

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

## Keep it online (important)

Android will kill Termux/ADB in the background unless you do all of these:

1. **Wake-lock:** run `termux-wake-lock` before starting (release with `termux-wake-unlock`).
2. **Battery optimization exclusion:** Settings > Apps > Termux > Battery > **Unrestricted** (wording varies by OEM). Do the same for any Termux:API/Boot helpers you use.
3. Keep the phone on charge / screen timeout long while streaming; keep Wi-Fi on during sleep.
4. If ADB drops, the server now auto-reconnects to the last target with backoff; you can also use the viewer's ADB Connect box (`127.0.0.1:5555`).

## Update on the phone

```sh
cd ~/device-screen-share-   # your clone folder
# stop the running server first: Ctrl+C in its Termux session
git pull
termux-wake-lock
python app.py
```

Hard-refresh the viewer page (Ctrl+Shift+R) after updating so it loads the new `index.html`.

## Relay (NetSetu)

```sh
cd relay-node && npm install && node server.js
```

## Troubleshooting

- **Offline / no frames:** check `adb devices`, re-run `adb connect 127.0.0.1:5555`, confirm wake-lock + battery exclusion above, then hard-refresh the viewer. The viewer auto-reconnects and re-requests the stream after 5s without frames.
- **Low FPS:** use Fast/Balanced, confirm Pillow is enabled, stay on the same Wi-Fi, avoid Sharp on large screens.
- **Status check:** open `/api/status` on the server for ADB state, preset, client count and frames sent.
