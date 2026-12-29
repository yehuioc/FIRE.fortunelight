"""Optional iroh transport for a single paired mobile. No HTTP forwarding or discovery."""
import asyncio
import json
import threading

from .phone_sync import dispatch, read_pairing

RELAY = "https://aps1-1.relay.n0.iroh.link."
ALPN = b"fortune-light/1"


class RemoteServer:
    def __init__(self, pairing, path):
        self.pairing = pairing
        self.ledger_path = path
        self.history = pairing.history
        self.token_hash = pairing.token_hash
        self.last_success = None
        self.ready = False
        self.stop = threading.Event()
        self.worker = threading.Thread(target=self._run, name="phone-iroh", daemon=True)
        self.worker.start()

    def shutdown(self):
        self.stop.set()

    def server_close(self):
        self.worker.join(timeout=2)

    def _run(self):
        while not self.stop.is_set():
            try:
                asyncio.run(self._serve())
            except Exception:
                # A missing optional library or offline relay must not stop the desktop.
                self.ready = False
            if self.stop.wait(10):
                return

    async def _serve(self):
        import iroh
        secret = self.pairing.identity.read_bytes()
        if len(secret) != 32 or iroh.SecretKey.from_bytes(secret).public().to_bytes().hex() != self.pairing.identity.stem[5:]:
            raise ValueError("invalid endpoint identity")
        opts = iroh.EndpointOptions(preset=iroh.preset_minimal(), secret_key=secret, alpns=[ALPN],
                                    relay_mode=iroh.RelayMode.custom_from_urls([RELAY]))
        endpoint = await asyncio.wait_for(iroh.Endpoint.bind(opts), 15)
        sessions = set()
        try:
            async def listen():
                await asyncio.wait_for(endpoint.online(), 25)
                self.ready = True
                while not self.stop.is_set():
                    incoming = await endpoint.accept_next()
                    if incoming is None:
                        break
                    if len(sessions) >= 6:
                        await incoming.refuse()
                        continue
                    task = asyncio.create_task(self._session(incoming))
                    sessions.add(task)
                    task.add_done_callback(sessions.discard)

            listener = asyncio.create_task(listen())
            try:
                while not self.stop.is_set() and not listener.done():
                    await asyncio.sleep(0.25)
            finally:
                listener.cancel()
                await asyncio.gather(listener, return_exceptions=True)
        finally:
            self.ready = False
            for task in sessions:
                task.cancel()
            await asyncio.gather(*sessions, return_exceptions=True)
            await asyncio.wait_for(endpoint.close(), 4)

    def _request(self, raw):
        if self.stop.is_set() or read_pairing(self.ledger_path) != self.pairing:
            return 401, {"error": "pairing_required"}
        message = json.loads(raw)
        if not isinstance(message, dict) or not isinstance(message.get("body"), dict):
            return 422, {"error": "invalid_entry"}
        body = json.dumps(message["body"], ensure_ascii=False, separators=(",", ":")).encode()
        code, reply = dispatch(self, message.get("route"), message.get("token"), body)
        if code == 200 and message.get("route") == "/v1/history":
            from datetime import datetime
            self.last_success = datetime.now().isoformat(timespec="seconds")
        return code, reply

    async def _session(self, incoming):
        try:
            handshake = await asyncio.wait_for(incoming.accept(), 5)
            connection = await asyncio.wait_for(handshake.connect(), 10)
            while not self.stop.is_set():
                stream = await asyncio.wait_for(connection.accept_bi(), 20)
                raw = await asyncio.wait_for(stream.recv().read_to_end(8192), 8)
                code, body = await asyncio.to_thread(self._request, raw)
                data = json.dumps({"code": code, "body": body}, ensure_ascii=False, separators=(",", ":")).encode()
                send = stream.send()
                await asyncio.wait_for(send.write_all(data), 20)
                await send.finish()
        except Exception:
            # Invalid frames, disconnects and timeouts end only this client session.
            return
