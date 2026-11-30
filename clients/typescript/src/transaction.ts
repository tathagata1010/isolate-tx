/// <reference lib="esnext.disposable" preserve="true" />
import { IsolateError, TransactionNotFoundError, TxAbortedError } from "./errors.js";
import type { CommitResult, TxStatus } from "./types.js";

/** @internal What a Transaction needs from the client. */
export interface Requester {
  request<T>(method: string, path: string, body?: unknown, txId?: string): Promise<T>;
}

/** Local view of where a transaction is in its lifecycle. */
export type TxState = "active" | "committed" | "aborted";

/**
 * One transaction on the server. Get it from `Isolate.begin` or as the callback argument of
 * `Isolate.run`. Reads see a consistent snapshot plus your own writes; writes stay private until
 * `commit()`.
 *
 * With `await using tx = await iso.begin(...)` (TypeScript 5.2+, runtimes with explicit resource
 * management) the transaction is aborted on scope exit unless it was committed.
 */
export class Transaction {
  /** Transaction id (string; 64-bit on the server). */
  readonly txId: string;
  /** Snapshot timestamp the reads are served at (string). */
  readonly snapshotTs: string;
  #client: Requester;
  #state: TxState = "active";

  /** @internal Use `Isolate.begin` instead. */
  constructor(client: Requester, txId: string, snapshotTs: string) {
    this.#client = client;
    this.txId = txId;
    this.snapshotTs = snapshotTs;
  }

  /** `"active"` until `commit()` or `abort()` finishes, or the server reports it aborted. */
  get state(): TxState {
    return this.#state;
  }

  /** True once the transaction committed or aborted. */
  get finished(): boolean {
    return this.#state !== "active";
  }

  /** Read one key. Returns `null` if the key is absent. */
  async read(key: string): Promise<string | null> {
    const values = await this.readMany([key]);
    return values[key] ?? null;
  }

  /** Read several keys in one request. Absent keys map to `null`. */
  async readMany(keys: readonly string[]): Promise<Record<string, string | null>> {
    if (keys.length === 0) return {};
    const res = await this.#call<{ values?: Record<string, string | null> }>("read", { keys });
    const values = res.values ?? {};
    const out: Record<string, string | null> = {};
    for (const key of keys) out[key] = values[key] ?? null;
    return out;
  }

  /** Read a key and `JSON.parse` it. Returns `null` if the key is absent. */
  async readJson<T = unknown>(key: string): Promise<T | null> {
    const raw = await this.read(key);
    return raw === null ? null : (JSON.parse(raw) as T);
  }

  /** Buffer a write. `null` deletes the key. Nothing is visible to others until commit. */
  async write(key: string, value: string | null): Promise<void> {
    await this.writeMany({ [key]: value });
  }

  /** Buffer several writes in one request. `null` values delete their key. */
  async writeMany(writes: Record<string, string | null>): Promise<void> {
    if (Object.keys(writes).length === 0) return;
    await this.#call("write", { writes });
  }

  /** `JSON.stringify` a value and buffer it as a write. */
  async writeJson(key: string, value: unknown): Promise<void> {
    const json = JSON.stringify(value);
    if (json === undefined) throw new TypeError(`writeJson: value for "${key}" is not JSON-serializable`);
    await this.write(key, json);
  }

  /** Buffer the deletion of a key. */
  async delete(key: string): Promise<void> {
    await this.write(key, null);
  }

  /**
   * Queue an irreversible effect (a webhook configured on the server, e.g. `"issue-refund"`).
   * It is sent only if this transaction commits. Objects are sent as JSON strings.
   * Throws `IsolateError` with code `unknown_effect` (422) if the server has no such effect.
   */
  async afterCommit(name: string, payload?: unknown): Promise<void> {
    const effect: { name: string; payload?: string } = { name };
    if (payload !== undefined) {
      effect.payload = typeof payload === "string" ? payload : JSON.stringify(payload);
    }
    await this.#call("effects", { effects: [effect] });
  }

  /**
   * Record LLM tokens spent in this attempt, so the server can report useful vs. wasted tokens.
   * Returns the running total for this attempt (string).
   */
  async recordTokens(tokens: number): Promise<string> {
    const res = await this.#call<{ tokens?: string | number }>("tokens", { tokens });
    return String(res.tokens ?? "");
  }

  /** Fetch the server's view of this transaction. */
  async status(): Promise<TxStatus> {
    return this.#client.request<TxStatus>("GET", `/v1/tx/${encodeURIComponent(this.txId)}`, undefined, this.txId);
  }

  /**
   * Validate and commit. On return the commit is durable.
   * Throws `TxAbortedError` (check `retryable`) if validation failed.
   */
  async commit(): Promise<CommitResult> {
    const raw = await this.#call<Partial<Omit<CommitResult, "complete">>>("commit", {});
    this.#state = "committed";
    const applyPending = raw.applyPending === true;
    const pendingEffects = Number(raw.pendingEffects ?? 0);
    return {
      txId: String(raw.txId ?? this.txId),
      commitTs: String(raw.commitTs ?? ""),
      readOnly: raw.readOnly === true,
      applyPending,
      pendingEffects,
      complete: !applyPending && pendingEffects === 0,
    };
  }

  /** Throw the work away. A no-op if the transaction already finished. */
  async abort(): Promise<void> {
    if (this.#state !== "active") return;
    try {
      await this.#call("abort", {});
    } catch (err) {
      // Already gone on the server: that is what we wanted.
      if (!(err instanceof TransactionNotFoundError) && !(err instanceof TxAbortedError) && !isNotActive(err)) {
        throw err;
      }
    }
    if (this.#state === "active") this.#state = "aborted";
  }

  async #call<T = unknown>(op: string, body: unknown): Promise<T> {
    try {
      return await this.#client.request<T>("POST", `/v1/tx/${encodeURIComponent(this.txId)}/${op}`, body, this.txId);
    } catch (err) {
      // The server says this transaction is over; remember it so cleanup does not try again.
      if (err instanceof TxAbortedError || err instanceof TransactionNotFoundError || isNotActive(err)) {
        if (this.#state === "active") this.#state = "aborted";
      }
      throw err;
    }
  }

  /** Abort unless committed. Called by `await using`. */
  declare [Symbol.asyncDispose]: () => Promise<void>;
}

function isNotActive(err: unknown): boolean {
  return err instanceof IsolateError && err.code === "not_active";
}

// Attach the dispose method only where the runtime knows the symbol, so older runtimes load fine.
const asyncDispose: symbol | undefined = (Symbol as { asyncDispose?: symbol }).asyncDispose;
if (typeof asyncDispose === "symbol") {
  Object.defineProperty(Transaction.prototype, asyncDispose, {
    value: function (this: Transaction): Promise<void> {
      return this.abort();
    },
    writable: true,
    configurable: true,
  });
}
