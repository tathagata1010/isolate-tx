import os
import socket
import unittest
from unittest import mock

from fake_server import FakeServer

from isolate_tx import (
    Fenced,
    InDoubt,
    InvalidRequest,
    Isolate,
    IsolateConnectionError,
    IsolateError,
    TooManyTransactions,
    TransactionNotActive,
    TransactionNotFound,
    TxAborted,
    Unauthorized,
    UnknownEffect,
)
from isolate_tx._errors import error_from_response


class ErrorMappingTest(unittest.TestCase):
    def test_codes_map_to_classes(self) -> None:
        cases = [
            (400, "invalid_request", InvalidRequest),
            (401, "unauthorized", Unauthorized),
            (404, "tx_not_found", TransactionNotFound),
            (409, "aborted", TxAborted),
            (409, "not_active", TransactionNotActive),
            (413, "too_large", InvalidRequest),
            (422, "unknown_effect", UnknownEffect),
            (429, "too_many_transactions", TooManyTransactions),
            (500, "in_doubt", InDoubt),
            (500, "internal_error", IsolateError),
            (503, "fenced", Fenced),
        ]
        for status, code, cls in cases:
            e = error_from_response(status, {"error": code, "message": "m"}, "t1")
            self.assertIs(type(e), cls, code)
            self.assertIsInstance(e, IsolateError)
            self.assertEqual((e.status, e.error, e.message, e.tx_id), (status, code, "m", "t1"))

    def test_retryable_from_body_or_reason(self) -> None:
        e = error_from_response(409, {"error": "aborted", "reason": "USER_ABORT", "retryable": True})
        self.assertTrue(e.retryable)
        e = error_from_response(409, {"error": "aborted", "reason": "WOUNDED"})
        self.assertTrue(e.retryable)
        e = error_from_response(409, {"error": "aborted", "reason": "IDLE_TIMEOUT"})
        self.assertFalse(e.retryable)

    def test_unknown_body_falls_back_to_status(self) -> None:
        self.assertIs(type(error_from_response(404, "not json")), TransactionNotFound)
        self.assertIs(type(error_from_response(418, {})), IsolateError)
        e = error_from_response(502, {})
        self.assertEqual((e.error, e.message), ("http_error", "HTTP 502"))

    def test_str_and_repr(self) -> None:
        e = TxAborted(409, "aborted", "tx 1 aborted", reason="WOUNDED", retryable=True, tx_id="1")
        self.assertEqual(str(e), "[409 aborted] tx 1 aborted")
        self.assertIn("WOUNDED", repr(e))


class ErrorsOverHttpTest(unittest.TestCase):
    def test_401_without_or_with_wrong_key(self) -> None:
        with FakeServer(api_key="s3cret") as server:
            with mock.patch.dict(os.environ, {"ISOLATE_API_KEY": ""}):
                with self.assertRaises(Unauthorized) as cm:
                    Isolate(server.url).get("k")
            self.assertEqual(cm.exception.status, 401)
            with self.assertRaises(Unauthorized):
                Isolate(server.url, api_key="wrong").get("k")
            iso = Isolate(server.url, api_key="s3cret")
            self.assertIsNone(iso.get("k"))
            with iso.transaction("a") as tx:
                tx.write("k", "v")
            self.assertEqual(server.state.requests[-1][2]["authorization"], "Bearer s3cret")
            # /healthz stays open
            self.assertEqual(Isolate(server.url, api_key="wrong").health()["status"], "ok")

    def test_api_key_and_url_from_env(self) -> None:
        with FakeServer(api_key="envkey") as server:
            with mock.patch.dict(os.environ, {"ISOLATE_URL": server.url, "ISOLATE_API_KEY": "envkey"}):
                iso = Isolate()
                self.assertEqual(iso.url, server.url)
                self.assertIsNone(iso.get("k"))

    def test_default_url(self) -> None:
        with mock.patch.dict(os.environ, {"ISOLATE_URL": ""}):
            self.assertEqual(Isolate().url, "http://localhost:7070")
        self.assertEqual(Isolate("http://h:1/").url, "http://h:1")

    def test_404_unknown_transaction(self) -> None:
        with FakeServer() as server:
            iso = Isolate(server.url)
            tx = iso.begin("a")
            server.state.txs.clear()  # expired on the server
            with self.assertRaises(TransactionNotFound) as cm:
                tx.read("k")
            self.assertEqual(cm.exception.tx_id, tx.tx_id)
            tx.abort()  # an expired tx counts as aborted, no error
            self.assertEqual(tx.status, "ABORTED")

    def test_409_aborted_and_not_active(self) -> None:
        with FakeServer() as server:
            iso = Isolate(server.url)
            server.state.seed("k", "1")
            tx = iso.begin("a", isolation="serializable")
            tx.read("k")
            server.state.seed("k", "2")
            with self.assertRaises(TxAborted) as cm:
                tx.commit()
            self.assertEqual(cm.exception.reason, "READ_WRITE_CONFLICT")
            self.assertTrue(cm.exception.retryable)
            # Further use re-raises the abort locally
            with self.assertRaises(TxAborted):
                tx.read("k")
            # Server-side not_active (e.g. finished by another client)
            tx2 = iso.begin("a")
            server.state.txs[tx2.tx_id or ""].status = "COMMITTED"
            with self.assertRaises(TransactionNotActive):
                tx2.write("k", "v")

    def test_422_unknown_effect(self) -> None:
        with FakeServer() as server:
            iso = Isolate(server.url)
            with self.assertRaises(UnknownEffect) as cm:
                with iso.transaction("a") as tx:
                    tx.after_commit("send-fax", {"to": "x"})
            self.assertEqual(cm.exception.status, 422)
            self.assertEqual(cm.exception.error, "unknown_effect")
            self.assertEqual(tx.status, "ABORTED")

    def test_400_invalid_request(self) -> None:
        with FakeServer() as server:
            with self.assertRaises(InvalidRequest):
                Isolate(server.url).begin("a", isolation="chaos")

    def test_503_fenced_health(self) -> None:
        with FakeServer() as server:
            server.state.fenced = True
            with self.assertRaises(Fenced):
                Isolate(server.url).health()

    def test_non_json_error_body(self) -> None:
        with FakeServer() as server:
            server.state.raw_reply = (502, b"<html>bad gateway</html>")
            with self.assertRaises(IsolateError) as cm:
                Isolate(server.url).get("k")
            self.assertEqual(cm.exception.status, 502)
            self.assertIn("bad gateway", cm.exception.message)

    def test_connection_refused(self) -> None:
        s = socket.socket()
        s.bind(("127.0.0.1", 0))
        port = s.getsockname()[1]
        s.close()
        with self.assertRaises(IsolateConnectionError) as cm:
            Isolate(f"http://127.0.0.1:{port}", timeout=2).get("k")
        self.assertEqual(cm.exception.status, 0)


if __name__ == "__main__":
    unittest.main()
