"""Nyx Remote — Apple TV remote control service for the Nyx Cast Android app.

Runs on the NAS (host network, port 7790) and talks to the Apple TV with pyatv:
AirPlay (MRP tunnel: buttons, now playing) + Companion (keyboard, apps, power).

Pairing doubles as login: a phone gets its token only after typing the PIN the
TV shows, so only someone who can see the TV can control it.

Endpoints (JSON):
  GET  /health                     open
  POST /pair/start                 open   → {"protocol": "airplay"|"companion"}  (TV shows a PIN)
  POST /pair/finish {"pin": 1234}  open   → {"next": ...} or {"token": "..."}
  GET  /status                     token  → paired, power, app, now playing, keyboard focus
  POST /key/<name>[?action=hold|double]   token
  POST /power/<on|off>             token
  POST /volume/<up|down>           token
  GET  /apps                       token  → [{"name","id"}]
  POST /app/<bundle id>            token
  POST /text {"text": "..."}       token  (replaces the on-screen keyboard text)
Token goes in the X-Token header.
"""

import asyncio
import json
import logging
import os
import secrets

from aiohttp import web
import pyatv
from pyatv.const import InputAction, Protocol
from pyatv.interface import DeviceListener

logging.basicConfig(level=logging.INFO, format="%(asctime)s %(levelname)s %(message)s")
log = logging.getLogger("nyx-remote")

ATV_HOST = os.environ.get("ATV_HOST", "10.100.102.18")
PORT = int(os.environ.get("PORT", "7790"))
STATE_FILE = os.environ.get("STATE_FILE", "/data/state.json")

PROTOCOLS = [("airplay", Protocol.AirPlay), ("companion", Protocol.Companion)]
KEYS = {
    "up", "down", "left", "right", "select", "menu", "home", "top_menu",
    "play_pause", "play", "pause", "next", "previous",
    "skip_forward", "skip_backward", "channel_up", "channel_down", "screensaver",
}
ACTION_KEYS = {"select", "menu", "home"}  # accept ?action=hold|double


# ---------- state ----------

def load_state():
    try:
        with open(STATE_FILE) as f:
            s = json.load(f)
    except FileNotFoundError:
        s = {}
    s.setdefault("credentials", {})
    s.setdefault("tokens", [])
    return s


def save_state():
    tmp = STATE_FILE + ".tmp"
    with open(tmp, "w") as f:
        json.dump(STATE, f, indent=2)
    os.replace(tmp, STATE_FILE)


STATE = load_state()


# ---------- Apple TV connection ----------

class Link(DeviceListener):
    def connection_lost(self, exception):
        log.warning("connection lost: %s", exception)
        drop_connection()

    def connection_closed(self):
        log.info("connection closed")
        drop_connection()


ATV = None
CONNECT_LOCK = asyncio.Lock()


def drop_connection():
    global ATV
    if ATV is not None:
        try:
            ATV.close()
        except Exception:  # noqa: BLE001
            pass
    ATV = None


async def find_tv():
    loop = asyncio.get_running_loop()
    found = await pyatv.scan(loop, hosts=[ATV_HOST], timeout=5)
    if not found:
        raise web.HTTPServiceUnavailable(text=json.dumps({"error": f"Apple TV not found at {ATV_HOST}"}),
                                         content_type="application/json")
    return found[0]


async def tv():
    """Connected Apple TV, reconnecting when needed."""
    global ATV
    async with CONNECT_LOCK:
        if ATV is not None:
            return ATV
        if not STATE["credentials"]:
            raise web.HTTPConflict(text=json.dumps({"error": "not paired"}), content_type="application/json")
        conf = await find_tv()
        for name, proto in PROTOCOLS:
            creds = STATE["credentials"].get(name)
            if creds:
                conf.set_credentials(proto, creds)
        ATV = await pyatv.connect(conf, asyncio.get_running_loop())
        ATV.listener = Link()
        log.info("connected to %s", conf.name)
        return ATV


async def run(action):
    """Runs action(atv); on a dead connection reconnects once and retries."""
    try:
        return await action(await tv())
    except web.HTTPException:
        raise
    except Exception as first:  # noqa: BLE001
        log.warning("command failed (%s), reconnecting", first)
        drop_connection()
        try:
            return await action(await tv())
        except web.HTTPException:
            raise
        except Exception as second:  # noqa: BLE001
            raise web.HTTPBadGateway(text=json.dumps({"error": str(second)}), content_type="application/json")


# ---------- pairing ----------

PAIRING = {"handler": None, "protocol": None}
PAIR_LOCK = asyncio.Lock()


async def pair_start(request):
    async with PAIR_LOCK:
        if PAIRING["handler"] is not None:
            await PAIRING["handler"].close()
            PAIRING["handler"] = None

        conf = await find_tv()
        missing = [(n, p) for n, p in PROTOCOLS if n not in STATE["credentials"]]
        # Already paired: a new phone still has to prove it can see the TV, so re-pair Companion.
        name, proto = missing[0] if missing else ("companion", Protocol.Companion)

        handler = await pyatv.pair(conf, proto, asyncio.get_running_loop())
        await handler.begin()
        PAIRING.update(handler=handler, protocol=name)
        log.info("pairing %s started (TV shows a PIN)", name)
        return web.json_response({"protocol": name, "device_provides_pin": handler.device_provides_pin})


async def pair_finish(request):
    body = await request.json()
    async with PAIR_LOCK:
        handler, name = PAIRING["handler"], PAIRING["protocol"]
        if handler is None:
            return web.json_response({"error": "start pairing first"}, status=409)
        try:
            handler.pin(int(str(body.get("pin", "")).strip()))
            await handler.finish()
            ok = handler.has_paired
            if ok:
                STATE["credentials"][name] = handler.service.credentials
        except Exception as e:  # noqa: BLE001
            log.warning("pairing %s failed: %s", name, e)
            ok = False
        finally:
            await handler.close()
            PAIRING.update(handler=None, protocol=None)

        if not ok:
            return web.json_response({"error": "wrong PIN or pairing refused"}, status=400)

        drop_connection()  # reconnect with the new credentials
        remaining = [n for n, _ in PROTOCOLS if n not in STATE["credentials"]]
        if remaining:
            save_state()
            return web.json_response({"ok": True, "next": remaining[0]})

        token = secrets.token_urlsafe(24)
        STATE["tokens"].append(token)
        save_state()
        log.info("paired; issued a token (%d phones)", len(STATE["tokens"]))
        return web.json_response({"ok": True, "token": token})


# ---------- auth ----------

@web.middleware
async def auth(request, handler):
    if request.path in ("/health", "/pair/start", "/pair/finish"):
        return await handler(request)
    if request.headers.get("X-Token") not in STATE["tokens"]:
        return web.json_response({"error": "unauthorized"}, status=401)
    return await handler(request)


# ---------- commands ----------

async def health(request):
    return web.json_response({"ok": True, "paired": sorted(STATE["credentials"]), "tv": ATV_HOST})


async def status(request):
    async def read(atv):
        info = {"paired": True, "power": None, "app": None, "title": None, "artist": None,
                "state": None, "keyboard": None}
        try:
            info["power"] = str(atv.power.power_state).split(".")[-1].lower()
        except Exception:  # noqa: BLE001
            pass
        try:
            app = atv.metadata.app
            info["app"] = app.name if app else None
        except Exception:  # noqa: BLE001
            pass
        try:
            p = await atv.metadata.playing()
            info.update(title=p.title, artist=p.artist, state=str(p.device_state).split(".")[-1].lower())
        except Exception:  # noqa: BLE001
            pass
        try:
            info["keyboard"] = str(atv.keyboard.text_focus_state).split(".")[-1].lower()
        except Exception:  # noqa: BLE001
            pass
        return info

    return web.json_response(await run(read))


async def key(request):
    name = request.match_info["name"]
    if name not in KEYS:
        return web.json_response({"error": f"unknown key {name}"}, status=404)
    action = request.query.get("action")

    async def press(atv):
        fn = getattr(atv.remote_control, name)
        if name in ACTION_KEYS and action == "hold":
            await fn(action=InputAction.Hold)
        elif name in ACTION_KEYS and action == "double":
            await fn(action=InputAction.DoubleTap)
        else:
            await fn()

    await run(press)
    return web.json_response({"ok": True})


async def power(request):
    on = request.match_info["state"] == "on"
    await run(lambda atv: atv.power.turn_on() if on else atv.power.turn_off())
    return web.json_response({"ok": True})


async def volume(request):
    up = request.match_info["dir"] == "up"

    async def change(atv):
        try:
            await (atv.audio.volume_up() if up else atv.audio.volume_down())
        except Exception:  # noqa: BLE001  older path
            await (atv.remote_control.volume_up() if up else atv.remote_control.volume_down())

    await run(change)
    return web.json_response({"ok": True})


async def apps(request):
    async def listing(atv):
        return sorted(({"name": a.name, "id": a.identifier} for a in await atv.apps.app_list()),
                      key=lambda a: (a["name"] or "").lower())

    return web.json_response(await run(listing))


async def launch(request):
    bundle = request.match_info["bundle"]
    await run(lambda atv: atv.apps.launch_app(bundle))
    return web.json_response({"ok": True})


async def text(request):
    body = await request.json()
    value = str(body.get("text", ""))
    await run(lambda atv: atv.keyboard.text_set(value))
    return web.json_response({"ok": True})


def main():
    app = web.Application(middlewares=[auth])
    app.add_routes([
        web.get("/health", health),
        web.post("/pair/start", pair_start),
        web.post("/pair/finish", pair_finish),
        web.get("/status", status),
        web.post("/key/{name}", key),
        web.post("/power/{state:on|off}", power),
        web.post("/volume/{dir:up|down}", volume),
        web.get("/apps", apps),
        web.post("/app/{bundle}", launch),
        web.post("/text", text),
    ])
    log.info("Nyx Remote on :%d → Apple TV %s (paired: %s)", PORT, ATV_HOST, sorted(STATE["credentials"]))
    web.run_app(app, host="0.0.0.0", port=PORT, access_log=None)


if __name__ == "__main__":
    main()
