import { backoffDelay, sleep } from "./backoff.js";
import { IsolateError, TxAbortedError, errorFromResponse } from "./errors.js";
import { Transaction, type Requester } from "./transaction.js";
import type { FetchLike, Health, IsolateOptions, RunOptions, Stats, TxOptions } from "./types.js";

const DEFAULT_URL = "http://localhost:7070";
const DEFAULT_TIMEOUT_MS = 30_000;
const DEFAULT_MAX_ATTEMPTS = 8;

/** Read an environment variable without assuming `process` exists (Workers, Deno without --allow-env). */
function env(name: string): string | undefined {
  try {
    const proc = (globalThis as { process?: { env?: Record<string, string | undefined> } }).process;
    const value = proc?.env?.[name];
    return value ? value : undefined;
  } catch {
    return undefined;
  }
}

/**
 * Client for an Isolate server.
 *
 * ```ts
 * const iso = new Isolate({ url: "http://localhost:7070" });
 * const approved = await iso.run({ agent: "refund-agent", isolation: "serializable" }, async (tx) => {
 *   const budget = Number(await tx.read("refunds/account-42"));
 *   if (budget < 7000) return false;
 *   await tx.write("refunds/account-42", String(budget - 7000));
 *   await tx.afterCommit("issue-refund", { amount: 7000 });
 *   return true;
 * });
 * ```
 */
export class Isolate implements Requester {
  /** Base URL of the server, without a trailing slash. */
  readonly url: string;
  readonly #apiKey: string | undefined;
  readonly #timeoutMs: number;
  readonly #fetch: FetchLike;

  /** Create a client. All options are optional; see {@link IsolateOptions}. */
  constructor(options: IsolateOptions = {}) {
    this.url = (options.url ?? env("ISOLATE_URL") ?? DEFAULT_URL).replace(/\/+$/, "");
    this.#apiKey = options.apiKey ?? env("ISOLATE_API_KEY");
    this.#timeoutMs = options.timeoutMs ?? DEFAULT_TIMEOUT_MS;
    const f = options.fetch ?? (globalThis as { fetch?: FetchLike }).fetch;
    if (typeof f !== "function") {
      throw new TypeError("isolate-tx: no global fetch found; pass { fetch } to new Isolate()");
    }
    // Call the global fetch unbound-safe: some runtimes throw "Illegal invocation" otherwise.
    this.#fetch = options.fetch ?? ((input, init) => f.call(globalThis, input, init));
  }

  /** Begin a transaction. Commit or abort it yourself, or use `await using` to abort on scope exit. */
  async begin(options: TxOptions): Promise<Transaction> {
    const body: Record<string, unknown> = {};
    for (const [k, v] of Object.entries(options)) if (v !== undefined) body[k] = v;
    const res = await this.request<{ txId: string | number; snapshotTs?: string | number }>("POST", "/v1/tx", body);
    return new Transaction(this, String(res.txId), String(res.snapshotTs ?? ""));
  }

  /**
   * Run `fn` in a transaction and commit when it returns. Returns whatever `fn` returns.
   *
   * - Retryable aborts (conflicts, wounds, lock timeouts) re-run `fn` in a new transaction with
   *   `retryOf` set to the previous `txId`, after exponential backoff with full jitter (10 ms base,
   *   1 s cap), up to `maxAttempts` (default 8). The last `TxAbortedError` is then rethrown.
   * - If `fn` throws anything else, the transaction is aborted and the error is rethrown.
   * - If `fn` commits or aborts `tx` itself, `run` leaves it as is.
   *
   * `fn` may run more than once, so keep side effects inside the transaction (`tx.afterCommit`).
   */
  async run<R>(options: RunOptions, fn: (tx: Transaction) => Promise<R> | R): Promise<R> {
    const { maxAttempts = DEFAULT_MAX_ATTEMPTS, ...txOptions } = options;
    if (!Number.isInteger(maxAttempts) || maxAttempts < 1) {
      throw new RangeError("isolate-tx: maxAttempts must be an integer >= 1");
    }
    let retryOf = txOptions.retryOf;
    for (let attempt = 1; ; attempt++) {
      const tx = await this.begin(retryOf !== undefined ? { ...txOptions, retryOf } : txOptions);
      try {
        const result = await fn(tx);
        if (tx.state === "active") await tx.commit();
        return result;
      } catch (err) {
        const retry =
          err instanceof TxAbortedError &&
          err.retryable &&
          (err.txId === undefined || err.txId === tx.txId) &&
          attempt < maxAttempts;
        if (!retry) throw err;
        retryOf = tx.txId;
      } finally {
        if (tx.state === "active") await tx.abort().catch(() => undefined);
      }
      await sleep(backoffDelay(attempt));
    }
  }

  /** Latest committed value of `key`, outside any transaction. `null` if absent. */
  async get(key: string): Promise<string | null> {
    const res = await this.request<{ value?: string | null }>("GET", `/v1/kv?key=${encodeURIComponent(key)}`);
    return res.value ?? null;
  }

  /** Server statistics from `GET /v1/stats`. */
  async stats(): Promise<Stats> {
    return this.request<Stats>("GET", "/v1/stats");
  }

  /** Health check (`GET /healthz`). Throws `FencedError` if this node was fenced (503). */
  async health(): Promise<Health> {
    return this.request<Health>("GET", "/healthz");
  }

  /** @internal Send one request and map errors. Public only so `Transaction` can use it. */
  async request<T>(method: string, path: string, body?: unknown, txId?: string): Promise<T> {
    const headers: Record<string, string> = { accept: "application/json" };
    if (body !== undefined) headers["content-type"] = "application/json";
    if (this.#apiKey) headers["authorization"] = `Bearer ${this.#apiKey}`;

    const controller = this.#timeoutMs > 0 && typeof AbortController === "function" ? new AbortController() : undefined;
    let timedOut = false;
    const timer = controller
      ? setTimeout(() => {
          timedOut = true;
          controller.abort();
        }, this.#timeoutMs)
      : undefined;

    let status: number;
    let text: string;
    try {
      const init: Parameters<FetchLike>[1] = { method, headers };
      if (body !== undefined) init.body = JSON.stringify(body);
      if (controller) init.signal = controller.signal;
      const res = await this.#fetch(this.url + path, init);
      status = res.status;
      text = await res.text();
    } catch (err) {
      if (timedOut) {
        throw new IsolateError(0, "timeout", `${method} ${path} timed out after ${this.#timeoutMs} ms`, { cause: err });
      }
      const detail = err instanceof Error ? err.message : String(err);
      throw new IsolateError(0, "network_error", `cannot reach Isolate at ${this.url}: ${detail}`, { cause: err });
    } finally {
      if (timer !== undefined) clearTimeout(timer);
    }

    if (status < 200 || status >= 300) throw errorFromResponse(status, text, txId);
    if (!text) return {} as T;
    try {
      return JSON.parse(text) as T;
    } catch (err) {
      throw new IsolateError(status, "bad_response", `expected JSON from ${method} ${path}`, { cause: err });
    }
  }
}
