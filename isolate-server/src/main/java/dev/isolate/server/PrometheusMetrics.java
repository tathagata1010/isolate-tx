package dev.isolate.server;

import dev.isolate.Isolate;
import dev.isolate.api.AbortReason;
import dev.isolate.metrics.IsolateMetrics;

import java.util.Locale;

/** Renders the coordinator's metrics in the Prometheus text exposition format (version 0.0.4). */
final class PrometheusMetrics {
    private PrometheusMetrics() {
    }

    static String render(Isolate isolate) {
        IsolateMetrics.Snapshot m = isolate.metrics();
        StringBuilder out = new StringBuilder(2048);
        counter(out, "isolate_transactions_begun_total", "Transactions started", m.begun());
        counter(out, "isolate_commits_total", "Transactions committed, including read-only ones", m.committed());
        counter(out, "isolate_read_only_commits_total", "Read-only transactions committed", m.readOnlyCommits());

        out.append("# HELP isolate_aborts_total Transactions aborted, by reason\n");
        out.append("# TYPE isolate_aborts_total counter\n");
        for (AbortReason reason : AbortReason.values()) {
            out.append("isolate_aborts_total{reason=\"").append(reason.name()).append("\"} ")
                    .append(m.abortsByReason().getOrDefault(reason, 0L)).append('\n');
        }
        counter(out, "isolate_retries_total", "Attempts retried after a retryable abort", m.retries());
        counter(out, "isolate_tokens_useful_total", "LLM tokens spent in attempts that committed", m.usefulTokens());
        counter(out, "isolate_tokens_wasted_total", "LLM tokens spent in attempts that aborted", m.wastedTokens());
        counter(out, "isolate_effects_delivered_total", "Post-commit effects delivered", m.effectsDelivered());
        counter(out, "isolate_compensations_total", "Saga steps compensated", m.compensations());
        counter(out, "isolate_compensation_failures_total", "Compensations that failed and were retried",
                m.compensationFailures());
        counter(out, "isolate_fencings_total", "Times this coordinator was fenced", m.fencings());

        gauge(out, "isolate_commit_latency_p50_milliseconds", "Median commit latency", m.commitP50Millis());
        gauge(out, "isolate_commit_latency_p99_milliseconds", "99th percentile commit latency", m.commitP99Millis());
        gauge(out, "isolate_wasted_token_ratio", "Share of tokens thrown away by aborts", m.wastedTokenRatio());
        gauge(out, "isolate_active_transactions", "Transactions begun and not finished", isolate.activeTransactions());
        gauge(out, "isolate_in_flight_commits", "Commits decided but not yet fully applied", isolate.inFlightCommits());
        gauge(out, "isolate_pending_background_work", "Applies, deliveries and compensations being retried",
                isolate.pendingBackgroundWork());
        gauge(out, "isolate_lock_waiters", "Transactions waiting for a lock", isolate.lockWaiters());
        gauge(out, "isolate_epoch", "Coordinator epoch (fencing token)", isolate.epoch());
        gauge(out, "isolate_up", "1 while this coordinator accepts work, 0 once fenced", isolate.isFenced() ? 0 : 1);
        return out.toString();
    }

    private static void counter(StringBuilder out, String name, String help, long value) {
        out.append("# HELP ").append(name).append(' ').append(help).append('\n');
        out.append("# TYPE ").append(name).append(" counter\n");
        out.append(name).append(' ').append(value).append('\n');
    }

    private static void gauge(StringBuilder out, String name, String help, double value) {
        out.append("# HELP ").append(name).append(' ').append(help).append('\n');
        out.append("# TYPE ").append(name).append(" gauge\n");
        out.append(name).append(' ').append(String.format(Locale.ROOT, "%s", trim(value))).append('\n');
    }

    private static String trim(double v) {
        return v == Math.rint(v) && !Double.isInfinite(v) ? Long.toString((long) v) : Double.toString(v);
    }
}
