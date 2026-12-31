"""
Kairos Cloud TTS Call Relay (Reference Flask Backend)
=====================================================
Minimal server-side relay so provider credentials never live inside the Android APK.

Required environment variables:
  PROVIDER          = twilio | vobiz | custom   (default: twilio)
  FROM_NUMBER       = E.164 caller ID number (e.g., +14155550100)
  RELAY_AUTH_TOKEN  = Optional Bearer token required on POST /calls/speak

Twilio adapter env vars:
  ACCOUNT_SID       = Twilio Account SID
  AUTH_TOKEN        = Twilio Auth Token

Vobiz / custom webhook adapter env vars:
  VOBIZ_BASE_URL    = Base URL of the Vobiz/custom voice API
  API_KEY           = API key sent as Bearer token

Run locally (put behind HTTPS reverse proxy in production):
  pip install flask requests
  PROVIDER=twilio ACCOUNT_SID=... AUTH_TOKEN=... FROM_NUMBER=+1... RELAY_AUTH_TOKEN=... python backend/call_relay.py
"""

from __future__ import annotations

import hmac
import os
import re
from xml.sax.saxutils import escape as xml_escape

import requests
from flask import Flask, jsonify, request

app = Flask(__name__)

E164_OR_DIGITS = re.compile(r"^\+?[0-9]{6,15}$")
REQUEST_TIMEOUT_SEC = 12


def _check_relay_auth() -> bool:
    expected = os.environ.get("RELAY_AUTH_TOKEN", "").strip()
    if not expected:
        return True
    auth_header = request.headers.get("Authorization", "")
    if not auth_header.startswith("Bearer "):
        return False
    supplied = auth_header[len("Bearer "):].strip()
    return hmac.compare_digest(supplied, expected)


def _normalize_number(raw: str) -> str:
    return re.sub(r"[\s\-()]", "", (raw or "").strip())


def _place_twilio_call(to_num: str, from_num: str, message: str) -> tuple[int, dict]:
    sid = os.environ.get("ACCOUNT_SID", "").strip()
    token = os.environ.get("AUTH_TOKEN", "").strip()
    if not sid or not token:
        return 500, {"status": "failed", "error": "Server missing Twilio ACCOUNT_SID or AUTH_TOKEN"}
    if not from_num:
        return 400, {"status": "failed", "error": "Missing FROM_NUMBER"}

    safe_msg = xml_escape(message)
    twiml = f"<Response><Pause length=\"1\"/><Say>{safe_msg}</Say></Response>"
    url = f"https://api.twilio.com/2010-04-01/Accounts/{sid}/Calls.json"
    resp = requests.post(
        url,
        auth=(sid, token),
        data={"To": to_num, "From": from_num, "Twiml": twiml},
        timeout=REQUEST_TIMEOUT_SEC,
    )
    if 200 <= resp.status_code < 300:
        data = resp.json()
        return 200, {"call_id": data.get("sid", ""), "status": data.get("status", "queued")}
    return resp.status_code, {"status": "failed", "error": f"Twilio rejected call (HTTP {resp.status_code})"}


def _place_vobiz_or_custom_call(provider: str, to_num: str, from_num: str, message: str, target_name: str) -> tuple[int, dict]:
    base_url = os.environ.get("VOBIZ_BASE_URL", "").strip().rstrip("/")
    api_key = os.environ.get("API_KEY", "").strip() or os.environ.get("AUTH_TOKEN", "").strip()
    if not base_url or not api_key:
        return 500, {"status": "failed", "error": f"Server missing VOBIZ_BASE_URL or API_KEY for {provider}"}

    if not base_url.lower().startswith("https://"):
        return 500, {"status": "failed", "error": "VOBIZ_BASE_URL must use HTTPS"}

    resp = requests.post(
        f"{base_url}/calls",
        headers={"Authorization": f"Bearer {api_key}", "Content-Type": "application/json"},
        json={
            "to": to_num,
            "from": from_num,
            "target_name": target_name,
            "message": message,
            "provider": provider,
        },
        timeout=REQUEST_TIMEOUT_SEC,
    )
    if 200 <= resp.status_code < 300:
        data = resp.json() if resp.headers.get("Content-Type", "").startswith("application/json") else {}
        return 200, {"call_id": str(data.get("call_id", data.get("id", ""))), "status": str(data.get("status", "queued"))}
    return resp.status_code, {"status": "failed", "error": f"Provider rejected call (HTTP {resp.status_code})"}


@app.get("/health")
def health():
    provider = os.environ.get("PROVIDER", "twilio").strip().lower()
    return jsonify({"status": "ok", "provider": provider}), 200


@app.post("/calls/speak")
def calls_speak():
    if not _check_relay_auth():
        return jsonify({"status": "failed", "error": "Unauthorized"}), 401

    body = request.get_json(silent=True) or {}
    to_num = _normalize_number(str(body.get("to", "")))
    target_name = str(body.get("target_name", "")).strip()[:80]
    message = str(body.get("message", "")).strip()[:600]
    provider = str(body.get("provider", os.environ.get("PROVIDER", "twilio"))).strip().lower()
    from_num = _normalize_number(str(body.get("from", ""))) or _normalize_number(os.environ.get("FROM_NUMBER", ""))

    if not E164_OR_DIGITS.match(to_num):
        return jsonify({"status": "failed", "error": "Invalid destination phone number"}), 400
    if not message:
        return jsonify({"status": "failed", "error": "Message cannot be empty"}), 400

    try:
        if provider == "twilio":
            code, payload = _place_twilio_call(to_num, from_num, message)
        elif provider in ("vobiz", "custom"):
            code, payload = _place_vobiz_or_custom_call(provider, to_num, from_num, message, target_name)
        else:
            return jsonify({"status": "failed", "error": f"Unsupported provider: {provider}"}), 400
        return jsonify(payload), code
    except requests.Timeout:
        return jsonify({"status": "failed", "error": "Upstream voice provider timed out"}), 504
    except requests.RequestException:
        return jsonify({"status": "failed", "error": "Upstream voice provider network error"}), 502


if __name__ == "__main__":
    port = int(os.environ.get("PORT", "8080"))
    app.run(host="0.0.0.0", port=port)
