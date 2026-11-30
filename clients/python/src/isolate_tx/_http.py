"""Minimal JSON-over-HTTP transport built on :mod:`urllib.request` (no third-party deps)."""

from __future__ import annotations

import json
import socket
import urllib.error
import urllib.parse
import urllib.request
from typing import Any, Dict, Mapping, Optional

from ._errors import IsolateConnectionError, error_from_response
from ._version import __version__


class HttpTransport:
    """Sends one JSON request per call. Thread-safe; holds no connection state."""

    def __init__(self, base_url: str, api_key: Optional[str], timeout: float) -> None:
        self.base_url = base_url.rstrip("/")
        self.api_key = api_key
        self.timeout = timeout

    def request(
        self,
        method: str,
        path: str,
        body: Optional[Mapping[str, Any]] = None,
        *,
        query: Optional[Mapping[str, str]] = None,
        tx_id: Optional[str] = None,
    ) -> Dict[str, Any]:
        """Send a request and return the decoded JSON body, or raise an IsolateError."""
        url = self.base_url + path
        if query:
            url += "?" + urllib.parse.urlencode(query)
        headers = {
            "Accept": "application/json",
            "User-Agent": f"isolate-tx-python/{__version__}",
        }
        data: Optional[bytes] = None
        if body is not None:
            data = json.dumps(body, ensure_ascii=False).encode("utf-8")
            headers["Content-Type"] = "application/json; charset=utf-8"
        if self.api_key:
            headers["Authorization"] = f"Bearer {self.api_key}"
        req = urllib.request.Request(url, data=data, headers=headers, method=method)
        try:
            with urllib.request.urlopen(req, timeout=self.timeout) as resp:
                raw = resp.read()
        except urllib.error.HTTPError as exc:
            try:
                raw_err = exc.read()
            finally:
                exc.close()
            raise error_from_response(exc.code, _decode(raw_err), tx_id) from None
        except (urllib.error.URLError, socket.timeout, TimeoutError, ConnectionError) as exc:
            reason = getattr(exc, "reason", exc)
            raise IsolateConnectionError(
                0,
                "connection_error",
                f"cannot reach Isolate at {self.base_url}: {reason}",
                tx_id=tx_id,
            ) from exc
        decoded = _decode(raw)
        return decoded if isinstance(decoded, dict) else {}


def _decode(raw: bytes) -> Any:
    if not raw:
        return {}
    try:
        return json.loads(raw.decode("utf-8"))
    except (ValueError, UnicodeDecodeError):
        return {"message": raw.decode("utf-8", "replace")[:500]}


def tx_path(tx_id: str, action: str = "") -> str:
    """Return ``/v1/tx/{txId}[/action]`` with the id percent-encoded."""
    path = "/v1/tx/" + urllib.parse.quote(tx_id, safe="")
    return path + "/" + action if action else path
