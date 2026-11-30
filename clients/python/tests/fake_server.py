"""An in-memory fake of the Isolate HTTP API (docs/http-api.md), for tests only.

Implements MVCC reads at a snapshot, buffered writes, effects, tokens, commit validation
(WRITE_WRITE_CONFLICT for any isolation except read_committed, READ_WRITE_CONFLICT for
serializable), abort, status, /v1/kv, /v1/stats, /healthz, and optional bearer auth.
"""

from __future__ import annotations

import json
import os
import sys
import threading
import urllib.parse
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from typing import Any, Dict, List, Optional, Tuple

# Make the src layout importable for every test module that imports this one.
SRC = os.path.join(os.path.dirname(os.path.dirname(os.path.abspath(__file__))), "src")
if SRC not in sys.path:
    sys.path.insert(0, SRC)


class FakeTx:
    def __init__(self, tx_id: str, body: Dict[str, Any], snapshot_ts: int) -> None:
        self.tx_id = tx_id
        self.agent = body["agent"]
        self.isolation = body.get("isolation", "snapshot")
        self.retry_of = body.get("retryOf")
        self.snapshot_ts = snapshot_ts
        self.status = "ACTIVE"
        self.writes: Dict[str, Optional[str]] = {}
        self.reads: set = set()
        self.effects: List[Dict[str, str]] = []
        self.tokens = 0


class FakeIsolate:
    """Shared state behind the fake HTTP server."""

    def __init__(self, api_key: Optional[str] = None, effects: Tuple[str, ...] = ("issue-refund",)) -> None:
        self.lock = threading.RLock()
        self.api_key = api_key
        self.known_effects = set(effects)
        self.clock = 100
        self.next_id = 0x1A2B
        # key -> list of (commit_ts, value), ascending
        self.versions: Dict[str, List[Tuple[int, Optional[str]]]] = {}
        self.txs: Dict[str, FakeTx] = {}
        self.begins: List[Dict[str, Any]] = []
        self.requests: List[Tuple[str, str, Dict[str, str]]] = []
        self.delivered_effects: List[Dict[str, str]] = []
        self.commits = 0
        self.aborts: Dict[str, int] = {}
        self.fenced = False
        # path suffix (e.g. "commit") -> list of (status, body) to return instead of handling
        self.inject: Dict[str, List[Tuple[int, Dict[str, Any]]]] = {}
        self.raw_reply: Optional[Tuple[int, bytes]] = None

    # -- helpers -----------------------------------------------------------------------

    def seed(self, key: str, value: Optional[str]) -> None:
        with self.lock:
            self.clock += 1
            self.versions.setdefault(key, []).append((self.clock, value))

    def latest(self, key: str) -> Tuple[int, Optional[str]]:
        vs = self.versions.get(key)
        return vs[-1] if vs else (0, None)

    def at(self, key: str, ts: int) -> Optional[str]:
        val = None
        for cts, v in self.versions.get(key, []):
            if cts <= ts:
                val = v
        return val

    def _abort(self, tx: FakeTx, reason: str) -> None:
        tx.status = "ABORTED"
        self.aborts[reason] = self.aborts.get(reason, 0) + 1

    # -- request handling --------------------------------------------------------------

    def handle(self, method: str, path: str, query: Dict[str, str], body: Any, headers: Dict[str, str]) -> Tuple[int, Any]:
        with self.lock:
            self.requests.append((method, path, headers))
            if path == "/healthz":
                if self.fenced:
                    return 503, err("fenced", "node was fenced")
                return 200, {"status": "ok", "epoch": "3", "nodeId": "fake-1"}
            if self.api_key is not None and headers.get("authorization") != f"Bearer {self.api_key}":
                return 401, err("unauthorized", "missing or wrong API key")
            parts = [p for p in path.split("/") if p]
            # Injection key: "tx" (begin), "kv", "stats", "status" (GET /v1/tx/id) or the tx action.
            if len(parts) >= 4:
                action = parts[3]
            elif len(parts) == 3:
                action = "status"
            else:
                action = parts[-1] if parts else ""
            queued = self.inject.get(action)
            if queued:
                return queued.pop(0)
            if path == "/v1/kv" and method == "GET":
                key = query.get("key")
                if not key:
                    return 400, err("invalid_request", "key is required")
                return 200, {"key": key, "value": self.latest(key)[1]}
            if path == "/v1/stats" and method == "GET":
                return 200, {
                    "commits": str(self.commits),
                    "aborts": {k: str(v) for k, v in self.aborts.items()},
                    "active": str(sum(1 for t in self.txs.values() if t.status == "ACTIVE")),
                }
            if path == "/v1/tx" and method == "POST":
                return self.begin(body)
            if len(parts) >= 3 and parts[:2] == ["v1", "tx"]:
                tx_id = urllib.parse.unquote(parts[2])
                tx = self.txs.get(tx_id)
                if tx is None:
                    return 404, err("tx_not_found", f"tx {tx_id} not found")
                if len(parts) == 3 and method == "GET":
                    return 200, {"txId": tx.tx_id, "status": tx.status, "agent": tx.agent,
                                 "snapshotTs": str(tx.snapshot_ts), "tokens": str(tx.tokens)}
                if method == "POST" and len(parts) == 4:
                    return self.tx_action(tx, parts[3], body)
            return 404, err("not_found", f"no route {method} {path}")

    def begin(self, body: Any) -> Tuple[int, Any]:
        if not isinstance(body, dict) or not body.get("agent"):
            return 400, err("invalid_request", "agent is required")
        if body.get("isolation", "snapshot") not in ("read_committed", "snapshot", "serializable"):
            return 400, err("invalid_request", "bad isolation")
        self.begins.append(dict(body))
        self.next_id += 1
        tx_id = format(self.next_id, "x")
        tx = FakeTx(tx_id, body, self.clock)
        self.txs[tx_id] = tx
        return 201, {"txId": tx_id, "snapshotTs": str(tx.snapshot_ts), "status": "ACTIVE"}

    def tx_action(self, tx: FakeTx, action: str, body: Any) -> Tuple[int, Any]:
        if action == "abort":
            if tx.status == "ACTIVE":
                self._abort(tx, "USER_ABORT")
            return 200, {"txId": tx.tx_id, "status": "ABORTED"}
        if tx.status != "ACTIVE":
            return 409, err("not_active", f"tx {tx.tx_id} is {tx.status}")
        if not isinstance(body, dict):
            return 400, err("invalid_request", "body must be an object")
        if action == "read":
            out = {}
            for k in body.get("keys", []):
                tx.reads.add(k)
                if k in tx.writes:
                    out[k] = tx.writes[k]
                elif tx.isolation == "read_committed":
                    out[k] = self.latest(k)[1]
                else:
                    out[k] = self.at(k, tx.snapshot_ts)
            return 200, {"values": out}
        if action == "write":
            writes = body.get("writes", {})
            for k, v in writes.items():
                if v is not None and not isinstance(v, str):
                    return 400, err("invalid_request", "values must be strings")
            tx.writes.update(writes)
            return 200, {"buffered": len(writes)}
        if action == "effects":
            effs = body.get("effects", [])
            for e in effs:
                if e.get("name") not in self.known_effects:
                    return 422, err("unknown_effect", f"effect {e.get('name')} is not configured")
                if not isinstance(e.get("payload"), str):
                    return 400, err("invalid_request", "payload must be a string")
            tx.effects.extend(effs)
            return 200, {"queued": len(effs)}
        if action == "tokens":
            tx.tokens += int(body.get("tokens", 0))
            return 200, {"tokens": str(tx.tokens)}
        if action == "commit":
            return self.commit(tx)
        return 404, err("not_found", action)

    def commit(self, tx: FakeTx) -> Tuple[int, Any]:
        if tx.isolation != "read_committed":
            for k in tx.writes:
                if self.latest(k)[0] > tx.snapshot_ts:
                    self._abort(tx, "WRITE_WRITE_CONFLICT")
                    return 409, aborted(tx.tx_id, "WRITE_WRITE_CONFLICT", True)
        if tx.isolation == "serializable":
            for k in tx.reads - set(tx.writes):
                if self.latest(k)[0] > tx.snapshot_ts:
                    self._abort(tx, "READ_WRITE_CONFLICT")
                    return 409, aborted(tx.tx_id, "READ_WRITE_CONFLICT", True)
        read_only = not tx.writes and not tx.effects
        self.clock += 1
        for k, v in tx.writes.items():
            self.versions.setdefault(k, []).append((self.clock, v))
        self.delivered_effects.extend(tx.effects)
        tx.status = "COMMITTED"
        self.commits += 1
        return 200, {"txId": tx.tx_id, "commitTs": str(self.clock), "readOnly": read_only,
                     "applyPending": False, "pendingEffects": 0}


def err(code: str, message: str) -> Dict[str, Any]:
    return {"error": code, "message": message}


def aborted(tx_id: str, reason: str, retryable: bool) -> Dict[str, Any]:
    return {"error": "aborted", "reason": reason, "retryable": retryable,
            "message": f"tx {tx_id} aborted: {reason}"}


class _Handler(BaseHTTPRequestHandler):
    server: "_Server"
    protocol_version = "HTTP/1.1"

    def log_message(self, format: str, *args: Any) -> None:  # silence test output
        pass

    def _serve(self) -> None:
        parsed = urllib.parse.urlsplit(self.path)
        query = dict(urllib.parse.parse_qsl(parsed.query))
        length = int(self.headers.get("Content-Length") or 0)
        raw = self.rfile.read(length) if length else b""
        state = self.server.state
        if state.raw_reply is not None:
            status, data = state.raw_reply
            self._send(status, data, "text/plain")
            return
        try:
            body = json.loads(raw) if raw else None
        except ValueError:
            self._reply(400, err("invalid_request", "malformed JSON"))
            return
        headers = {k.lower(): v for k, v in self.headers.items()}
        status, payload = state.handle(self.command, parsed.path, query, body, headers)
        self._reply(status, payload)

    def _reply(self, status: int, payload: Any) -> None:
        self._send(status, json.dumps(payload).encode("utf-8"), "application/json")

    def _send(self, status: int, data: bytes, ctype: str) -> None:
        self.send_response(status)
        self.send_header("Content-Type", ctype)
        self.send_header("Content-Length", str(len(data)))
        self.end_headers()
        self.wfile.write(data)

    do_GET = _serve
    do_POST = _serve


class _Server(ThreadingHTTPServer):
    daemon_threads = True
    state: FakeIsolate


class FakeServer:
    """Runs a :class:`FakeIsolate` on a random localhost port in a background thread."""

    def __init__(self, **kwargs: Any) -> None:
        self.state = FakeIsolate(**kwargs)
        self._httpd = _Server(("127.0.0.1", 0), _Handler)
        self._httpd.state = self.state
        self._thread = threading.Thread(
            target=self._httpd.serve_forever, kwargs={"poll_interval": 0.01}, daemon=True
        )

    @property
    def url(self) -> str:
        host, port = self._httpd.server_address[:2]
        return f"http://{host}:{port}"

    def __enter__(self) -> "FakeServer":
        self._thread.start()
        return self

    def __exit__(self, *exc: Any) -> None:
        self._httpd.shutdown()
        self._httpd.server_close()
