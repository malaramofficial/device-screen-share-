import base64
import io
import os
import re
import subprocess
import threading
import time
from concurrent.futures import ThreadPoolExecutor

from flask import Flask, jsonify, render_template, request
from flask_socketio import SocketIO, emit

try:
    from PIL import Image
    HAS_PILLOW = True
except ImportError:
    HAS_PILLOW = False

app = Flask(__name__)
app.config["SECRET_KEY"] = os.environ.get("SECRET_KEY", "termux-cast-local-secret")
# Threading mode + simple-websocket works reliably in Termux without C-extension build issues.
# Explicit ping settings keep idle connections alive through NAT / Wi-Fi power saving
# and detect dead viewers within ~40s instead of hanging on a stale socket.
socketio = SocketIO(app, cors_allowed_origins="*", async_mode="threading",
                    ping_interval=10, ping_timeout=30)

# Thread pool for non-blocking ADB input commands (tap, swipe, keyevent)
input_executor = ThreadPoolExecutor(max_workers=4)

KEYCODE_MAP = {
    "home": 3,          # KEYCODE_HOME
    "back": 4,          # KEYCODE_BACK
    "recents": 187,     # KEYCODE_APP_SWITCH
    "power": 26,        # KEYCODE_POWER
    "volume_up": 24,    # KEYCODE_VOLUME_UP
    "volume_down": 25,  # KEYCODE_VOLUME_DOWN
    "enter": 66,        # KEYCODE_ENTER
}

# Stream presets: scale relative to native resolution, JPEG quality, target interval (s)
# Balanced is deliberately lighter (0.50 / q55): screencap+encode is the bottleneck,
# so fewer pixels per frame is what actually raises FPS in Termux.
PRESETS = {
    "fast":     {"scale": 0.40, "quality": 45, "interval": 0.04},
    "balanced": {"scale": 0.50, "quality": 55, "interval": 0.05},
    "sharp":    {"scale": 0.75, "quality": 75, "interval": 0.08},
}

state_lock = threading.Lock()
state = {
    "preset": "balanced",
    "connected_clients": 0,
    "adb_serial": None,
    "last_adb_target": os.environ.get("ADB_TARGET", "127.0.0.1:5555"),
    "screen_width": 1080,
    "screen_height": 2400,
    "last_frame_at": 0.0,
    "frames_sent": 0,
}

stream_thread = None
stream_lock = threading.Lock()
# Kept for compatibility, but the loop no longer depends on it alone (see stream_loop):
# a reconnect that raced with a disconnect could leave it set and kill the stream for good.
stream_stop_event = threading.Event()


def run_adb(args, timeout=8):
    return subprocess.run(["adb"] + args, capture_output=True, text=True, timeout=timeout)


def parse_devices(output):
    devices = []
    for line in output.splitlines()[1:]:
        line = line.strip()
        if not line:
            continue
        parts = line.split()
        if len(parts) >= 2:
            devices.append((parts[0], parts[1]))
    return devices


def get_connected_serial():
    try:
        result = run_adb(["devices"], timeout=5)
        devices = parse_devices(result.stdout)
        for serial, status in devices:
            if status == "device":
                with state_lock:
                    state["adb_serial"] = serial
                    if ":" in serial:
                        state["last_adb_target"] = serial
                return serial
    except Exception:
        pass
    with state_lock:
        state["adb_serial"] = None
    return None


def refresh_screen_size(serial):
    try:
        result = run_adb(["-s", serial, "shell", "wm", "size"], timeout=5)
        match = re.search(r"(\d+)x(\d+)", result.stdout)
        if match:
            with state_lock:
                state["screen_width"] = int(match.group(1))
                state["screen_height"] = int(match.group(2))
    except Exception:
        pass


def adb_reconnect(attempt):
    """Best-effort ADB reconnect to the last known target. Returns serial or None."""
    with state_lock:
        target = state["last_adb_target"] or "127.0.0.1:5555"
    try:
        # After a few failures the adb daemon itself may be wedged; restart it once.
        if attempt == 4:
            run_adb(["kill-server"], timeout=5)
            run_adb(["start-server"], timeout=10)
        run_adb(["connect", target], timeout=8)
    except Exception:
        pass
    return get_connected_serial()


def capture_screen_frame(serial, preset_name):
    preset = PRESETS.get(preset_name, PRESETS["balanced"])
    result = subprocess.run(
        ["adb", "-s", serial, "exec-out", "screencap", "-p"],
        capture_output=True,
        timeout=5,
    )
    if result.returncode != 0 or not result.stdout:
        raise RuntimeError("screencap failed")

    png_bytes = result.stdout
    if not HAS_PILLOW:
        return base64.b64encode(png_bytes).decode("ascii"), "png", len(png_bytes)

    image = Image.open(io.BytesIO(png_bytes)).convert("RGB")
    width, height = image.size
    with state_lock:
        state["screen_width"] = width
        state["screen_height"] = height

    scale = preset["scale"]
    if scale < 1.0:
        new_size = (max(1, int(width * scale)), max(1, int(height * scale)))
        image = image.resize(new_size, Image.BILINEAR)

    buffer = io.BytesIO()
    # optimize=True costs a lot of CPU in Termux for a tiny size saving; never use it here.
    image.save(buffer, format="JPEG", quality=preset["quality"], optimize=False)
    jpeg_bytes = buffer.getvalue()
    return base64.b64encode(jpeg_bytes).decode("ascii"), "jpeg", len(jpeg_bytes)


def run_adb_shell(serial, command):
    try:
        subprocess.run(
            ["adb", "-s", serial, "shell"] + command,
            capture_output=True,
            timeout=5,
        )
    except Exception:
        pass


def stream_loop():
    # Latest-frame dropping / backpressure: capture is serial and each frame is
    # emitted synchronously, and we never build a queue of stale frames. If a
    # capture+emit cycle overruns the preset interval we simply skip the sleep
    # and capture a fresh frame, so a slow viewer sees fewer, current frames
    # instead of an ever-growing backlog. (True per-client ack-based dropping
    # would need a viewer ack event; this keeps the wire format unchanged.)
    failures = 0
    while True:
        with state_lock:
            clients = state["connected_clients"]
            preset_name = state["preset"]
        # The loop's source of truth is the client count, not the stop event:
        # a viewer that reconnects during a disconnect can no longer leave a
        # stale stop flag set and permanently kill the stream.
        if clients <= 0:
            break

        started = time.monotonic()
        try:
            serial = get_connected_serial()
            if not serial:
                raise RuntimeError("no adb device")
            frame_b64, fmt, size = capture_screen_frame(serial, preset_name)
            failures = 0
            with state_lock:
                width = state["screen_width"]
                height = state["screen_height"]
                state["last_frame_at"] = time.time()
                state["frames_sent"] += 1; state["fps"] = round(1.0 / max(time.monotonic() - started, 0.001), 1)
            socketio.emit("screen_frame", {
                "image": frame_b64,
                "format": fmt, "mime": "image/" + fmt, "kb": round(size / 1024, 1), "fps": state.get("fps", 0),
                "width": width,
                "height": height,
                "size": size,
                "timestamp": time.time(),
            })
            interval = PRESETS.get(preset_name, PRESETS["balanced"])["interval"]
            elapsed = time.monotonic() - started
            if elapsed < interval:
                socketio.sleep(interval - elapsed)
            # else: overran the interval - drop the stale slot, capture fresh now.
        except Exception as exc:
            failures += 1
            # ADB auto-reconnect with exponential backoff (0.5s -> 5s cap) to the
            # last known target, instead of retrying screencap forever offline.
            serial = adb_reconnect(failures)
            socketio.emit("adb_status", {
                "connected": bool(serial),
                "serial": serial,
                "message": ("ADB reconnected" if serial else
                            "ADB offline - auto-reconnecting (attempt %d): %s" % (failures, exc)),
            })
            socketio.sleep(min(5.0, 0.5 * (2 ** min(failures, 4))))


def ensure_stream_running():
    global stream_thread
    with stream_lock:
        # Always clear any stale stop flag, even if the old thread is still
        # alive - that race was what left the stream dead after a reconnect.
        stream_stop_event.clear()
        if stream_thread is None or not stream_thread.is_alive():
            stream_thread = threading.Thread(target=stream_loop, daemon=True)
            stream_thread.start()


@app.route("/")
def index():
    return render_template("index.html")


@app.route("/api/status")
def api_status():
    serial = get_connected_serial()
    with state_lock:
        return jsonify({
            "adb_connected": bool(serial),
            "adb_serial": serial,
            "preset": state["preset"],
            "screen_width": state["screen_width"],
            "screen_height": state["screen_height"],
            "connected_clients": state["connected_clients"],
            "last_frame_at": state["last_frame_at"],
            "frames_sent": state["frames_sent"],
            "pillow": HAS_PILLOW,
        })


@socketio.on("connect")
def handle_connect():
    with state_lock:
        state["connected_clients"] += 1
        preset_name = state["preset"]
    serial = get_connected_serial()
    if serial:
        refresh_screen_size(serial)
    emit("status", {
        "preset": preset_name,
        "adb_connected": bool(serial),
        "adb_serial": serial,
    })
    # Deterministic (re)start on every connect; safe if already running.
    ensure_stream_running()


@socketio.on("disconnect")
def handle_disconnect():
    with state_lock:
        state["connected_clients"] = max(0, state["connected_clients"] - 1)
        clients = state["connected_clients"]
    if clients == 0:
        # Hint only: stream_loop also checks the client count each iteration,
        # and ensure_stream_running() clears this on the next connect.
        stream_stop_event.set()


@socketio.on("set_preset")
def handle_set_preset(data):
    preset_name = (data or {}).get("preset", "balanced")
    if preset_name in PRESETS:
        with state_lock:
            state["preset"] = preset_name
        emit("status", {"preset": preset_name})


@socketio.on("request_stream")
def handle_request_stream():
    """Viewer watchdog asks for the stream (again) if frames stop arriving."""
    with state_lock:
        if state["connected_clients"] <= 0:
            state["connected_clients"] = 1
    ensure_stream_running()
    serial = get_connected_serial()
    emit("adb_status", {
        "connected": bool(serial),
        "serial": serial,
        "message": "Stream requested" if serial else "ADB offline - auto-reconnecting",
    })


def _serial_or_none():
    with state_lock:
        return state["adb_serial"]


@socketio.on("tap")
def handle_tap(data):
    serial = _serial_or_none() or get_connected_serial()
    if not serial or not data:
        return
    x = int(data.get("x", 0))
    y = int(data.get("y", 0))
    input_executor.submit(run_adb_shell, serial, ["input", "tap", str(x), str(y)])


@socketio.on("swipe")
def handle_swipe(data):
    serial = _serial_or_none() or get_connected_serial()
    if not serial or not data:
        return
    x1 = int(data.get("x1", 0))
    y1 = int(data.get("y1", 0))
    x2 = int(data.get("x2", 0))
    y2 = int(data.get("y2", 0))
    duration = int(data.get("duration", data.get("duration_ms", 300)))
    input_executor.submit(
        run_adb_shell, serial,
        ["input", "swipe", str(x1), str(y1), str(x2), str(y2), str(duration)],
    )


@socketio.on("keyevent")
def handle_keyevent(data):
    serial = _serial_or_none() or get_connected_serial()
    if not serial or not data:
        return
    key = data.get("key") or data.get("action")
    code = KEYCODE_MAP.get(key)
    if code is None:
        try:
            code = int(key)
        except (TypeError, ValueError):
            return
    input_executor.submit(run_adb_shell, serial, ["input", "keyevent", str(code)])


@socketio.on("send_text")
def handle_send_text(data):
    serial = _serial_or_none() or get_connected_serial()
    if not serial or not data:
        return
    text = str(data.get("text", ""))
    if not text:
        return
    # One-shot command typing (no per-key taps). adb joins shell args and
    # the phone shell re-parses them, so escape shell metacharacters and
    # encode spaces as %s (adb input text convention). Note: adb input
    # text cannot type most non-ASCII (Hindi) — the Android app relay
    # "text" command (Accessibility setText) is the Hindi-capable path.
    safe_text = text.replace("%", "%%").replace(" ", "%s")
    safe_text = re.sub(r"([\\\"\'`$&|;<>\(\)\[\]\{\}*?~#!=])", r"\\\1", safe_text)
    if safe_text:
        input_executor.submit(run_adb_shell, serial, ["input", "text", safe_text])


@socketio.on("adb_connect")
def handle_adb_connect(data):
    target = (data or {}).get("target", "127.0.0.1:5555").strip()
    if not re.match(r"^[A-Za-z0-9._-]+:\d+$", target):
        emit("adb_status", {"connected": False, "message": "Invalid target. Use ip:port"})
        return
    with state_lock:
        state["last_adb_target"] = target
    try:
        result = run_adb(["connect", target], timeout=10)
        output = (result.stdout + result.stderr).strip()
    except Exception as exc:
        output = str(exc)
    serial = get_connected_serial()
    if serial:
        refresh_screen_size(serial)
        ensure_stream_running()
    emit("adb_status", {
        "connected": bool(serial),
        "serial": serial,
        "message": output or ("Connected" if serial else "Connection failed"),
    })


if __name__ == "__main__":
    socketio.on("stream_config")(handle_set_preset); port = int(os.environ.get("PORT", "5000"))
    print("Starting TermuxCast server on 0.0.0.0:%d" % port)
    print("Pillow JPEG compression:", "ENABLED" if HAS_PILLOW else "DISABLED (install python-pillow)")
    socketio.run(app, host="0.0.0.0", port=port, allow_unsafe_werkzeug=True)
