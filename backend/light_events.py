"""Wake local dashboards only after a committed phone movement. No polling task."""
from __future__ import annotations

import asyncio
import json
from threading import Lock

from . import store

_KEY = "recent_phone_lights"
_lock = Lock()
_watchers = set()


def recent(conn):
    return json.loads(store.meta(conn, _KEY, "[]"))


def append(conn, entry_id, feedback):
    event = {k: v for k, v in feedback.items() if k != "stats"}
    event["id"] = entry_id
    store.set_meta(conn, _KEY, json.dumps(recent(conn)[-31:] + [event], ensure_ascii=False))


def committed():
    with _lock:
        clients = list(_watchers)
    for loop, signal in clients:
        try:
            loop.call_soon_threadsafe(signal.set)
        except RuntimeError:
            # A closing browser or stopped loop cannot change a committed receipt.
            pass


async def changes():
    loop = asyncio.get_running_loop()
    signal = asyncio.Event()
    pair = (loop, signal)
    with _lock:
        _watchers.add(pair)
    try:
        yield ": connected\n\n"
        while True:
            try:
                await asyncio.wait_for(signal.wait(), timeout=25)
            except asyncio.TimeoutError:
                yield ": keepalive\n\n"
            else:
                signal.clear()
                yield "data: refresh\n\n"
    finally:
        with _lock:
            _watchers.discard(pair)
