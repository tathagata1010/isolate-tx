// A small in-memory stand-in for isolate-server, following docs/http-api.md closely enough to test
// the client: MVCC snapshot reads, write-write and read-write validation at commit, effects,
// tokens, auth, and the documented error shape.
import { createServer } from "node:http";

const RETRYABLE = new Set(["WRITE_WRITE_CONFLICT", "READ_WRITE_CONFLICT", "WOUNDED", "LOCK_TIMEOUT"]);

export async function startFakeServer({ apiKey, effects = ["issue-refund"] } = {}) {
  let clock = 1;
  let nextId = 0x1a2b;
  /** key -> [{ ts, value }] oldest first */
  const store = new Map();
  const txs = new Map();
  const state = {
    store,
    txs,
    begins: [], // bodies of POST /v1/tx, in order
    requests: [], // { method, path, headers, body }
    delivered: [], // effects of committed transactions
    commits: 0,
    aborts: {},
    fenced: false,
    injections: [], // { method, path (RegExp|string), status, body, delayMs, raw, once }
  };

  const latest = (key) => {
    const versions = store.get(key);
    return versions && versions.length ? versions[versions.length - 1] : undefined;
  };
  const valueAt = (key, ts) => {
    const versions = store.get(key) ?? [];
    for (let i = versions.length - 1; i >= 0; i--) if (versions[i].ts <= ts) return versions[i].value;
    return null;
  };
  const put = (key, value) => {
    const ts = ++clock;
    if (!store.has(key)) store.set(key, []);
    store.get(key).push({ ts, value });
    return ts;
  };

  const send = (res, status, body, raw) => {
    const text = raw ?? JSON.stringify(body);
    res.writeHead(status, { "content-type": raw ? "text/plain" : "application/json" });
    res.end(text);
  };
  const fail = (res, status, error, message, extra = {}) => send(res, status, { error, message, ...extra });

  const abortTx = (tx, reason) => {
    tx.status = "ABORTED";
    tx.abortReason = reason;
    state.aborts[reason] = (state.aborts[reason] ?? 0) + 1;
  };

  const server = createServer(async (req, res) => {
    const chunks = [];
    for await (const c of req) chunks.push(c);
    const rawBody = Buffer.concat(chunks).toString("utf8");
    const url = new URL(req.url, "http://x");
    const path = url.pathname;
    let body = {};
    if (rawBody) {
      try {
        body = JSON.parse(rawBody);
      } catch {
        return fail(res, 400, "invalid_request", "malformed JSON");
      }
    }
    state.requests.push({ method: req.method, path, headers: req.headers, body });

    // injected faults
    const idx = state.injections.findIndex(
      (i) =>
        (i.method ?? req.method) === req.method &&
        (i.path instanceof RegExp ? i.path.test(path) : i.path === path),
    );
    if (idx >= 0) {
      const inj = state.injections[idx];
      if (inj.once !== false) state.injections.splice(idx, 1);
      if (inj.delayMs) await new Promise((r) => setTimeout(r, inj.delayMs));
      if (inj.status) {
        if (inj.markAborted) {
          const m = path.match(/^\/v1\/tx\/([^/]+)/);
          const tx = m && txs.get(decodeURIComponent(m[1]));
          if (tx) abortTx(tx, inj.body?.reason ?? "INJECTED");
        }
        return send(res, inj.status, inj.body, inj.raw);
      }
    }

    if (path === "/healthz") {
      if (state.fenced) return fail(res, 503, "fenced", "node was fenced");
      return send(res, 200, { status: "ok", epoch: "3", nodeId: "fake-node" });
    }

    if (apiKey && path.startsWith("/v1/") && req.headers.authorization !== `Bearer ${apiKey}`) {
      return fail(res, 401, "unauthorized", "missing or wrong API key");
    }

    if (req.method === "GET" && path === "/v1/kv") {
      const key = url.searchParams.get("key");
      if (!key) return fail(res, 400, "invalid_request", "key is required");
      return send(res, 200, { key, value: latest(key)?.value ?? null });
    }
    if (req.method === "GET" && path === "/v1/stats") {
      const active = [...txs.values()].filter((t) => t.status === "ACTIVE").length;
      return send(res, 200, {
        commits: String(state.commits),
        aborts: state.aborts,
        retries: String(state.begins.filter((b) => b.retryOf).length),
        activeTransactions: active,
      });
    }

    if (req.method === "POST" && path === "/v1/tx") {
      if (typeof body.agent !== "string" || !body.agent) {
        return fail(res, 400, "invalid_request", "agent is required");
      }
      state.begins.push(body);
      const txId = (nextId++).toString(16);
      const tx = {
        txId,
        agent: body.agent,
        isolation: body.isolation ?? "snapshot",
        snapshotTs: clock,
        status: "ACTIVE",
        writes: new Map(),
        reads: new Set(),
        effects: [],
        tokens: 0,
        retryOf: body.retryOf,
      };
      txs.set(txId, tx);
      return send(res, 201, { txId, snapshotTs: String(tx.snapshotTs), status: "ACTIVE" });
    }

    const m = path.match(/^\/v1\/tx\/([^/]+)(?:\/([a-z]+))?$/);
    if (!m) return fail(res, 404, "not_found", `no route ${req.method} ${path}`);
    const tx = txs.get(decodeURIComponent(m[1]));
    const op = m[2];
    if (!tx) return fail(res, 404, "tx_not_found", `tx ${m[1]} not found`);

    if (req.method === "GET" && !op) {
      return send(res, 200, {
        txId: tx.txId,
        status: tx.status,
        agent: tx.agent,
        snapshotTs: String(tx.snapshotTs),
        tokens: String(tx.tokens),
      });
    }
    if (req.method !== "POST") return fail(res, 404, "not_found", "no route");

    if (op === "abort") {
      if (tx.status === "ACTIVE") abortTx(tx, "USER_ABORT");
      return send(res, 200, { txId: tx.txId, status: tx.status });
    }
    if (tx.status !== "ACTIVE") {
      return fail(res, 409, "not_active", `tx ${tx.txId} is ${tx.status}`);
    }

    switch (op) {
      case "read": {
        const values = {};
        for (const key of body.keys ?? []) {
          if (tx.writes.has(key)) values[key] = tx.writes.get(key);
          else if (tx.isolation === "read_committed") values[key] = latest(key)?.value ?? null;
          else values[key] = valueAt(key, tx.snapshotTs);
          tx.reads.add(key);
        }
        return send(res, 200, { values });
      }
      case "write": {
        const entries = Object.entries(body.writes ?? {});
        for (const [k, v] of entries) tx.writes.set(k, v);
        return send(res, 200, { buffered: entries.length });
      }
      case "effects": {
        for (const e of body.effects ?? []) {
          if (!effects.includes(e.name)) {
            return fail(res, 422, "unknown_effect", `effect ${e.name} is not configured`);
          }
        }
        tx.effects.push(...(body.effects ?? []));
        return send(res, 200, { queued: (body.effects ?? []).length });
      }
      case "tokens": {
        tx.tokens += Number(body.tokens ?? 0);
        return send(res, 200, { tokens: String(tx.tokens) });
      }
      case "commit": {
        if (tx.isolation !== "read_committed") {
          let reason;
          for (const k of tx.writes.keys()) if ((latest(k)?.ts ?? 0) > tx.snapshotTs) reason = "WRITE_WRITE_CONFLICT";
          if (!reason && tx.isolation === "serializable") {
            for (const k of tx.reads) if ((latest(k)?.ts ?? 0) > tx.snapshotTs) reason = "READ_WRITE_CONFLICT";
          }
          if (reason) {
            abortTx(tx, reason);
            return fail(res, 409, "aborted", `tx ${tx.txId} aborted: ${reason}`, {
              reason,
              retryable: RETRYABLE.has(reason),
            });
          }
        }
        let commitTs = clock;
        for (const [k, v] of tx.writes) commitTs = put(k, v);
        if (tx.writes.size === 0) commitTs = ++clock;
        tx.status = "COMMITTED";
        state.commits++;
        tx.effects.forEach((e, i) => state.delivered.push({ ...e, txId: tx.txId, idempotencyKey: `${tx.txId}:${i}` }));
        return send(res, 200, {
          txId: tx.txId,
          commitTs: String(commitTs),
          readOnly: tx.writes.size === 0,
          applyPending: false,
          pendingEffects: 0,
        });
      }
      default:
        return fail(res, 404, "not_found", `no route ${path}`);
    }
  });

  await new Promise((resolve) => server.listen(0, "127.0.0.1", resolve));
  const { port } = server.address();
  return {
    url: `http://127.0.0.1:${port}`,
    state,
    /** Commit a value directly, as if another agent did it. */
    set: (key, value) => put(key, value),
    get: (key) => latest(key)?.value ?? null,
    /** Make the next matching request return a canned response. */
    inject: (injection) => state.injections.push(injection),
    close: () =>
      new Promise((resolve) => {
        server.closeAllConnections?.();
        server.close(() => resolve());
      }),
  };
}
