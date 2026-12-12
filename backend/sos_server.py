"""
sos_server.py

Small always-on SOS hub:

1. POST /sos        — phone raises an emergency
2. POST /location   — live GPS while protection / SOS is active
3. GET  /status     — dashboards poll this
4. POST /sos/resolve
5. POST /reset
6. GET  /health
7. GET  /           — small operator page (index.html)
8. POST /chat       — Groq listener (GROQ_API_KEY on the server, never in the APK)
9. GET  /chat/<id>/export
10. DELETE /chat/<id>
11. POST /chat/<id>/clear

Run:
    pip install -r requirements.txt
    python sos_server.py
"""

from flask import Flask, request, jsonify, send_from_directory
from datetime import datetime, timezone
import json
import math
import os
import re
import threading
import urllib.error
import urllib.request
import uuid

ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
STATE_PATH = os.environ.get(
    "SOS_STATE_PATH",
    os.path.join("/tmp" if os.name != "nt" else ROOT, "sos_state.json"),
)

app = Flask(__name__)

_lock = threading.Lock()

DEFAULT_DRONES = [
    {"id": "DRONE-1", "lat": 12.9084, "lon": 74.8958, "status": "available"},
    {"id": "DRONE-2", "lat": 12.8894, "lon": 74.8568, "status": "available"},
    {"id": "DRONE-3", "lat": 12.8706, "lon": 74.8426, "status": "available"},
]

DRONES = [dict(d) for d in DEFAULT_DRONES]
SOS_EVENTS = []
LIVE_LOCATIONS = {}
ACTIVE_MISSIONS = {}


def _now():
    return datetime.now(timezone.utc).isoformat()


def _persist():
    try:
        payload = {
            "drones": DRONES,
            "sos_events": SOS_EVENTS[:50],
            "live_locations": LIVE_LOCATIONS,
            "active_missions": ACTIVE_MISSIONS,
        }
        tmp = STATE_PATH + ".tmp"
        with open(tmp, "w", encoding="utf-8") as handle:
            json.dump(payload, handle)
        os.replace(tmp, STATE_PATH)
    except OSError as exc:
        print(f"[sos] persist failed: {exc}")


def _load():
    if not os.path.exists(STATE_PATH):
        return
    try:
        with open(STATE_PATH, encoding="utf-8") as handle:
            payload = json.load(handle)
        drones = payload.get("drones")
        if isinstance(drones, list) and drones:
            DRONES.clear()
            DRONES.extend(drones)
        SOS_EVENTS.clear()
        SOS_EVENTS.extend(payload.get("sos_events") or [])
        LIVE_LOCATIONS.clear()
        LIVE_LOCATIONS.update(payload.get("live_locations") or {})
        ACTIVE_MISSIONS.clear()
        ACTIVE_MISSIONS.update(payload.get("active_missions") or {})
        print(f"[sos] restored state from {STATE_PATH}")
    except (OSError, ValueError) as exc:
        print(f"[sos] could not restore state: {exc}")


def _load_dotenv():
    env_path = os.path.join(os.path.dirname(os.path.abspath(__file__)), ".env")
    if not os.path.isfile(env_path):
        return
    try:
        with open(env_path, encoding="utf-8") as handle:
            for raw in handle:
                line = raw.strip()
                if not line or line.startswith("#") or "=" not in line:
                    continue
                key, _, value = line.partition("=")
                os.environ.setdefault(key.strip(), value.strip().strip('"').strip("'"))
    except OSError as exc:
        print(f"[sos] could not read .env: {exc}")


_load()
_load_dotenv()

CHAT_SESSIONS = {}
GROQ_SYSTEM = (
    "You are a warm, careful listener for Safe Skies, a private safety support chat "
    "for people in India dealing with harassment, abuse, intimidation, or feeling unsafe. "
    "Acknowledge what they actually said. Do not use rigid headers. "
    "Never claim to be a counsellor, lawyer, police officer, or emergency service. "
    "If they may be in immediate danger, calmly mention India emergency 112, women helpline 1091, "
    "and the in-app SOS button. General POSH Act information is okay; do not invent statutes or case outcomes. "
    "This is not legal advice. Keep replies concise."
)
URGENT_KEYS = (
    "help me", "i'm scared", "im scared", "in danger", "following me",
    "he's here", "hes here", "attack", "hurt me",
)


def _groq_configured():
    key = (os.environ.get("GROQ_API_KEY") or "").strip()
    return bool(key) and "your_groq" not in key.lower() and "xxxx" not in key


_GROQ_MODEL_CACHED = None
_GROQ_SKIP = ("whisper", "tts", "guard", "embed", "moderation", "prompt-guard")


def _groq_chat_rank(model_id):
    name = (model_id or "").lower()
    if "llama" in name and "instant" in name:
        return 0
    if "llama-3.3" in name or "llama3.3" in name:
        return 1
    if "llama" in name:
        return 2
    if "gpt-oss" in name or "reasoning" in name:
        return 8
    return 5


def _list_groq_chat_models(key):
    request_obj = urllib.request.Request(
        "https://api.groq.com/openai/v1/models",
        headers={"Authorization": "Bearer " + key},
        method="GET",
    )
    with urllib.request.urlopen(request_obj, timeout=10) as response:
        data = json.loads(response.read().decode("utf-8"))
    ids = [item.get("id") for item in (data.get("data") or []) if item.get("id")]
    chat = [item for item in ids if not any(skip in item.lower() for skip in _GROQ_SKIP)]
    chat.sort(key=_groq_chat_rank)
    return chat[:8]


def _request_groq(key, model, messages):
    payload = json.dumps({
        "model": model,
        "messages": messages,
        "temperature": 0.6,
        "max_tokens": 900,
    }).encode("utf-8")
    request_obj = urllib.request.Request(
        "https://api.groq.com/openai/v1/chat/completions",
        data=payload,
        headers={
            "Authorization": "Bearer " + key,
            "Content-Type": "application/json",
        },
        method="POST",
    )
    with urllib.request.urlopen(request_obj, timeout=25) as response:
        data = json.loads(response.read().decode("utf-8"))
    message = ((data.get("choices") or [{}])[0].get("message") or {})
    text = message.get("content") or ""
    if not isinstance(text, str):
        text = ""
    return re.sub(r"<think>[\s\S]*?</think>", "", text, flags=re.I).strip() or None


def _call_groq(messages):
    global _GROQ_MODEL_CACHED
    key = (os.environ.get("GROQ_API_KEY") or "").strip()
    if not _groq_configured():
        return None
    candidates = []
    for item in (_GROQ_MODEL_CACHED, os.environ.get("GROQ_MODEL"), "llama-3.3-70b-versatile", "openai/gpt-oss-20b"):
        name = (item or "").strip()
        if name and name not in candidates:
            candidates.append(name)
    fetched = False
    index = 0
    while index < len(candidates):
        model = candidates[index]
        index += 1
        try:
            text = _request_groq(key, model, messages)
            if text:
                _GROQ_MODEL_CACHED = model
                return text
            if not fetched:
                fetched = True
                try:
                    for live in _list_groq_chat_models(key):
                        if live not in candidates:
                            candidates.append(live)
                except Exception as list_exc:
                    print(f"[sos] groq model list failed: {list_exc}")
        except urllib.error.HTTPError as exc:
            print(f"[sos] groq {model} HTTP {exc.code}")
            if exc.code == 429:
                raise
            if exc.code in (401, 403):
                return None
            if exc.code == 404 and not fetched:
                fetched = True
                try:
                    for live in _list_groq_chat_models(key):
                        if live not in candidates:
                            candidates.append(live)
                except Exception as list_exc:
                    print(f"[sos] groq model list failed: {list_exc}")
        except Exception as exc:
            print(f"[sos] groq {model} failed: {exc}")
    return None


def _is_urgent(text):
    lowered = (text or "").lower()
    return any(key in lowered for key in URGENT_KEYS)


@app.after_request
def add_cors(response):
    response.headers["Access-Control-Allow-Origin"] = "*"
    response.headers["Access-Control-Allow-Headers"] = "Content-Type"
    response.headers["Access-Control-Allow-Methods"] = "GET, POST, DELETE, OPTIONS"
    return response


@app.route("/", methods=["GET"])
def index():
    index_path = os.path.join(ROOT, "index.html")
    if os.path.exists(index_path):
        return send_from_directory(ROOT, "index.html")
    return jsonify({"ok": True, "service": "rescue-sos"}), 200


@app.route("/health", methods=["GET"])
def health():
    return jsonify({
        "ok": True,
        "service": "rescue-sos",
        "time": _now(),
        "groq": _groq_configured(),
    })


def distance_km(lat1, lon1, lat2, lon2):
    radius = 6371
    dlat = math.radians(lat2 - lat1)
    dlon = math.radians(lon2 - lon1)
    a = (
        math.sin(dlat / 2) ** 2
        + math.cos(math.radians(lat1)) * math.cos(math.radians(lat2)) * math.sin(dlon / 2) ** 2
    )
    return radius * 2 * math.atan2(math.sqrt(a), math.sqrt(1 - a))


def find_nearest_available_drone(lat, lon):
    available = [d for d in DRONES if d.get("status") == "available"]
    if not available:
        return None
    return min(available, key=lambda d: distance_km(lat, lon, d["lat"], d["lon"]))


def _parse_body():
    return request.get_json(force=True, silent=True) or {}


@app.route("/sos", methods=["POST", "OPTIONS"])
def receive_sos():
    if request.method == "OPTIONS":
        return ("", 204)

    data = _parse_body()
    lat = data.get("latitude")
    lon = data.get("longitude")
    user_id = str(data.get("user_id") or "unknown")
    display_name = str(data.get("display_name") or user_id)
    trigger = str(data.get("trigger") or "unknown")

    if lat is None or lon is None:
        return jsonify({"error": "latitude and longitude are required"}), 400

    try:
        lat = float(lat)
        lon = float(lon)
    except (TypeError, ValueError):
        return jsonify({"error": "latitude and longitude must be numbers"}), 400

    with _lock:
        nearest = find_nearest_available_drone(lat, lon)
        if nearest is None:
            return jsonify({"error": "no drones available"}), 503

        nearest["status"] = "dispatched"
        # Keep the pretend fleet near the caller so the small dashboard
        # matches the phone GPS rather than a leftover Mysore pin.
        nearest["lat"] = lat
        nearest["lon"] = lon

        stamp = _now()
        event_id = f"phone-{user_id}-{stamp}"

        LIVE_LOCATIONS[user_id] = {
            "latitude": lat,
            "longitude": lon,
            "updated_at": stamp,
        }
        ACTIVE_MISSIONS[user_id] = {
            "drone_id": nearest["id"],
            "status": "en_route",
            "event_id": event_id,
            "display_name": display_name,
        }
        event = {
            "id": event_id,
            "user_id": user_id,
            "display_name": display_name,
            "trigger": trigger,
            "latitude": lat,
            "longitude": lon,
            "dispatched_drone": nearest["id"],
            "notify_contacts": bool(data.get("notify_contacts")),
            "notify_police": bool(data.get("notify_police")),
            "timestamp": stamp,
        }
        SOS_EVENTS.insert(0, event)
        _persist()

    print(f"[SOS] {display_name} ({user_id}) via {trigger} at ({lat},{lon}) -> {nearest['id']}")

    return jsonify({
        "status": "dispatched",
        "id": event_id,
        "drone_id": nearest["id"],
        "message": f"{nearest['id']} is on the way",
    }), 200


@app.route("/location", methods=["POST", "OPTIONS"])
def receive_location():
    if request.method == "OPTIONS":
        return ("", 204)

    data = _parse_body()
    lat = data.get("latitude")
    lon = data.get("longitude")
    user_id = str(data.get("user_id") or "unknown")

    if lat is None or lon is None:
        return jsonify({"error": "latitude and longitude are required"}), 400

    try:
        lat = float(lat)
        lon = float(lon)
    except (TypeError, ValueError):
        return jsonify({"error": "latitude and longitude must be numbers"}), 400

    with _lock:
        LIVE_LOCATIONS[user_id] = {
            "latitude": lat,
            "longitude": lon,
            "updated_at": _now(),
        }
        _persist()

    return jsonify({"status": "location_updated"}), 200


@app.route("/sos/resolve", methods=["POST", "OPTIONS"])
def resolve_mission():
    if request.method == "OPTIONS":
        return ("", 204)

    data = _parse_body()
    user_id = str(data.get("user_id") or "unknown")

    with _lock:
        mission = ACTIVE_MISSIONS.pop(user_id, None)
        if mission:
            for drone in DRONES:
                if drone["id"] == mission.get("drone_id"):
                    drone["status"] = "available"
        _persist()

    return jsonify({"status": "resolved"}), 200


@app.route("/status", methods=["GET", "OPTIONS"])
def get_status():
    if request.method == "OPTIONS":
        return ("", 204)

    with _lock:
        active_missions_with_location = []
        for user_id, mission in ACTIVE_MISSIONS.items():
            event_name = next(
                (event.get("display_name") for event in SOS_EVENTS if event.get("user_id") == user_id),
                None,
            )
            active_missions_with_location.append({
                "user_id": user_id,
                "display_name": mission.get("display_name") or event_name or user_id,
                "drone_id": mission.get("drone_id"),
                "status": mission.get("status"),
                "event_id": mission.get("event_id"),
                "current_location": LIVE_LOCATIONS.get(user_id),
            })
        body = {
            "drones": list(DRONES),
            "recent_sos_events": list(SOS_EVENTS[:10]),
            "active_missions": active_missions_with_location,
        }

    return jsonify(body)


@app.route("/reset", methods=["POST", "OPTIONS"])
def reset_demo():
    if request.method == "OPTIONS":
        return ("", 204)

    with _lock:
        DRONES.clear()
        DRONES.extend(dict(d) for d in DEFAULT_DRONES)
        SOS_EVENTS.clear()
        LIVE_LOCATIONS.clear()
        ACTIVE_MISSIONS.clear()
        _persist()
    return jsonify({"status": "reset"})


@app.route("/chat", methods=["POST", "OPTIONS"])
def chat():
    if request.method == "OPTIONS":
        return ("", 204)
    data = _parse_body()
    message = str(data.get("message") or "").strip()
    if not message:
        return jsonify({"error": "message is required"}), 400
    session_id = str(data.get("session_id") or uuid.uuid4())
    with _lock:
        history = CHAT_SESSIONS.setdefault(session_id, [])
        history.append({"role": "user", "content": message})
        turns = list(history[-12:])
    groq_messages = [{"role": "system", "content": GROQ_SYSTEM}]
    groq_messages.extend({"role": item["role"], "content": item["content"]} for item in turns)
    reply = None
    source = "local"
    error = None
    try:
        reply = _call_groq(groq_messages)
        if reply:
            source = "groq"
    except urllib.error.HTTPError as exc:
        error = f"groq_http_{exc.code}"
        print(f"[sos] groq HTTP {exc.code}")
    except Exception as exc:
        error = "groq_failed"
        print(f"[sos] groq failed: {exc}")
    if reply:
        with _lock:
            CHAT_SESSIONS.setdefault(session_id, []).append({"role": "assistant", "content": reply})
    return jsonify({
        "session_id": session_id,
        "reply": reply,
        "source": source,
        "urgent": _is_urgent(message),
        "error": error,
    })


@app.route("/chat/<session_id>/export", methods=["GET", "OPTIONS"])
def export_chat(session_id):
    if request.method == "OPTIONS":
        return ("", 204)
    with _lock:
        messages = list(CHAT_SESSIONS.get(session_id) or [])
    return jsonify({"session_id": session_id, "messages": messages})


@app.route("/chat/<session_id>/clear", methods=["POST", "OPTIONS"])
def clear_chat(session_id):
    if request.method == "OPTIONS":
        return ("", 204)
    with _lock:
        CHAT_SESSIONS[session_id] = []
    return jsonify({"cleared": True, "session_id": session_id})


@app.route("/chat/<session_id>", methods=["DELETE", "OPTIONS"])
def delete_chat(session_id):
    if request.method == "OPTIONS":
        return ("", 204)
    with _lock:
        existed = session_id in CHAT_SESSIONS
        CHAT_SESSIONS.pop(session_id, None)
    return jsonify({"deleted": existed, "session_id": session_id})


if __name__ == "__main__":
    print(f"Rescue SOS backend on http://0.0.0.0:5000  (state: {STATE_PATH})")
    app.run(host="0.0.0.0", port=int(os.environ.get("PORT", "5000")), debug=False)
