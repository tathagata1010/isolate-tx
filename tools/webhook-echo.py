"""Tiny webhook receiver for local testing: prints every post-commit effect Isolate sends.

    python tools/webhook-echo.py            # listens on 127.0.0.1:7099
    isolate-server --effect issue-refund=http://127.0.0.1:7099/refund

Verifies X-Isolate-Signature when ISOLATE_WEBHOOK_SECRET is set, and ignores repeated
Idempotency-Keys, the way a real receiver should.
"""
import hashlib
import hmac
import http.server
import os
import sys

SECRET = os.environ.get("ISOLATE_WEBHOOK_SECRET", "").encode()
PORT = int(sys.argv[1]) if len(sys.argv) > 1 else 7099
seen = set()


class Handler(http.server.BaseHTTPRequestHandler):
    def do_POST(self):
        body = self.rfile.read(int(self.headers.get("Content-Length", 0)))
        if SECRET:
            expected = "sha256=" + hmac.new(SECRET, body, hashlib.sha256).hexdigest()
            if not hmac.compare_digest(expected, self.headers.get("X-Isolate-Signature", "")):
                self.send_response(401)
                self.end_headers()
                print("rejected: bad signature", flush=True)
                return
        key = self.headers.get("Idempotency-Key")
        status = "duplicate, ignored" if key in seen else "delivered"
        seen.add(key)
        print(f"{self.path}  {key}  {status}  {body.decode()}", flush=True)
        self.send_response(200)
        self.end_headers()

    def log_message(self, *args):
        pass


print(f"webhook echo listening on http://127.0.0.1:{PORT}", flush=True)
http.server.ThreadingHTTPServer(("127.0.0.1", PORT), Handler).serve_forever()
