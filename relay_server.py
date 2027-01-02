import json
import os
import socket
import threading
import time
from collections import defaultdict, deque

from flask import Flask, jsonify, render_template_string
from flask_sock import Sock

app = Flask(__name__)
sock = Sock(app)

rooms_lock = threading.Lock()
host_conns = {}                    # room_id -> _HostConn (current host only)
viewer_conns = defaultdict(set)    # room_id -> set(_ViewerConn)
latest_meta = {}                   # room_id -> {"width": int, "height": int}
latest_frame = {}                  # room_id -> bytes (last JPEG frame)
latest_video_config = {}           # room_id -> TCH1 config packet
latest_video_key = {}              # room_id -> TCH1 keyframe packet
latest_device_state = {}           # room_id -> {"screen_on": bool, "locked": bool}
host_control_conns = {}            # room_id -> _HostConn (priority commands)
viewer_control_conns = defaultdict(set)  # room_id -> set(_ViewerConn)
# room_id -> {"owner": "muse"|"mala", "since": epoch_ms,
#             "log": [{"owner": ..., "since": epoch_ms}, ...]} (last ~50)
control_states = {}

AUDIO_PREFIX = b"TCAU"
VIDEO_PREFIX = b"TCH1"
VIDEO_QUEUE_MAX = 12  # ~0.4s at 30fps: drop stale video, never lag seconds
AUDIO_QUEUE_MAX = 8
CONTROL_LOG_MAX = 50
BLOCKED_NOTICE_INTERVAL = 1.0  # seconds, per viewer
COMMAND_TTL_MS = 3000  # tap/text/batch older than this never execute
COMMAND_TYPES = ("tap", "swipe", "key", "text", "batch",
                 "drag", "longpress", "doubletap", "pinch",
                 "touch", "ime_key", "ime_text")


def _now_ms():
    return int(time.time() * 1000)


def _control_state_locked(room_id):
    """Return the room's control state dict, creating the default if needed.
    Caller must hold rooms_lock."""
    state = control_states.get(room_id)
    if state is None:
        state = {"owner": "muse", "since": _now_ms(), "log": []}
        control_states[room_id] = state
    return state


def _control_msg_locked(room_id):
    state = _control_state_locked(room_id)
    return {"type": "control_state", "owner": state["owner"],
            "since": state["since"]}


def _force_close(ws):
    """Abruptly close a websocket's underlying socket.

    ws.close() sends a close frame with sendall(), which can block on a
    slow peer and race the connection's sender thread. shutdown() instead
    unblocks both a stuck send and the receive loop immediately. Used for
    replaced hosts and already-broken connections, where a polite close
    frame does not matter."""
    raw = getattr(ws, "sock", None)
    if raw is not None:
        try:
            raw.shutdown(socket.SHUT_RDWR)
        except Exception:
            pass
        try:
            raw.close()
        except Exception:
            pass
    else:
        try:
            ws.close()
        except Exception:
            pass


class _ViewerConn:
    """One viewer connection with its own sender thread.

    The host receive loop only deposits into this object and returns, so a
    slow/stuck viewer can never block frames or clicks for anyone else.
    Sending priority: control messages first, then audio (small bounded
    queue, oldest dropped), then the latest video frame. Frames are never
    queued: a newer frame overwrites an unsent older one (stale drop).
    """

    def __init__(self, ws, room_id):
        self.ws = ws
        self.room_id = room_id
        self.cond = threading.Condition()
        self.control_q = deque()
        self.audio_q = deque()
        self.video_q = deque()
        self.frame = None
        self.closed = False
        self.cleaned = False
        self.last_activity = time.monotonic()
        self.last_blocked_notice = 0.0
        self.thread = threading.Thread(
            target=self._run, name=f"viewer-sender-{room_id}", daemon=True)

    def start(self):
        self.thread.start()

    def enqueue_control(self, msg):
        with self.cond:
            if self.closed:
                return
            self.control_q.append(msg)
            self.cond.notify()

    def enqueue_frame(self, data):
        with self.cond:
            if self.closed:
                return
            self.frame = data  # overwrite stale unsent frame
            self.cond.notify()

    def enqueue_video(self, data):
        kind = data[4] if len(data) > 4 else 0
        with self.cond:
            if self.closed:
                return
            if len(self.video_q) >= VIDEO_QUEUE_MAX:
                # Viewer too slow: drop everything until next keyframe.
                self.video_q.clear()
                if kind == 0:
                    return
            self.video_q.append(data)
            self.cond.notify()

    def enqueue_audio(self, data):
        with self.cond:
            if self.closed:
                return
            while len(self.audio_q) >= AUDIO_QUEUE_MAX:
                self.audio_q.popleft()  # drop oldest, never block
            self.audio_q.append(data)
            self.cond.notify()

    def stop(self):
        with self.cond:
            self.closed = True
            self.cond.notify()

    def close_socket(self):
        _force_close(self.ws)

    def _run(self):
        failed = False
        while True:
            with self.cond:
                while (not self.closed and not self.control_q
                       and not self.video_q and not self.audio_q and self.frame is None):
                    self.cond.wait()
                if self.closed:
                    return
                if self.control_q:
                    data = self.control_q.popleft()
                elif self.video_q:
                    data = self.video_q.popleft()
                elif self.audio_q:
                    data = self.audio_q.popleft()
                else:
                    data = self.frame
                    self.frame = None
            try:
                self.ws.send(data)
            except Exception:
                failed = True
                break
        if failed:
            # Send failed: clean up this connection only.
            _cleanup_viewer(self)
            self.close_socket()


class _HostConn:
    """One host connection. Viewer->host commands and relay->host control
    messages go through this queue + sender thread, so a slow host socket
    never blocks a viewer thread. Frames only flow host->viewer, so clicks
    never queue behind frames."""

    def __init__(self, ws, room_id):
        self.ws = ws
        self.room_id = room_id
        self.cond = threading.Condition()
        self.control_q = deque()
        self.closed = False
        self.last_activity = time.monotonic()
        self.thread = threading.Thread(
            target=self._run, name=f"host-sender-{room_id}", daemon=True)

    def start(self):
        self.thread.start()

    def enqueue_control(self, msg):
        with self.cond:
            if self.closed:
                return
            # Live-drag moves supersede each other: drop queued older
            # moves so down/up never wait behind stale positions.
            try:
                _p = json.loads(msg) if isinstance(msg, str) else None
            except Exception:
                _p = None
            if (isinstance(_p, dict) and _p.get("type") == "touch"
                    and _p.get("phase") == "move"):
                kept = deque()
                for old in self.control_q:
                    try:
                        _o = json.loads(old) if isinstance(old, str) else None
                    except Exception:
                        _o = None
                    if (isinstance(_o, dict) and _o.get("type") == "touch"
                            and _o.get("phase") == "move"):
                        continue
                    kept.append(old)
                self.control_q = kept
            self.control_q.append(msg)
            self.cond.notify()

    def stop(self):
        with self.cond:
            self.closed = True
            self.cond.notify()

    def close_socket(self):
        _force_close(self.ws)

    def _run(self):
        while True:
            with self.cond:
                while not self.closed and not self.control_q:
                    self.cond.wait()
                if self.closed:
                    return
                data = self.control_q.popleft()
            # Stale-command expiry: a tap/text that sat in this queue past
            # its deadline must never land on a changed screen.
            try:
                _p = json.loads(data) if isinstance(data, str) else None
            except Exception:
                _p = None
            if isinstance(_p, dict) and _p.get("type") in COMMAND_TYPES:
                # Relay-clock deadline (stamped on receipt): viewer/phone
                # clock skew can neither revive a stale tap nor kill a
                # fresh one. Remaining TTL travels to the phone, which
                # enforces it on its monotonic clock.
                _exp = _p.get("_relay_deadline_ms", _p.get("expires_at"))
                if isinstance(_exp, (int, float)):
                    _remain = int(_exp - _now_ms())
                    if _remain <= 0:
                        if not (_p.get("type") == "touch"
                                and _p.get("phase") == "move"):
                            _notify_viewers(self.room_id, json.dumps({
                                "type": "cmd_ack", "id": _p.get("id"),
                                "cmd": _p.get("type"), "status": "expired"}))
                        continue
                    _p["ttl_ms"] = _remain
                    data = json.dumps(_p)
            try:
                self.ws.send(data)
            except Exception:
                # Unblock the host receive loop; it does the room cleanup
                # (and only sends host_offline if still the current host).
                self.close_socket()
                return


def _notify_viewers(room_id, msg):
    with rooms_lock:
        viewers = list(viewer_control_conns[room_id]) or list(viewer_conns[room_id])
    for v in viewers:
        v.enqueue_control(msg)


def _notify_host(room_id, msg):
    with rooms_lock:
        host = host_control_conns.get(room_id) or host_conns.get(room_id)
    if host is not None:
        host.enqueue_control(msg)


def _cleanup_viewer(conn):
    """Remove a viewer once; tell the host the new viewer_count."""
    with rooms_lock:
        if conn.cleaned:
            return
        conn.cleaned = True
        viewer_conns[conn.room_id].discard(conn)
        host = host_conns.get(conn.room_id)
        count = len(viewer_conns[conn.room_id])
    conn.stop()
    if host is not None:
        host.enqueue_control(
            json.dumps({"type": "viewer_count", "count": count}))


def _set_owner(room_id, owner):
    """Change (or re-sync) the room owner and broadcast control_state to
    every viewer and the host. Returns the broadcast message."""
    with rooms_lock:
        state = _control_state_locked(room_id)
        if state["owner"] != owner:
            state["owner"] = owner
            state["since"] = _now_ms()
            state["log"].append({"owner": owner, "since": state["since"]})
            del state["log"][:-CONTROL_LOG_MAX]
        msg = json.dumps(_control_msg_locked(room_id))
        viewers = list(viewer_conns[room_id])
        host = host_conns.get(room_id)
    for v in viewers:
        v.enqueue_control(msg)
    if host is not None:
        host.enqueue_control(msg)
    return msg


VIEWER_HTML = """<!DOCTYPE html>
<html lang="en">
<head>
  <meta charset="UTF-8" />
  <meta name="viewport" content="width=device-width, initial-scale=1.0, maximum-scale=1.0, user-scalable=no" />
  <title>TermuxCast Internet Remote — {{ room_id }}</title>
  <style>
    :root {
      --bg: #0b0f14; --surface: #131a22; --elevated: #1b2430; --border: #283546;
      --text: #eef4f8; --muted: #93a6bb; --accent: #10b981; --accent-soft: rgba(16,185,129,.18);
      --warn: #f59e0b; --warn-soft: rgba(245,158,11,.18); --danger: #ef4444;
    }
    * { box-sizing: border-box; -webkit-tap-highlight-color: transparent; }
    html, body {
      margin: 0; padding: 0; height: 100%; overflow: hidden; color: var(--text);
      background: radial-gradient(circle at top, #13202d 0%, var(--bg) 60%);
      font-family: -apple-system, BlinkMacSystemFont, "Segoe UI", Roboto, sans-serif;
    }
    .shell {
      display: flex; flex-direction: column; height: 100dvh; max-width: 720px;
      margin: 0 auto; padding: 10px 12px; gap: 10px;
    }
    .topbar {
      display: flex; align-items: center; justify-content: space-between;
      background: var(--surface); border: 1px solid var(--border);
      border-radius: 14px; padding: 8px 12px; gap: 8px; flex-shrink: 0;
    }
    .brand { display: flex; align-items: center; gap: 8px; font-weight: 700; font-size: 14px; min-width: 0; }
    .brand span:last-child { white-space: nowrap; overflow: hidden; text-overflow: ellipsis; }
    .dot { width: 10px; height: 10px; border-radius: 50%; background: var(--warn); flex-shrink: 0; }
    .dot.online { background: var(--accent); box-shadow: 0 0 8px var(--accent); }
    .dot.offline { background: var(--danger); }
    .badges { display: flex; gap: 6px; font-family: monospace; font-size: 11px; color: var(--muted); flex-shrink: 0; }
    .badge { background: var(--elevated); border: 1px solid var(--border); padding: 3px 8px; border-radius: 999px; white-space: nowrap; }
    .stage {
      position: relative; flex: 1; min-height: 0; display: flex; align-items: center; justify-content: center;
      background: #06090c; border: 1px solid var(--border); border-radius: 18px; overflow: hidden; padding: 6px;
    }
    #screenCanvas {
      max-width: 100%; max-height: 100%; width: auto; height: auto;
      border-radius: 10px; touch-action: none; user-select: none; cursor: crosshair;
      box-shadow: 0 12px 32px rgba(0,0,0,.55);
    }
    /* Last frame stays visible, just dimmed, while offline/reconnecting. */
    .stage.dimmed #screenCanvas { filter: brightness(.45) saturate(.7); }
    .overlay {
      position: absolute; inset: 0; display: flex; flex-direction: column; align-items: center; justify-content: center;
      text-align: center; padding: 24px; gap: 8px; color: var(--text);
      background: rgba(11,15,20,.45); pointer-events: none;
    }
    .overlay.hidden { display: none; }
    .overlay strong { font-size: 17px; text-shadow: 0 2px 10px rgba(0,0,0,.9); }
    .overlay span { color: var(--muted); text-shadow: 0 2px 10px rgba(0,0,0,.9); }
    .control-banner {
      position: absolute; top: 10px; left: 50%; transform: translateX(-50%);
      max-width: calc(100% - 20px); text-align: center; pointer-events: none;
      background: rgba(120,72,0,.82); border: 1px solid var(--warn); color: #fff7e6;
      font-weight: 700; font-size: 15px; padding: 9px 16px; border-radius: 999px;
      box-shadow: 0 8px 24px rgba(0,0,0,.5); z-index: 3;
    }
    .control-banner.hidden, .toast.hidden { display: none; }
    .control-banner.flash { animation: bannerFlash .45s ease-in-out 2; }
    @keyframes bannerFlash {
      0%, 100% { transform: translateX(-50%) scale(1); }
      50% { transform: translateX(-50%) scale(1.07); background: rgba(180,40,40,.9); border-color: var(--danger); }
    }
    .toast {
      position: absolute; top: 58px; left: 50%; transform: translateX(-50%);
      max-width: calc(100% - 20px); text-align: center; pointer-events: none;
      background: rgba(6,80,55,.88); border: 1px solid var(--accent); color: #eafff5;
      font-weight: 700; font-size: 16px; padding: 10px 18px; border-radius: 999px;
      box-shadow: 0 8px 24px rgba(0,0,0,.5); z-index: 3;
    }
    .control-bar { flex-shrink: 0; }
    .text-bar { display:flex; gap:8px; padding:8px 10px; background:rgba(10,16,24,.92); }
    .text-bar input { flex:1; min-width:0; padding:12px; border-radius:10px; border:1px solid #2b3b4d; background:#0d1622; color:var(--text); font-size:16px; }
    .text-bar button { padding:12px 14px; border-radius:10px; border:1px solid #2b3b4d; background:var(--accent-soft); color:var(--text); font-weight:700; cursor:pointer; }
    #takeoverBtn {
      width: 100%; height: 54px; border-radius: 14px; cursor: pointer;
      background: var(--surface); border: 1px solid var(--border);
      color: var(--text); font-size: 17px; font-weight: 800;
    }
    #takeoverBtn:active { background: var(--accent-soft); border-color: var(--accent); }
    #takeoverBtn.owner-mala {
      background: var(--warn-soft); border-color: var(--warn); color: var(--warn);
    }
    #takeoverBtn.armed {
      background: rgba(239,68,68,.2); border-color: var(--danger); color: #fecaca;
    }
    .nav {
      display: grid; grid-template-columns: repeat(6, 1fr); gap: 8px; flex-shrink: 0;
      padding-bottom: env(safe-area-inset-bottom, 0px);
    }
    .nav button {
      height: 48px; background: var(--surface); border: 1px solid var(--border); border-radius: 12px;
      color: var(--text); font-size: 13px; font-weight: 600; cursor: pointer;
    }
    .nav button:active { background: var(--accent-soft); border-color: var(--accent); color: var(--accent); }
    .ripple {
      position: absolute; width: 28px; height: 28px; border-radius: 50%;
      border: 2px solid var(--accent); background: var(--accent-soft);
      transform: translate(-50%,-50%) scale(.5); pointer-events: none;
      animation: rip .4s ease-out forwards;
    }
    @keyframes rip { to { transform: translate(-50%,-50%) scale(2.1); opacity: 0; } }
    .blender-bar { flex-shrink: 0; display: flex; flex-direction: column; gap: 6px; }
    .blender-row { display: flex; gap: 6px; flex-wrap: wrap; }
    .blender-row button {
      flex: 1 1 auto; min-width: 44px; height: 42px; padding: 0 8px;
      background: var(--surface); border: 1px solid var(--border);
      border-radius: 10px; color: var(--text); font-size: 13px;
      font-weight: 700; cursor: pointer;
    }
    .blender-row button:active { background: var(--accent-soft); border-color: var(--accent); }
    .blender-row button.on {
      background: var(--accent-soft); border-color: var(--accent); color: var(--accent);
    }
    .blender-row.keys button { min-width: 38px; font-family: monospace; }
  </style>
</head>
<body>
  <div class="shell">
    <header class="topbar">
      <div class="brand"><span id="dot" class="dot"></span><span>TermuxCast Relay ({{ room_id }})</span></div>
      <div class="badges">
        <span id="stateBadge" class="badge">Connecting</span>
        <span id="latencyBadge" class="badge">-- ms</span>
        <span id="resBadge" class="badge">-- x --</span>
        <span id="fpsBadge" class="badge">0 FPS</span>
        <span id="ackBadge" class="badge">—</span>
      </div>
    </header>
    <main id="stage" class="stage">
      <canvas id="screenCanvas" width="540" height="1200"></canvas>
      <div id="controlBanner" class="control-banner hidden">Mala खुद चला रहे हैं — Muse रुका है</div>
      <div id="toast" class="toast hidden">Handback — Muse शुरू करे</div>
      <div id="overlay" class="overlay">
        <strong id="overlayTitle">Connecting...</strong>
        <span id="overlayDesc">Waiting for host phone ({{ room_id }}) to stream frames.</span>
      </div>
    </main>
    <div class="control-bar">
      <button id="takeoverBtn" type="button">✋ Takeover (मैं चलाऊँगा)</button>
    </div>
    <form class="text-bar" id="textForm">
      <input id="textInput" type="text" autocomplete="off" placeholder="पूरा text यहाँ लिखो — एक साथ phone में जाएगा" />
      <button type="submit" title="Cursor पर डालो">⌨ भेजो</button>
      <button type="button" id="textReplaceBtn" title="Field का पुराना text हटाकर ये डालो">बदलो</button>
    </form>
    <form class="text-bar" id="tapForm">
      <input id="tapX" type="number" inputmode="numeric" placeholder="X" style="max-width:90px" />
      <input id="tapY" type="number" inputmode="numeric" placeholder="Y" style="max-width:90px" />
      <button type="submit" title="Exact coordinates पर तुरंत tap">👆 Command Tap</button>
      <button type="button" id="sharpBtn" title="कुछ सेकंड साफ़ frame">🔍 Sharp</button>
    </form>
    <div class="blender-bar" id="blenderBar">
      <div class="blender-row">
        <button type="button" id="dragModeBtn" title="Blender: ungli dabakar kheenchna (live drag)">🖱 Drag: Band</button>
        <button type="button" id="zoomInBtn" title="Do ungli pinch — zoom bada">🔍+ Zoom</button>
        <button type="button" id="zoomOutBtn" title="Do ungli pinch — zoom chhota">🔍− Zoom</button>
        <button type="button" id="longPressBtn" title="Agla tap long-press hoga (dabaye rakho)">👇 Long Press</button>
        <button type="button" id="doubleTapBtn" title="Agla tap double-tap hoga">👆👆 Double</button>
      </div>
      <div class="blender-row keys" id="keyPad">
        <button type="button" data-mod="ctrl">Ctrl</button>
        <button type="button" data-mod="shift">Shift</button>
        <button type="button" data-mod="alt">Alt</button>
        <button type="button" data-bkey="g">G</button>
        <button type="button" data-bkey="r">R</button>
        <button type="button" data-bkey="s">S</button>
        <button type="button" data-bkey="x">X</button>
        <button type="button" data-bkey="y">Y</button>
        <button type="button" data-bkey="z">Z</button>
        <button type="button" data-bkey="e">E</button>
        <button type="button" data-bkey="tab">Tab</button>
        <button type="button" data-bkey="esc">Esc</button>
        <button type="button" data-bkey="enter">Enter</button>
        <button type="button" data-bkey="backspace">⌫</button>
      </div>
      <div class="blender-row keys" id="numPad">
        <button type="button" data-bkey="1">1</button>
        <button type="button" data-bkey="2">2</button>
        <button type="button" data-bkey="3">3</button>
        <button type="button" data-bkey="4">4</button>
        <button type="button" data-bkey="5">5</button>
        <button type="button" data-bkey="6">6</button>
        <button type="button" data-bkey="7">7</button>
        <button type="button" data-bkey="8">8</button>
        <button type="button" data-bkey="9">9</button>
        <button type="button" data-bkey="0">0</button>
        <button type="button" data-bkey="dot">.</button>
        <button type="button" data-bkey="minus">−</button>
      </div>
    </div>
    <nav class="nav">
      <button type="button" data-key="back">◀ Back</button>
      <button type="button" data-key="home">● Home</button>
      <button type="button" data-key="recents">■ Recents</button>
      <button type="button" data-key="notifications">▾ Shade</button>
      <button type="button" id="powerBtn" title="Screen Wake / Lock">☀ Wake</button>
      <button type="button" id="audioEnable">🔊 Audio</button>
    </nav>
  </div>
  <script>
    const roomId = {{ room_id|tojson }};
    const proto = location.protocol === "https:" ? "wss:" : "ws:";
    const wsUrl = `${proto}//${location.host}/ws/viewer/${encodeURIComponent(roomId)}`;
    const baseTitle = document.title;
    const canvas = document.getElementById("screenCanvas");
    const ctx = canvas.getContext("2d");
    const stage = document.getElementById("stage");
    const dot = document.getElementById("dot");
    const overlay = document.getElementById("overlay");
    const overlayTitle = document.getElementById("overlayTitle");
    const overlayDesc = document.getElementById("overlayDesc");
    const resBadge = document.getElementById("resBadge");
    const fpsBadge = document.getElementById("fpsBadge");
    const latencyBadge = document.getElementById("latencyBadge");
    const stateBadge = document.getElementById("stateBadge");
    const controlBanner = document.getElementById("controlBanner");
    const toast = document.getElementById("toast");
    const takeoverBtn = document.getElementById("takeoverBtn");
    const powerBtn = document.getElementById("powerBtn");

    let ws = null;
    let cws = null; // priority command channel
    let videoDecoder = null, videoConfigured = false, needKey = true, lastVideoAt = 0;
    let lastDrawnAt = Date.now(), lastKeyframeReqAt = 0, lastVideoRecoveryAt = 0;
    let devW = 1080, devH = 2400;
    let hasFrame = false;
    let hostOnline = false;
    let hostScreenOn = true;
    let hostLocked = false;
    function applyDeviceState(msg) {
      const wasOff = !hostScreenOn;
      hostScreenOn = msg.screen_on !== false;
      hostLocked = !!msg.locked;
      if (powerBtn) powerBtn.textContent = hostScreenOn ? "⏻ Lock" : "☀ Wake";
      if (!hostScreenOn) {
        fpsBadge.textContent = "OFF";
        setState("Screen Off", "Phone screen is off",
          "Device is locked/asleep. Tap Wake or click the screen to wake it up.");
      } else if (wasOff) {
        lastDrawnAt = Date.now();
        needKey = true;
        setState(hostLocked ? "Locked" : "Live");
        requestKeyframeThrottled();
      } else if (hostLocked && hostOnline) {
        stateBadge.textContent = "Locked";
      } else if (hostOnline && hasFrame) {
        setState("Live");
      }
    }
    let startPt = null;
    let frameTimestamps = [];
    let isDrawing = false;
    let pendingBlob = null;
    let audioContext = null;
    let audioEnabled = false;
    let nextAudioTime = 0;
    let owner = "muse";
    let ownerKnown = false;
    let armed = false;
    let armTimer = null;
    let toastTimer = null;
    let titleTimer = null;
    let reconnectAttempt = 0;
    let reconnectTimer = null;
    let pingTimer = null;
    let watchdogTimer = null;
    let lastMsgAt = 0;
    let rttEma = null;
    let currentState = "";

    function setState(state, title, desc) {
      if (state === currentState && !title
          && overlay.classList.contains("hidden")) return;
      currentState = state;
      stateBadge.textContent = state;
      dot.className = "dot" + (state === "Live" ? " online"
        : (state === "Reconnecting" || state === "Host offline") ? " offline" : "");
      if (title) {
        overlayTitle.textContent = title;
        overlayDesc.textContent = desc || "";
        overlay.classList.remove("hidden");
        stage.classList.toggle("dimmed", hasFrame);
      } else {
        overlay.classList.add("hidden");
        stage.classList.remove("dimmed");
      }
    }

    function noteFrameDrawn() {
      lastDrawnAt = Date.now();
      const now = performance.now();
      frameTimestamps.push(now);
      frameTimestamps = frameTimestamps.filter((t) => now - t < 1000);
      fpsBadge.textContent = `${frameTimestamps.length} FPS`;
      if (!hasFrame) hasFrame = true;
      if (hostOnline) setState("Live");
    }

    // Latest-frame-only decode: while one frame decodes, only the newest
    // pending frame is kept; older ones are dropped, never queued.
    // createImageBitmap decodes off the main thread where available.
    function drawBlobFrame(blob) {
      if (isDrawing) {
        pendingBlob = blob;
        return;
      }
      isDrawing = true;
      const finish = () => {
        isDrawing = false;
        if (pendingBlob) {
          const next = pendingBlob;
          pendingBlob = null;
          drawBlobFrame(next);
        }
      };
      const drawBitmap = (bmp, w, h) => {
        if (canvas.width !== w || canvas.height !== h) {
          canvas.width = w;
          canvas.height = h;
        }
        ctx.drawImage(bmp, 0, 0);
        noteFrameDrawn();
      };
      if (window.createImageBitmap) {
        createImageBitmap(blob).then((bmp) => {
          try { drawBitmap(bmp, bmp.width, bmp.height); }
          finally { if (bmp.close) bmp.close(); finish(); }
        }).catch(() => finish());
      } else {
        const url = URL.createObjectURL(blob);
        const img = new Image();
        img.onload = () => {
          drawBitmap(img, img.naturalWidth, img.naturalHeight);
          URL.revokeObjectURL(url);
          finish();
        };
        img.onerror = () => { URL.revokeObjectURL(url); finish(); };
        img.src = url;
      }
    }

    function enableAudio() {
      const AudioCtx = window.AudioContext || window.webkitAudioContext;
      if (!AudioCtx) return;
      if (!audioContext) audioContext = new AudioCtx();
      audioContext.resume().then(() => {
        audioEnabled = true;
        document.getElementById("audioEnable").textContent = "🔊 Audio on";
      }).catch(() => {
        document.getElementById("audioEnable").textContent = "Tap to enable audio";
      });
    }

    function playAudioPacket(buffer) {
      if (!audioEnabled || !audioContext || buffer.byteLength < 10) return;
      const view = new DataView(buffer);
      if (view.getUint8(0) !== 0x54 || view.getUint8(1) !== 0x43 ||
          view.getUint8(2) !== 0x41 || view.getUint8(3) !== 0x55) return;
      const sampleRate = view.getInt32(4, true);
      const channels = view.getInt16(8, true);
      if (!sampleRate || channels < 1 || channels > 2) return;
      const samples = (buffer.byteLength - 10) / 2;
      const frames = Math.floor(samples / channels);
      if (frames <= 0) return;
      const audioBuffer = audioContext.createBuffer(channels, frames, sampleRate);
      const pcm = new Int16Array(buffer, 10, frames * channels);
      for (let ch = 0; ch < channels; ch++) {
        const channelData = audioBuffer.getChannelData(ch);
        for (let i = 0; i < frames; i++) {
          channelData[i] = pcm[i * channels + ch] / 32768;
        }
      }
      const source = audioContext.createBufferSource();
      source.buffer = audioBuffer;
      source.connect(audioContext.destination);
      const startAt = Math.max(audioContext.currentTime + 0.035, nextAudioTime);
      source.start(startAt);
      nextAudioTime = startAt + audioBuffer.duration;
    }

    document.getElementById("audioEnable").addEventListener("click", enableAudio);

    const ackBadge = document.getElementById("ackBadge");
    const pendingCmds = new Map();
    const silentCmds = new Set(); // touch-move ids: ack never shown
    const terminalCmds = new Set();
    let cmdSeq = 0;
    window.tcLastAck = null;
    function showAck(id, status) {
      // A terminal ack is final: a late queued/expired duplicate (two
      // channels race) must never overwrite a true "हो गया", and vice versa.
      if (id && terminalCmds.has(id)) return;
      if (id && status !== "queued") {
        terminalCmds.add(id);
        if (terminalCmds.size > 200) terminalCmds.delete(terminalCmds.values().next().value);
      }
      ackBadge.textContent = status === "executed" ? "✓ हो गया"
        : status === "queued" ? "… भेजा"
        : status === "expired" ? "⌛ पुराना रद्द"
        : status === "blocked" ? "✋ रुका है"
        : status === "failed" ? "✗ नहीं हुआ"
        : status === "unknown" ? "… जवाब नहीं" : status;
      window.tcLastAck = { id, status, at: Date.now() };
    }
    function sendCmd(obj) {
      const sock = (cws && cws.readyState === WebSocket.OPEN) ? cws : ws;
      if (!sock || sock.readyState !== WebSocket.OPEN) return null;
      if (["tap","swipe","key","text","batch","drag","longpress","doubletap","pinch","touch","ime_key","ime_text"].includes(obj.type)) {
        // Every command carries an id + expiry: relay acks at once, phone
        // acks on execution, and anything older than 3s is dropped instead
        // of landing late on a changed screen. No need to tap twice.
        obj.id = obj.id || `c${Date.now().toString(36)}-${++cmdSeq}`;
        obj.sent_at = Date.now();
        // Short TTL for gestures: a tap/swipe that cannot land within
        // 1.5s is stale and must be cancelled, not land on a new screen.
        // Drag/pinch/long-press carry their real duration: TTL must
        // cover the whole gesture or the relay would cancel it midway.
        obj.ttl_ms = obj.type === "batch" ? 10000
          : obj.type === "text" ? 3000
          : ["drag","pinch","longpress"].includes(obj.type)
            ? Math.min(15000, (obj.duration || 800) + 6000)
          : obj.type === "touch"
            ? (obj.phase === "up" ? 12000
               : obj.phase === "down" ? 4000 : 2500)
          : 1500;
        obj.expires_at = obj.sent_at + obj.ttl_ms;
        if (obj.type === "touch" && obj.phase === "move") {
          // Moves stream ~20/s; their acks must not flicker over the
          // down/up result. The up ack is the drag's verdict.
          silentCmds.add(obj.id);
          if (silentCmds.size > 300) silentCmds.delete(silentCmds.values().next().value);
        } else {
          pendingCmds.set(obj.id, obj.type);
          showAck(obj.id, "queued");
          setTimeout(() => {
            // No ack != expired: it may have executed. Say so honestly.
            if (pendingCmds.delete(obj.id)) showAck(obj.id, "unknown");
          }, obj.ttl_ms + 2500);
        }
      }
      sock.send(JSON.stringify(obj));
      return obj.id || null;
    }
    document.getElementById("sharpBtn").addEventListener("click", () =>
      sendCmd({ type: "frame_quality", mode: "sharp" }));
    window.tcSharp = () => sendCmd({ type: "frame_quality", mode: "sharp" });

    // ---- Takeover / Handback ----
    function disarm() {
      armed = false;
      if (armTimer) { clearTimeout(armTimer); armTimer = null; }
      takeoverBtn.classList.remove("armed");
      renderOwner();
    }
    function renderOwner() {
      if (armed) return;
      takeoverBtn.classList.toggle("owner-mala", owner === "mala");
      takeoverBtn.textContent = owner === "mala"
        ? "↩ Handback (Muse शुरू करे)"
        : "✋ Takeover (मैं चलाऊँगा)";
      controlBanner.classList.toggle("hidden", owner !== "mala");
    }
    function applyControlState(newOwner) {
      const prev = owner;
      const wasKnown = ownerKnown;
      owner = newOwner === "mala" ? "mala" : "muse";
      ownerKnown = true;
      disarm();
      if (titleTimer) { clearTimeout(titleTimer); titleTimer = null; }
      if (owner === "mala") {
        document.title = `[Mala चला रहे हैं] ${baseTitle}`;
        toast.classList.add("hidden");
      } else if (wasKnown && prev === "mala") {
        // Handback: clear transient signal so a watching Muse browser
        // task sees it at once; title carries it a bit longer.
        document.title = `[Handback — Muse शुरू करे] ${baseTitle}`;
        toast.textContent = "Handback — Muse शुरू करे";
        toast.classList.remove("hidden");
        if (toastTimer) clearTimeout(toastTimer);
        toastTimer = setTimeout(() => toast.classList.add("hidden"), 4000);
        titleTimer = setTimeout(() => {
          if (owner === "muse") document.title = baseTitle;
        }, 15000);
      } else {
        document.title = baseTitle;
      }
      renderOwner();
    }
    takeoverBtn.addEventListener("click", () => {
      if (!armed) {
        armed = true;
        takeoverBtn.classList.add("armed");
        takeoverBtn.textContent = "पक्का? फिर दबाओ / Sure? Tap again";
        armTimer = setTimeout(disarm, 3000);
        return;
      }
      const action = owner === "mala" ? "handback" : "takeover";
      disarm();
      sendCmd({ type: action });
    });

    function startPingAndWatchdog() {
      stopPingAndWatchdog();
      lastMsgAt = Date.now();
      pingTimer = setInterval(() => sendCmd({ type: "ping", t: Date.now() }), 2000);
      sendCmd({ type: "ping", t: Date.now() });
      watchdogTimer = setInterval(() => {
        if (ws && ws.readyState === WebSocket.OPEN
            && Date.now() - lastMsgAt > 7000) {
          try { ws.close(); } catch (_) {}
        }
      }, 1000);
    }
    function stopPingAndWatchdog() {
      if (pingTimer) { clearInterval(pingTimer); pingTimer = null; }
      if (watchdogTimer) { clearInterval(watchdogTimer); watchdogTimer = null; }
    }

    function scheduleReconnect() {
      // Exponential backoff 1s -> 15s cap, with jitter.
      const base = Math.min(15000, 1000 * Math.pow(2, reconnectAttempt));
      const delay = Math.round(base * (0.8 + Math.random() * 0.4));
      reconnectAttempt += 1;
      setState("Reconnecting", "Reconnecting...",
        `Relay se dobara jud rahe hain (${Math.max(1, Math.round(delay / 1000))}s)...`);
      reconnectTimer = setTimeout(connect, delay);
    }

    function connect() {
      if (reconnectTimer) { clearTimeout(reconnectTimer); reconnectTimer = null; }
      if (reconnectAttempt === 0) {
        setState("Connecting", "Connecting...",
          "Waiting for host phone to stream frames.");
      }
      ws = new WebSocket(wsUrl);
      ws.binaryType = "arraybuffer";
      ws.onopen = () => {
        reconnectAttempt = 0;
        startPingAndWatchdog();
        if (!hostOnline) {
          setState("Connecting", "Relay Connected",
            "Waiting for live screen frame from phone...");
        }
      };
      ws.onclose = () => {
        stopPingAndWatchdog();
        hostOnline = false;
        fpsBadge.textContent = "0 FPS";
        latencyBadge.textContent = "-- ms";
        scheduleReconnect();
      };
      ws.onerror = () => { try { ws.close(); } catch (_) {} };
      ws.onmessage = (ev) => {
        lastMsgAt = Date.now();
        if (typeof ev.data === "string") {
          try {
            const msg = JSON.parse(ev.data);
            if (msg.type === "pong" && typeof msg.t === "number") {
              const rtt = Math.max(0, Date.now() - msg.t);
              rttEma = rttEma === null ? rtt : Math.round(rttEma * 0.5 + rtt * 0.5);
              latencyBadge.textContent = `${rttEma} ms`;
            }
            if (msg.width && msg.height) {
              devW = msg.width; devH = msg.height;
              resBadge.textContent = `${devW} x ${devH}`;
            }
            if (msg.type === "host_online") {
              hostOnline = true;
              if (hasFrame) setState("Live");
              else setState("Connecting", "Host online",
                "Waiting for live screen frame from phone...");
            }
            if (msg.type === "host_offline") {
              hostOnline = false;
              fpsBadge.textContent = "0 FPS";
              frameTimestamps = [];
              setState("Host offline", "Host phone offline",
                "Waiting for the phone to start screen sharing...");
            }
            if (msg.type === "control_state") {
              applyControlState(msg.owner);
            }
            if (msg.type === "device_state") {
              applyDeviceState(msg);
            }
            if (msg.type === "cmd_ack") {
              if (msg.status !== "queued") pendingCmds.delete(msg.id);
              if (!silentCmds.has(msg.id)) showAck(msg.id, msg.status);
            }
            if (msg.type === "control_blocked") {
              controlBanner.classList.remove("hidden", "flash");
              void controlBanner.offsetWidth;
              controlBanner.classList.add("flash");
              setTimeout(() => controlBanner.classList.remove("flash"), 1000);
            }
          } catch (_) {}
          return;
        }
        const packet = ev.data instanceof ArrayBuffer ? ev.data : null;
        if (packet && packet.byteLength >= 4 &&
            new Uint8Array(packet, 0, 4).every((v, i) => v === [0x54, 0x43, 0x41, 0x55][i])) {
          playAudioPacket(packet);
          return;
        }
        if (packet && packet.byteLength >= 4 &&
            new Uint8Array(packet, 0, 4).every((v, i) => v === [0x54, 0x43, 0x48, 0x31][i])) {
          handleVideoPacket(packet);
          return;
        }
        if (Date.now() - lastVideoAt < 2000) return; // H.264 live, skip JPEG
        const blob = ev.data instanceof Blob ? ev.data : new Blob([ev.data], { type: "image/jpeg" });
        drawBlobFrame(blob);
      };
    }
    connect();
    (function connectControl(){
      try {
        cws = new WebSocket(`${proto}//${location.host}/ws/viewer-control/${encodeURIComponent(roomId)}`);
        cws.onmessage = (ev) => {
          lastMsgAt = Date.now();
          if (typeof ev.data !== "string") return;
          try {
            const msg = JSON.parse(ev.data);
            if (msg.type === "pong" && typeof msg.t === "number") {
              const rtt = Math.max(0, Date.now() - msg.t);
              rttEma = rttEma === null ? rtt : Math.round(rttEma * 0.5 + rtt * 0.5);
              latencyBadge.textContent = `${rttEma} ms`;
            }
            if (msg.type === "control_state") applyControlState(msg.owner);
            if (msg.type === "device_state") applyDeviceState(msg);
            if (msg.type === "cmd_ack") { if (msg.status !== "queued") pendingCmds.delete(msg.id); if (!silentCmds.has(msg.id)) showAck(msg.id, msg.status); }
          } catch (_) {}
        };
        cws.onclose = () => { cws = null; setTimeout(connectControl, 2000); };
        cws.onerror = () => { try { cws.close(); } catch (_) {} };
      } catch (_) { setTimeout(connectControl, 3000); }
    })();

    // ---- H.264 WebCodecs (JPEG remains fallback) ----
    function requestKeyframeThrottled() {
      const now = Date.now();
      if (now - lastKeyframeReqAt < 1000) return;
      lastKeyframeReqAt = now;
      sendCmd({ type: "request_keyframe" });
      sendCmd({ type: "request_frame" }); // JPEG fallback paints meanwhile
    }
    // Black/frozen auto-recover: no drawn frame for 3s -> fresh keyframe;
    // 8s -> reset decoder and reconnect (relay resends config+keyframe).
    // Skip churn while the host phone's display is intentionally off/asleep.
    setInterval(() => {
      if (!hostOnline || !hostScreenOn) return;
      const idle = Date.now() - lastDrawnAt;
      if (idle > 8000 && Date.now() - lastVideoRecoveryAt > 8000) {
        lastVideoRecoveryAt = Date.now();
        needKey = true; videoConfigured = false;
        if (videoDecoder) { try { videoDecoder.close(); } catch (_) {} videoDecoder = null; }
        requestKeyframeThrottled();
        try { if (ws) ws.close(); } catch (_) {}
      } else if (idle > 3000) {
        needKey = true;
        requestKeyframeThrottled();
      }
    }, 1000);
    function setupDecoder(w, h) {
      if (!window.VideoDecoder) return false;
      try {
        if (videoDecoder) { try { videoDecoder.close(); } catch(_){} }
        videoDecoder = new VideoDecoder({
          output: (frame) => {
            try {
              if (canvas.width !== frame.displayWidth || canvas.height !== frame.displayHeight) {
                canvas.width = frame.displayWidth; canvas.height = frame.displayHeight;
              }
              ctx.drawImage(frame, 0, 0);
              noteFrameDrawn();
            } finally { frame.close(); }
          },
          error: () => { videoConfigured = false; needKey = true; requestKeyframeThrottled(); }
        });
        // No description => Annex-B bitstream.
        videoDecoder.configure({ codec: "avc1.42E01E", codedWidth: w, codedHeight: h, optimizeForLatency: true });
        videoConfigured = true;
        return true;
      } catch (_) { videoConfigured = false; return false; }
    }
    function handleVideoPacket(buf) {
      if (buf.byteLength < 17) return;
      const v = new DataView(buf);
      const kind = v.getUint8(4);
      const pts = Number(v.getBigInt64(5, true));
      const w = v.getUint16(13, true), h = v.getUint16(15, true);
      const data = new Uint8Array(buf, 17);
      lastVideoAt = Date.now();
      if (kind === 2) { // config SPS/PPS: (re)configure, wait key
        setupDecoder(w, h); needKey = true; return;
      }
      if (!videoConfigured && !setupDecoder(w, h)) return;
      if (needKey && kind !== 1) { requestKeyframeThrottled(); return; }
      if (videoDecoder.decodeQueueSize > 4) {
        // Decoder is behind: flush stale frames instead of showing the
        // past, then resume from a fresh keyframe.
        try { videoDecoder.reset(); } catch (_) { videoConfigured = false; }
        needKey = true; requestKeyframeThrottled(); return;
      }
      try {
        videoDecoder.decode(new EncodedVideoChunk({
          type: kind === 1 ? "key" : "delta",
          timestamp: pts > 0 ? pts : performance.now() * 1000,
          data
        }));
        if (kind === 1) needKey = false;
      } catch (_) { needKey = true; videoConfigured = false; }
    }

    // Canvas CSS keeps the device aspect ratio (max-width/height, auto),
    // so its bounding rect is exactly the displayed screen at any size:
    // mapping through the rect is correct regardless of window size.
    function toDevice(cx, cy) {
      const r = canvas.getBoundingClientRect();
      return {
        x: Math.round(Math.max(0, Math.min(1, (cx - r.left) / Math.max(1, r.width))) * (devW - 1)),
        y: Math.round(Math.max(0, Math.min(1, (cy - r.top) / Math.max(1, r.height))) * (devH - 1)),
      };
    }
    function ripple(cx, cy) {
      const sr = stage.getBoundingClientRect();
      const el = document.createElement("div");
      el.className = "ripple";
      el.style.left = `${cx - sr.left}px`;
      el.style.top = `${cy - sr.top}px`;
      stage.appendChild(el);
      el.addEventListener("animationend", () => el.remove());
    }

    // ---- Pointer: tap / swipe / LIVE DRAG / pinch --------------------
    // Normal mode: pointerup sends exactly one tap or swipe (old,
    // proven behaviour for browsing). Blender Drag mode: the finger is
    // streamed live — touch down on press, touch move while moving,
    // touch up on release — so Blender sees one held finger that can
    // drag slowly, pause mid-drag (long press) and lift on release.
    // Two pointers at once = pinch/pan/rotate, sent as one two-finger
    // gesture on release with the real start/end geometry.
    let dragMode = false;
    let armLongPress = false;
    let armDoubleTap = false;
    const activePointers = new Map(); // pointerId -> {cx, cy, x, y}
    let pinchStart = null;
    let lastMoveSentAt = 0;
    let lastMovePt = null;
    let pendingMovePt = null;
    let moveTimer = null;
    function flushPendingMove() {
      moveTimer = null;
      if (!pendingMovePt || !dragMode || !startPt) { pendingMovePt = null; return; }
      const pt = pendingMovePt; pendingMovePt = null;
      lastMoveSentAt = performance.now(); lastMovePt = pt;
      sendCmd({ type: "touch", phase: "move", x: pt.x, y: pt.y });
    }

    function pinchGeometry() {
      const pts = [...activePointers.values()];
      if (pts.length < 2) return null;
      const [a, b] = pts;
      return {
        cx: Math.round((a.x + b.x) / 2), cy: Math.round((a.y + b.y) / 2),
        dist: Math.hypot(a.x - b.x, a.y - b.y),
        angle: Math.atan2(b.y - a.y, b.x - a.x) * 180 / Math.PI,
      };
    }

    canvas.addEventListener("pointerdown", (e) => {
      e.preventDefault();
      try { canvas.setPointerCapture(e.pointerId); } catch (_) {}
      const pt = toDevice(e.clientX, e.clientY);
      activePointers.set(e.pointerId,
        { cx: e.clientX, cy: e.clientY, x: pt.x, y: pt.y });
      ripple(e.clientX, e.clientY);
      if (activePointers.size === 2) {
        // Second finger: cancel any live single-finger drag cleanly,
        // then track pinch geometry from here.
        if (dragMode && startPt) {
          sendCmd({ type: "touch", phase: "up", x: startPt.x, y: startPt.y });
          startPt = null;
        }
        pinchStart = { ...pinchGeometry(), t: performance.now() };
        return;
      }
      startPt = { x: pt.x, y: pt.y, cx: e.clientX, cy: e.clientY, t: performance.now() };
      if (dragMode) {
        lastMovePt = pt; lastMoveSentAt = performance.now();
        sendCmd({ type: "touch", phase: "down", x: pt.x, y: pt.y });
      }
    });
    canvas.addEventListener("pointermove", (e) => {
      const rec = activePointers.get(e.pointerId);
      if (!rec) return;
      const pt = toDevice(e.clientX, e.clientY);
      rec.cx = e.clientX; rec.cy = e.clientY; rec.x = pt.x; rec.y = pt.y;
      if (activePointers.size >= 2 || !dragMode || !startPt) return;
      if (lastMovePt && Math.hypot(pt.x - lastMovePt.x, pt.y - lastMovePt.y) < 2
          && !pendingMovePt) return;
      // Coalesce to the LATEST point at most every 50 ms: stale moves
      // only delay the touch-up behind them in every queue.
      pendingMovePt = pt;
      const wait = 50 - (performance.now() - lastMoveSentAt);
      if (wait <= 0) flushPendingMove();
      else if (!moveTimer) moveTimer = setTimeout(flushPendingMove, wait);
    });
    function pointerEnd(e, cancelled) {
      const wasPinch = activePointers.size >= 2 && pinchStart;
      const pinchEnd = wasPinch ? pinchGeometry() : null;
      activePointers.delete(e.pointerId);
      if (wasPinch) {
        if (activePointers.size <= 1) {
          const end = pinchEnd || pinchStart;
          sendCmd({
            type: "pinch",
            cx: pinchStart.cx, cy: pinchStart.cy,
            start_dist: Math.round(pinchStart.dist),
            end_dist: Math.round(end.dist),
            pan_dx: end.cx - pinchStart.cx, pan_dy: end.cy - pinchStart.cy,
            rotate_deg: Math.round(end.angle - pinchStart.angle),
            duration: Math.max(200, Math.min(3000,
              Math.round(performance.now() - pinchStart.t))),
          });
          pinchStart = null;
          startPt = null;
        }
        return;
      }
      if (!startPt) return;
      const dist = Math.hypot(e.clientX - startPt.cx, e.clientY - startPt.cy);
      const end = toDevice(e.clientX, e.clientY);
      const heldMs = Math.round(performance.now() - startPt.t);
      if (dragMode) {
        if (moveTimer) { clearTimeout(moveTimer); moveTimer = null; }
        pendingMovePt = null;
        sendCmd({ type: "touch", phase: "up", x: end.x, y: end.y });
      } else if (cancelled) {
        // nothing
      } else if (armLongPress) {
        armLongPress = false; renderBlenderButtons();
        sendCmd({ type: "longpress", x: startPt.x, y: startPt.y, duration: 900 });
      } else if (armDoubleTap) {
        armDoubleTap = false; renderBlenderButtons();
        sendCmd({ type: "doubletap", x: startPt.x, y: startPt.y });
      } else if (dist > 8) {
        // A slow, long drag is a DRAG (Blender), not a fling: replay
        // the real path time. Fast short movement stays a swipe.
        if (heldMs > 550) {
          sendCmd({
            type: "drag",
            points: [[startPt.x, startPt.y], [end.x, end.y]],
            duration: Math.min(10000, heldMs),
            hold_start_ms: 250,
          });
        } else {
          sendCmd({
            type: "swipe",
            x1: startPt.x, y1: startPt.y, x2: end.x, y2: end.y,
            duration: Math.max(180, Math.min(450, heldMs)),
          });
        }
      } else if (heldMs > 550) {
        sendCmd({ type: "longpress", x: startPt.x, y: startPt.y,
          duration: Math.min(10000, heldMs) });
      } else {
        // Tap where the finger went DOWN (aim point), not where it
        // drifted on release — small Blender buttons need this.
        sendCmd({ type: "tap", x: startPt.x, y: startPt.y, instant: true });
      }
      ripple(e.clientX, e.clientY);
      startPt = null;
    }
    canvas.addEventListener("pointerup", (e) => pointerEnd(e, false));
    canvas.addEventListener("pointercancel", (e) => pointerEnd(e, true));
    canvas.addEventListener("contextmenu", (e) => e.preventDefault());

    // ---- Blender panel buttons ---------------------------------------
    const dragModeBtn = document.getElementById("dragModeBtn");
    const longPressBtn = document.getElementById("longPressBtn");
    const doubleTapBtn = document.getElementById("doubleTapBtn");
    const activeMods = new Set();
    function renderBlenderButtons() {
      dragModeBtn.textContent = dragMode ? "🖱 Drag: Chalu" : "🖱 Drag: Band";
      dragModeBtn.classList.toggle("on", dragMode);
      longPressBtn.classList.toggle("on", armLongPress);
      doubleTapBtn.classList.toggle("on", armDoubleTap);
      document.querySelectorAll("[data-mod]").forEach((b) =>
        b.classList.toggle("on", activeMods.has(b.dataset.mod)));
    }
    dragModeBtn.addEventListener("click", () => {
      dragMode = !dragMode; renderBlenderButtons();
    });
    longPressBtn.addEventListener("click", () => {
      armLongPress = !armLongPress; armDoubleTap = false; renderBlenderButtons();
    });
    doubleTapBtn.addEventListener("click", () => {
      armDoubleTap = !armDoubleTap; armLongPress = false; renderBlenderButtons();
    });
    document.getElementById("zoomInBtn").addEventListener("click", () =>
      sendCmd({ type: "pinch", cx: Math.round(devW / 2), cy: Math.round(devH / 2),
        start_dist: 220, end_dist: 440, duration: 650 }));
    document.getElementById("zoomOutBtn").addEventListener("click", () =>
      sendCmd({ type: "pinch", cx: Math.round(devW / 2), cy: Math.round(devH / 2),
        start_dist: 440, end_dist: 220, duration: 650 }));
    document.querySelectorAll("[data-mod]").forEach((btn) => {
      btn.addEventListener("click", () => {
        const m = btn.dataset.mod;
        if (activeMods.has(m)) activeMods.delete(m); else activeMods.add(m);
        renderBlenderButtons();
      });
    });
    document.querySelectorAll("[data-bkey]").forEach((btn) => {
      btn.addEventListener("pointerdown", (e) => {
        e.preventDefault();
        sendCmd({ type: "ime_key", key: btn.dataset.bkey,
          mods: [...activeMods].join(",") });
      });
    });
    renderBlenderButtons();

    // Nav keys fire on pointerdown too, not on click release.
    document.querySelectorAll("[data-key]").forEach((btn) => {
      btn.addEventListener("pointerdown", (e) => {
        e.preventDefault();
        sendCmd({ type: "key", action: btn.dataset.key });
      });
    });
    if (powerBtn) {
      powerBtn.addEventListener("pointerdown", (e) => {
        e.preventDefault();
        sendCmd({ type: "key", action: hostScreenOn ? "power" : "wake" });
      });
    }

    // Command-based typing: send the WHOLE string in one message; the
    // phone inserts it via Accessibility setText/paste — no per-key taps.
    const textInput = document.getElementById("textInput");
    function sendText(mode) {
      const val = textInput.value;
      if (!val) return;
      sendCmd({ type: "text", text: val, mode, delay_ms: 0 });
      textInput.value = "";
    }
    document.getElementById("textForm").addEventListener("submit", (e) => {
      e.preventDefault();
      sendText("insert");
    });
    document.getElementById("textReplaceBtn").addEventListener("click", () => sendText("replace"));

    // Command API for Muse: exact-coordinate instant tap / swipe / text /
    // key, sent as ONE websocket command each — no slow visual clicking
    // on the cast image, no per-key typing. Coordinates are DEVICE pixels
    // (same space as the meta width/height), not canvas CSS pixels.
    window.tcTap = (x, y) => sendCmd({ type: "tap", x: Math.round(x), y: Math.round(y), instant: true });
    window.tcSwipe = (x1, y1, x2, y2, duration = 300) =>
      sendCmd({ type: "swipe", x1: Math.round(x1), y1: Math.round(y1), x2: Math.round(x2), y2: Math.round(y2), duration: Math.max(180, Math.min(600, duration)) });
    window.tcText = (text, mode = "insert") => sendCmd({ type: "text", text: String(text), mode, delay_ms: 0 });
    window.tcKey = (action) => sendCmd({ type: "key", action });
    window.tcWake = () => sendCmd({ type: "key", action: "wake" });
    // Blender API: recorded drag (real duration + holds), live touch,
    // long press, double tap, pinch, IME keys.
    // tcDrag([[x,y],...], durationMs, holdStartMs, holdEndMs)
    window.tcDrag = (points, duration = 1000, holdStart = 0, holdEnd = 0) =>
      sendCmd({ type: "drag",
        points: points.map((p) => [Math.round(p[0]), Math.round(p[1])]),
        duration: Math.max(80, Math.min(10000, duration)),
        hold_start_ms: holdStart, hold_end_ms: holdEnd });
    window.tcTouch = (phase, x, y) =>
      sendCmd({ type: "touch", phase, x: Math.round(x), y: Math.round(y) });
    window.tcLongPress = (x, y, duration = 900) =>
      sendCmd({ type: "longpress", x: Math.round(x), y: Math.round(y), duration });
    window.tcDoubleTap = (x, y) =>
      sendCmd({ type: "doubletap", x: Math.round(x), y: Math.round(y) });
    window.tcPinch = (cx, cy, startDist, endDist, duration = 650) =>
      sendCmd({ type: "pinch", cx: Math.round(cx), cy: Math.round(cy),
        start_dist: startDist, end_dist: endDist, duration });
    window.tcBlenderKey = (key, mods = "") =>
      sendCmd({ type: "ime_key", key: String(key), mods });
    window.tcImeText = (text) => sendCmd({ type: "ime_text", text: String(text) });
    // Batch: whole sequence in ONE command, phone executes back-to-back.
    // tcBatch([{type:"tap",x,y},{type:"text",text,mode:"replace"},{type:"wait",ms:300}])
    window.tcBatch = (actions) => sendCmd({ type: "batch", actions });
    // Fastest common flow: tap field + type whole text, one command.
    window.tcTapText = (x, y, text, mode = "replace") =>
      window.tcBatch([{ type: "tap", x: Math.round(x), y: Math.round(y) },
                      { type: "text", text: String(text), mode }]);
    document.getElementById("tapForm").addEventListener("submit", (e) => {
      e.preventDefault();
      const x = parseFloat(document.getElementById("tapX").value);
      const y = parseFloat(document.getElementById("tapY").value);
      if (Number.isFinite(x) && Number.isFinite(y)) window.tcTap(x, y);
    });
  </script>
</body>
</html>"""


@app.route("/")
def home():
    return (
        "<h2>TermuxCast Internet Relay Active</h2>"
        "<p>Enter this server URL inside the TermuxCast Android app to get your live <code>/view/&lt;room_id&gt;</code> browser link.</p>"
    )


@app.route("/health")
def health():
    with rooms_lock:
        active_hosts = len(host_conns)
        active_viewers = sum(len(v) for v in viewer_conns.values())
    return jsonify({"ok": True, "active_hosts": active_hosts,
                    "active_viewers": active_viewers})


@app.route("/control/<room_id>")
def control(room_id):
    """Current takeover/handback state for a room, so Muse can poll for
    handback instead of needing a chat message. The room id in the URL is
    the shared secret, same as the viewer/host URLs."""
    with rooms_lock:
        state = _control_state_locked(room_id)
        return jsonify({
            "room_id": room_id,
            "owner": state["owner"],
            "since": state["since"],
            "log": list(state["log"]),
        })


@app.route("/view/<room_id>")
def view_room(room_id):
    return render_template_string(VIEWER_HTML, room_id=room_id)


def _handle_ws_host(ws, room_id):
    conn = _HostConn(ws, room_id)
    conn.start()
    with rooms_lock:
        old = host_conns.get(room_id)
        host_conns[room_id] = conn
        viewers = list(viewer_conns[room_id])
        viewer_count = len(viewers)
        control_msg = json.dumps(_control_msg_locked(room_id))
    if old is not None and old is not conn:
        # Replaced: close the old host. Its cleanup sees it is no longer
        # the current host and does not send host_offline (no flicker).
        old.stop()
        old.close_socket()
    for v in viewers:
        v.enqueue_control(json.dumps({"type": "host_online"}))
    conn.enqueue_control(control_msg)
    if viewer_count > 0:
        conn.enqueue_control(
            json.dumps({"type": "viewer_count", "count": viewer_count}))
        conn.enqueue_control(json.dumps({"type": "request_frame"}))

    try:
        while True:
            try:
                msg = ws.receive()
            except Exception:
                break
            if msg is None:
                break
            conn.last_activity = time.monotonic()
            with rooms_lock:
                if host_conns.get(room_id) is not conn:
                    break  # replaced mid-stream: drop anything further
                viewers = list(viewer_conns[room_id])
            if isinstance(msg, str):
                try:
                    parsed = json.loads(msg)
                except Exception:
                    parsed = None
                if isinstance(parsed, dict) and parsed.get("type") == "ping":
                    conn.enqueue_control(json.dumps(
                        {"type": "pong", "t": parsed.get("t")}))
                    continue  # never forwarded to viewers
                if isinstance(parsed, dict) and "width" in parsed \
                        and "height" in parsed:
                    with rooms_lock:
                        latest_meta[room_id] = {
                            "width": parsed["width"],
                            "height": parsed["height"]}
                if isinstance(parsed, dict) and parsed.get("type") == "device_state":
                    with rooms_lock:
                        latest_device_state[room_id] = {
                            "screen_on": bool(parsed.get("screen_on", True)),
                            "locked": bool(parsed.get("locked", False)),
                        }
                if isinstance(parsed, dict) and parsed.get("type") in ("cmd_ack", "pong"):
                    _notify_viewers(room_id, msg)
                else:
                    for v in viewers:
                        v.enqueue_control(msg)
            elif isinstance(msg, (bytes, bytearray)):
                data = bytes(msg)
                if data[:4] == AUDIO_PREFIX:
                    for v in viewers:
                        v.enqueue_audio(data)
                elif data[:4] == VIDEO_PREFIX:
                    kind = data[4] if len(data) > 4 else 0
                    with rooms_lock:
                        if kind == 2:
                            latest_video_config[room_id] = data
                        elif kind == 1:
                            latest_video_key[room_id] = data
                    for v in viewers:
                        v.enqueue_video(data)
                else:
                    # Cache only JPEG screen frames, never audio packets.
                    with rooms_lock:
                        latest_frame[room_id] = data
                    for v in viewers:
                        v.enqueue_frame(data)  # deposit only, never blocks
    finally:
        with rooms_lock:
            is_current = host_conns.get(room_id) is conn
            if is_current:
                host_conns.pop(room_id, None)
                latest_device_state.pop(room_id, None)
            viewers = list(viewer_conns[room_id])
        conn.stop()
        if is_current:
            for v in viewers:
                v.enqueue_control(json.dumps({"type": "host_offline"}))


# Register each Flask-Sock route separately. Sock.route registers the endpoint
# and returns None, so stacking these decorators breaks the WebSocket handler.
@sock.route("/ws/host/<room_id>")
def ws_host(ws, room_id):
    return _handle_ws_host(ws, room_id)


# Backward-compatible alias for older app settings that saved the public
# viewer URL as the relay base URL.
@sock.route("/view/<viewer_room_id>/ws/host/<room_id>")
def ws_host_legacy(ws, viewer_room_id, room_id):
    return _handle_ws_host(ws, room_id)


@sock.route("/ws/viewer/<room_id>")
def ws_viewer(ws, room_id):
    conn = _ViewerConn(ws, room_id)
    conn.start()
    with rooms_lock:
        viewer_conns[room_id].add(conn)
        meta = latest_meta.get(room_id)
        cached_frame = latest_frame.get(room_id)
        cached_device_state = latest_device_state.get(room_id)
        host = host_conns.get(room_id)
        count = len(viewer_conns[room_id])
        control_msg = json.dumps(_control_msg_locked(room_id))

    if meta:
        conn.enqueue_control(json.dumps({"type": "meta", **meta}))
    conn.enqueue_control(control_msg)
    conn.enqueue_control(json.dumps(
        {"type": "host_online" if host is not None else "host_offline"}))
    if cached_device_state and host is not None:
        conn.enqueue_control(json.dumps(
            {"type": "device_state", **cached_device_state}))
    if cached_frame:
        conn.enqueue_frame(cached_frame)
    with rooms_lock:
        _cfg = latest_video_config.get(room_id)
        _key = latest_video_key.get(room_id)
    if _cfg:
        conn.enqueue_video(_cfg)
    if _key:
        conn.enqueue_video(_key)
    if host is not None:
        host.enqueue_control(
            json.dumps({"type": "viewer_count", "count": count}))
        host.enqueue_control(json.dumps({"type": "request_frame"}))
        host.enqueue_control(json.dumps({"type": "request_keyframe"}))

    try:
        while True:
            try:
                cmd = ws.receive()
            except Exception:
                break
            if cmd is None:
                break
            conn.last_activity = time.monotonic()
            if isinstance(cmd, str):
                try:
                    parsed = json.loads(cmd)
                except Exception:
                    parsed = None
                if isinstance(parsed, dict):
                    mtype = parsed.get("type")
                    if mtype == "ping":
                        conn.enqueue_control(json.dumps(
                            {"type": "pong", "t": parsed.get("t")}))
                        continue  # never forwarded to host
                    if mtype == "takeover":
                        _set_owner(room_id, "mala")
                        continue
                    if mtype == "handback":
                        _set_owner(room_id, "muse")
                        continue
                    if mtype == "frame_quality":
                        pass  # forwarded to host below; not an input command
                    elif mtype in COMMAND_TYPES:
                        # Immediate ack so the viewer never re-taps while
                        # waiting; stale commands expire here, not on phone.
                        _ttl = parsed.get("ttl_ms")
                        _ttl = int(_ttl) if isinstance(_ttl, (int, float)) else COMMAND_TTL_MS
                        parsed["_relay_deadline_ms"] = _now_ms() + max(200, min(_ttl, 15000))
                        cmd = json.dumps(parsed)
                        with rooms_lock:
                            owner = _control_state_locked(room_id)["owner"]
                            _has_host = room_id in host_conns
                        conn.enqueue_control(json.dumps({
                            "type": "cmd_ack", "id": parsed.get("id"),
                            "cmd": mtype,
                            "status": "blocked" if owner == "mala"
                            else "queued" if _has_host else "failed"}))
                        if owner == "mala":
                            # Mala is driving: drop viewer input, frames
                            # and ping keep flowing. Throttled notice so
                            # the UI can flash the banner.
                            now = time.monotonic()
                            if now - conn.last_blocked_notice \
                                    >= BLOCKED_NOTICE_INTERVAL:
                                conn.last_blocked_notice = now
                                conn.enqueue_control(json.dumps(
                                    {"type": "control_blocked"}))
                            continue
            with rooms_lock:
                host = host_control_conns.get(room_id) or host_conns.get(room_id)
            if host is not None:
                host.enqueue_control(cmd)  # never blocks this viewer
    finally:
        _cleanup_viewer(conn)
        conn.close_socket()


@sock.route("/ws/host-control/<room_id>")
def ws_host_control(ws, room_id):
    conn = _HostConn(ws, room_id)
    conn.start()
    with rooms_lock:
        old = host_control_conns.get(room_id)
        host_control_conns[room_id] = conn
        control_msg = json.dumps(_control_msg_locked(room_id))
    if old is not None and old is not conn:
        old.stop(); old.close_socket()
    conn.enqueue_control(control_msg)
    try:
        while True:
            try:
                msg = ws.receive()
            except Exception:
                break
            if msg is None:
                break
            conn.last_activity = time.monotonic()
            if isinstance(msg, str):
                try:
                    parsed = json.loads(msg)
                except Exception:
                    parsed = None
                if isinstance(parsed, dict) and parsed.get("type") == "ping":
                    conn.enqueue_control(json.dumps({"type": "pong", "t": parsed.get("t")}))
                    continue
                if isinstance(parsed, dict) and parsed.get("type") == "control_hello":
                    continue
                _notify_viewers(room_id, msg)
    finally:
        with rooms_lock:
            if host_control_conns.get(room_id) is conn:
                host_control_conns.pop(room_id, None)
        conn.stop()


@sock.route("/ws/viewer-control/<room_id>")
def ws_viewer_control(ws, room_id):
    conn = _ViewerConn(ws, room_id)
    conn.start()
    with rooms_lock:
        viewer_control_conns[room_id].add(conn)
        control_msg = json.dumps(_control_msg_locked(room_id))
    conn.enqueue_control(control_msg)
    try:
        while True:
            try:
                cmd = ws.receive()
            except Exception:
                break
            if cmd is None:
                break
            conn.last_activity = time.monotonic()
            if isinstance(cmd, str):
                try:
                    parsed = json.loads(cmd)
                except Exception:
                    parsed = None
                if isinstance(parsed, dict):
                    mtype = parsed.get("type")
                    if mtype == "ping":
                        conn.enqueue_control(json.dumps({"type": "pong", "t": parsed.get("t")}))
                        continue
                    if mtype == "takeover":
                        _set_owner(room_id, "mala"); continue
                    if mtype == "handback":
                        _set_owner(room_id, "muse"); continue
                    if mtype in COMMAND_TYPES:
                        _ttl = parsed.get("ttl_ms")
                        _ttl = int(_ttl) if isinstance(_ttl, (int, float)) else COMMAND_TTL_MS
                        parsed["_relay_deadline_ms"] = _now_ms() + max(200, min(_ttl, 15000))
                        cmd = json.dumps(parsed)
                        with rooms_lock:
                            owner = _control_state_locked(room_id)["owner"]
                            _has_host = room_id in host_conns or room_id in host_control_conns
                        conn.enqueue_control(json.dumps({"type": "cmd_ack", "id": parsed.get("id"), "cmd": mtype, "status": "blocked" if owner == "mala" else "queued" if _has_host else "failed"}))
                        if owner == "mala":
                            continue
            with rooms_lock:
                host = host_control_conns.get(room_id) or host_conns.get(room_id)
            if host is not None:
                host.enqueue_control(cmd)
    finally:
        with rooms_lock:
            viewer_control_conns[room_id].discard(conn)
        conn.stop(); conn.close_socket()


if __name__ == "__main__":
    port = int(os.environ.get("PORT", "10000"))
    app.run(host="0.0.0.0", port=port)
