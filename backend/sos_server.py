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

Run:
    pip install -r requirements.txt
    python sos_server.py
"""

from flask import Flask, request, jsonify, send_from_directory
from datetime import datetime, timezone
import json
import math
import os
import threading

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


_load()


@app.after_request
def add_cors(response):
    response.headers["Access-Control-Allow-Origin"] = "*"
    response.headers["Access-Control-Allow-Headers"] = "Content-Type"
    response.headers["Access-Control-Allow-Methods"] = "GET, POST, OPTIONS"
    return response


@app.route("/", methods=["GET"])
def index():
    index_path = os.path.join(ROOT, "index.html")
    if os.path.exists(index_path):
        return send_from_directory(ROOT, "index.html")
    return jsonify({"ok": True, "service": "rescue-sos"}), 200


@app.route("/health", methods=["GET"])
def health():
    return jsonify({"ok": True, "service": "rescue-sos", "time": _now()})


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
            active_missions_with_location.append({
                "user_id": user_id,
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


if __name__ == "__main__":
    print(f"Rescue SOS backend on http://0.0.0.0:5000  (state: {STATE_PATH})")
    app.run(host="0.0.0.0", port=int(os.environ.get("PORT", "5000")), debug=False)
